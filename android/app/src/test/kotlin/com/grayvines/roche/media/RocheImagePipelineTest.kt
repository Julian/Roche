package com.grayvines.roche.media

import coil3.decode.DataSource
import coil3.disk.DiskCache
import coil3.fetch.SourceFetchResult
import coil3.network.NetworkRequest
import coil3.network.okhttp.asNetworkClient
import com.grayvines.roche.core.EXTERNAL_BROWSER_USER_AGENT
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.PublicHttpClientConfig
import com.grayvines.roche.data.remote.PublicPinnedDns
import com.grayvines.roche.data.tailnetServerApi
import java.io.File
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.runTest
import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Path.Companion.toOkioPath
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class RocheImagePipelineTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `createPublicImageOkHttpClient enforces HTTPS SSRF redirects headers and strips credentials`() {
        val downstreamHits = AtomicInteger(0)
        var capturedRequest: Request? = null
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2)

        val stubClient =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    downstreamHits.incrementAndGet()
                    val req = chain.request()
                    capturedRequest = req
                    when (req.url.toString()) {
                        "https://cdn.example.com/redirect-private" ->
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(302)
                                .message("Found")
                                .header("Location", "https://10.0.0.5/secret.png")
                                .body(ByteArray(0).toResponseBody("text/plain".toMediaType()))
                                .build()
                        "https://cdn.example.com/redirect-http-downgrade" ->
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(302)
                                .message("Found")
                                .header("Location", "http://cdn.example.com/downgraded.png")
                                .body(ByteArray(0).toResponseBody("text/plain".toMediaType()))
                                .build()
                        else ->
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .header("Content-Type", "image/png")
                                .body(pngBytes.toResponseBody("image/png".toMediaType()))
                                .build()
                    }
                }
                .build()

        val imageClient =
            createPublicImageOkHttpClient(
                baseClient = stubClient,
                config = PublicHttpClientConfig(isCleartextPermitted = { true }),
            )
        assertEquals(Proxy.NO_PROXY, imageClient.proxy)
        assertEquals(CookieJar.NO_COOKIES, imageClient.cookieJar)
        assertFalse(imageClient.followRedirects)
        assertFalse(imageClient.followSslRedirects)
        assertInstanceOf(PublicPinnedDns::class.java, imageClient.dns)

        // Blocked before reaching downstream transport: cleartext HTTP and non-public hosts
        listOf(
                "http://cdn.example.com/cleartext.png",
                "https://localhost/icon.png",
                "https://127.0.0.1/icon.png",
                "https://10.0.0.5/icon.png",
                "https://169.254.169.254/latest/meta-data",
                "https://roche.tail1234.ts.net/api/v1/media/1",
                "https://user:pass@cdn.example.com/icon.png",
            )
            .forEach { badUrl ->
                assertThrows(IOException::class.java) {
                    imageClient.newCall(Request.Builder().url(badUrl).build()).execute().close()
                }
            }
        assertEquals(0, downstreamHits.get())

        // Redirects to private IP or cleartext HTTP downgrade are blocked
        assertThrows(IOException::class.java) {
            imageClient
                .newCall(Request.Builder().url("https://cdn.example.com/redirect-private").build())
                .execute()
                .close()
        }
        assertThrows(IOException::class.java) {
            imageClient
                .newCall(
                    Request.Builder().url("https://cdn.example.com/redirect-http-downgrade").build()
                )
                .execute()
                .close()
        }

        // Valid HTTPS request strips Authorization/Cookie and forces identity encoding + browser UA
        val reqWithSecrets =
            Request.Builder()
                .url("https://cdn.example.com/good.png")
                .header("Authorization", "Bearer leaked-secret")
                .header("Cookie", "session=leaked")
                .build()
        imageClient.newCall(reqWithSecrets).execute().use { res ->
            assertEquals(200, res.code)
            assertArrayEquals(pngBytes, res.body.bytes())
        }
        val sent = checkNotNull(capturedRequest)
        assertNull(sent.header("Authorization"))
        assertNull(sent.header("Cookie"))
        assertEquals("identity", sent.header("Accept-Encoding"))
        assertEquals(EXTERNAL_BROWSER_USER_AGENT, sent.header("User-Agent"))
    }

    @Test
    fun `ImageSecurityInterceptor rejects SVG markup oversize chunked bodies and passes valid PNG through Coil NetworkClient`() =
        runTest {
            val validPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 7)
            val stubClient =
                OkHttpClient.Builder()
                    .addInterceptor(
                        Interceptor { chain ->
                            val req = chain.request()
                            when (req.url.encodedPath) {
                                "/svg-ct" ->
                                    Response.Builder()
                                        .request(req)
                                        .protocol(Protocol.HTTP_1_1)
                                        .code(200)
                                        .message("OK")
                                        .header("Content-Type", "image/svg+xml")
                                        .body(
                                            "<svg/>".toResponseBody("image/svg+xml".toMediaType())
                                        )
                                        .build()
                                "/spoofed-html" ->
                                    Response.Builder()
                                        .request(req)
                                        .protocol(Protocol.HTTP_1_1)
                                        .code(200)
                                        .message("OK")
                                        .header("Content-Type", "image/png")
                                        .body(
                                            "<!DOCTYPE html><html>login</html>"
                                                .toResponseBody("image/png".toMediaType())
                                        )
                                        .build()
                                "/split-svg" ->
                                    Response.Builder()
                                        .request(req)
                                        .protocol(Protocol.HTTP_1_1)
                                        .code(200)
                                        .message("OK")
                                        .header("Content-Type", "image/png")
                                        .body(
                                            ChunkedResponseBody(
                                                listOf(
                                                    "<".toByteArray(),
                                                    "svg></svg>".toByteArray(),
                                                )
                                            )
                                        )
                                        .build()
                                "/declared-too-large" ->
                                    Response.Builder()
                                        .request(req)
                                        .protocol(Protocol.HTTP_1_1)
                                        .code(200)
                                        .message("OK")
                                        .header("Content-Type", "image/png")
                                        .body(
                                            ByteArray(129) { 1 }
                                                .toResponseBody("image/png".toMediaType())
                                        )
                                        .build()
                                "/streamed-too-large" ->
                                    Response.Builder()
                                        .request(req)
                                        .protocol(Protocol.HTTP_1_1)
                                        .code(200)
                                        .message("OK")
                                        .header("Content-Type", "image/png")
                                        .body(
                                            ChunkedResponseBody(
                                                listOf(ByteArray(80) { 1 }, ByteArray(80) { 2 })
                                            )
                                        )
                                        .build()
                                "/empty" ->
                                    Response.Builder()
                                        .request(req)
                                        .protocol(Protocol.HTTP_1_1)
                                        .code(200)
                                        .message("OK")
                                        .header("Content-Type", "image/png")
                                        .body(
                                            ByteArray(0).toResponseBody("image/png".toMediaType())
                                        )
                                        .build()
                                else ->
                                    Response.Builder()
                                        .request(req)
                                        .protocol(Protocol.HTTP_1_1)
                                        .code(200)
                                        .message("OK")
                                        .header("Content-Type", "image/png")
                                        .body(validPng.toResponseBody("image/png".toMediaType()))
                                        .build()
                            }
                        }
                    )
                    .build()

            val imageClient = createPublicImageOkHttpClient(baseClient = stubClient, maxBytes = 128)
            listOf(
                    "https://cdn.example.com/svg-ct",
                    "https://cdn.example.com/spoofed-html",
                    "https://cdn.example.com/split-svg",
                    "https://cdn.example.com/declared-too-large",
                    "https://cdn.example.com/streamed-too-large",
                    "https://cdn.example.com/empty",
                )
                .forEach { badUrl ->
                    assertThrows(IOException::class.java) {
                        imageClient.newCall(Request.Builder().url(badUrl).build()).execute().use {
                            it.body.bytes()
                        }
                    }
                }

            // Valid raster PNG succeeds end-to-end through coil-network-okhttp's NetworkClient
            val coilClient = imageClient.asNetworkClient()
            val received =
                coilClient.executeRequest(NetworkRequest("https://cdn.example.com/valid.png")) { res
                    ->
                    assertEquals(200, res.code)
                    val buf = Buffer()
                    checkNotNull(res.body).writeTo(buf)
                    buf.readByteArray()
                }
            assertArrayEquals(validPng, received)
        }

    @Test
    fun `RocheImageSourcePipeline routes ServerMediaImage with bearer auth and prioritizes offline local files`() =
        runTest {
            val env = TestRocheEnv(tempDir, "pipeline_routing.preferences_pb")
            val offlineRoot = File(tempDir, "offline_media")
            val layout = MediaStorageLayout(offlineRoot)
            val diskCache =
                DiskCache.Builder()
                    .directory(File(tempDir, "coil_server_routing").toOkioPath())
                    .maxSizeBytes(1024L * 1024L)
                    .build()
            val seenAuthHeaders = mutableListOf<String?>()
            val seenUrls = mutableListOf<String>()
            val serverBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 5, 6, 7, 8)
            val offlineImageBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 9, 9, 9)
            val offlineMediaBytes =
                byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())

            val transport = HttpTransport { req ->
                seenUrls += req.url
                seenAuthHeaders += req.headers["Authorization"]
                HttpResponse(statusCode = 200, body = "", bodyBytes = serverBytes)
            }
            try {
                env.settings.update {
                    it.copy(
                        serverUrl = "https://roche.tail5678.ts.net",
                        bearerToken = "tok-server-img",
                    )
                }
                var reachable = true
                val failureTracker = ImageFailureTracker(clockMs = { 1_000L })
                val pipeline =
                    RocheImageSourcePipeline(
                        mediaStorageLayout = layout,
                        serverApi = tailnetServerApi(transport),
                        settings = env.settings,
                        isServerReachable = { reachable },
                        failureTracker = failureTracker,
                    )

                // 1. Authenticated ServerMediaImage fetch writes into Coil DiskCache
                val mediaModel = RocheImageModel.ServerMediaImage("media/id 1")
                val fetched = pipeline.fetchServerMedia(mediaModel, diskCache)
                assertEquals(DataSource.NETWORK, fetched.dataSource)
                assertArrayEquals(serverBytes, fetched.source.use { it.source().readByteArray() })
                assertEquals(
                    listOf("https://roche.tail5678.ts.net/api/v1/media/media%2Fid%201"),
                    seenUrls,
                )
                assertEquals(listOf("Bearer tok-server-img"), seenAuthHeaders)

                // Second read hits Coil DiskCache with ZERO server network calls even when offline
                reachable = false
                val cached = pipeline.fetchServerMedia(mediaModel, diskCache)
                assertEquals(DataSource.DISK, cached.dataSource)
                assertArrayEquals(serverBytes, cached.source.use { it.source().readByteArray() })
                assertEquals(1, seenUrls.size)

                // 2. Offline local-file precedence for PublicImage (beats failure cooldown &
                // network)
                val offlineUrl = "https://cdn.example.com/offline-inline.png"
                failureTracker.recordFailure(offlineUrl)
                checkNotNull(
                        layout.itemImageFile(
                            "item-offline-1",
                            diskCacheKey(offlineUrl),
                            createParent = true,
                        )
                    )
                    .writeBytes(offlineImageBytes)
                val offlinePublic =
                    pipeline.fetchPublicImage(
                        model =
                            RocheImageModel.PublicImage(
                                offlineUrl,
                                offlineItemId = "item-offline-1",
                            ),
                        diskCache = diskCache,
                    ) {
                        error("offline local image must never invoke network")
                    } as SourceFetchResult
                assertEquals(DataSource.DISK, offlinePublic.dataSource)
                assertArrayEquals(
                    offlineImageBytes,
                    offlinePublic.source.use { it.source().readByteArray() },
                )

                // 3. Offline local-file precedence for ServerMediaImage (works with server
                // unreachable)
                checkNotNull(
                        layout.itemMediaFile(
                            "item-offline-1",
                            "offline-thumb-media",
                            createParent = true,
                        )
                    )
                    .writeBytes(offlineMediaBytes)
                val offlineMedia =
                    pipeline.fetchServerMedia(
                        model =
                            RocheImageModel.ServerMediaImage(
                                "offline-thumb-media",
                                offlineItemId = "item-offline-1",
                            ),
                        diskCache = diskCache,
                    )
                assertEquals(DataSource.DISK, offlineMedia.dataSource)
                assertArrayEquals(
                    offlineMediaBytes,
                    offlineMedia.source.use { it.source().readByteArray() },
                )
                assertEquals(1, seenUrls.size)

                // 4. Markup file saved in offline path is rejected by findOfflineFile
                val poisonUrl = "https://cdn.example.com/poison.png"
                checkNotNull(
                        layout.itemImageFile(
                            "item-offline-1",
                            diskCacheKey(poisonUrl),
                            createParent = true,
                        )
                    )
                    .writeText("<html>not an image</html>")
                assertNull(
                    pipeline.findOfflineFile(
                        RocheImageModel.PublicImage(poisonUrl, offlineItemId = "item-offline-1")
                    )
                )
            } finally {
                diskCache.shutdown()
                env.close()
            }
        }

    @Test
    fun `FaviconWinnerCache handles fallback stale winner eviction and all-failed monogram fallback`() =
        runTest {
            val cache = FaviconWinnerCache(maxEntries = 16)
            val urlA = "https://site.example.com/favicon.ico"
            val urlB = "https://site.example.com/apple-touch-icon.png"
            val urlC = "https://icons.duckduckgo.com/ip3/site.example.com.ico"
            val candidates = listOf("http://cleartext.example.com/bad.ico", urlA, urlB, urlC, urlB)

            // Non-HTTPS and duplicate candidates are stripped
            assertEquals(listOf(urlA, urlB, urlC), normalizeFaviconCandidates(candidates))

            var bWorks = true
            val probed = mutableListOf<String>()
            val first =
                cache.resolveFirstWorking(candidates) { url ->
                    probed += url
                    when {
                        url == urlB && bWorks -> "icon-B"
                        url == urlC -> "icon-C"
                        else -> null
                    }
                }
            assertEquals("icon-B", first)
            assertEquals(listOf(urlA, urlB), probed)
            assertEquals(urlB, cache.getWinner(candidates))
            assertEquals(listOf(urlB, urlA, urlC), cache.orderedCandidates(candidates))

            // If previously winning urlB later fails, winner is evicted and urlC becomes the new
            // winner
            probed.clear()
            bWorks = false
            val recovered =
                cache.resolveFirstWorking(candidates) { url ->
                    probed += url
                    if (url == urlC) "icon-C" else null
                }
            assertEquals("icon-C", recovered)
            assertEquals(urlC, cache.getWinner(candidates))

            // When all candidates fail, returns null so SiteFaviconBadge renders brand/monogram
            // glyph
            val exhausted = cache.resolveFirstWorking(listOf(urlA, urlB)) { null }
            assertNull(exhausted)
            assertNull(cache.getWinner(listOf(urlA, urlB)))
        }

    @Test
    fun `cleanupLegacyThumbnailCacheDir removes orphaned legacy thumbnails while preserving offline items`() {
        val offlineRoot = File(tempDir, "offline_media")
        val legacyThumbs = File(offlineRoot, LEGACY_THUMBNAILS_SUBDIR).apply { mkdirs() }
        File(legacyThumbs, "url_deadbeef").writeBytes(ByteArray(32) { 1 })
        File(legacyThumbs, "media-legacy").writeBytes(ByteArray(16) { 2 })

        val layout = MediaStorageLayout(offlineRoot)
        val offlinePdf =
            checkNotNull(layout.itemMediaFile("item-keep", "pdf-1", createParent = true)).apply {
                writeText("%PDF-1.7")
            }
        val offlineImg =
            checkNotNull(
                    layout.itemImageFile(
                        "item-keep",
                        diskCacheKey("https://cdn.example.com/keep.png"),
                        createParent = true,
                    )
                )
                .apply { writeBytes(byteArrayOf(1, 2, 3)) }

        assertTrue(cleanupLegacyThumbnailCacheDir(offlineRoot))
        assertFalse(legacyThumbs.exists())
        assertTrue(offlinePdf.isFile)
        assertTrue(offlineImg.isFile)

        // Second run and null root are cleanly idempotent
        assertFalse(cleanupLegacyThumbnailCacheDir(offlineRoot))
        assertFalse(cleanupLegacyThumbnailCacheDir(null))
    }

    private class ChunkedResponseBody(private val chunks: List<ByteArray>) : ResponseBody() {
        override fun contentType() = "image/png".toMediaType()

        override fun contentLength(): Long = -1L

        override fun source(): BufferedSource =
            object : Source {
                    private var index = 0

                    override fun read(sink: Buffer, byteCount: Long): Long {
                        if (index >= chunks.size) return -1L
                        val chunk = chunks[index++]
                        sink.write(chunk)
                        return chunk.size.toLong()
                    }

                    override fun timeout(): Timeout = Timeout.NONE

                    override fun close() = Unit
                }
                .buffer()
    }
}
