package com.grayvines.roche.media

import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.disk.DiskCache
import coil3.fetch.SourceFetchResult
import coil3.network.NetworkRequest
import coil3.network.okhttp.asNetworkClient
import com.grayvines.roche.core.EXTERNAL_BROWSER_USER_AGENT
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.PublicHttpClientConfig
import com.grayvines.roche.data.remote.PublicPinnedDns
import com.grayvines.roche.data.tailnetServerApi
import java.io.File
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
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
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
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
        val seenDownstreamUrls = mutableListOf<String>()
        var capturedRequest: Request? = null
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2)

        val stubClient =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    downstreamHits.incrementAndGet()
                    val req = chain.request()
                    seenDownstreamUrls += req.url.toString()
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
                        "https://cdn.example.com/redirect-http-bounce" ->
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(302)
                                .message("Found")
                                .header("Location", "http://cdn.example.com/bounce-hop")
                                .body(ByteArray(0).toResponseBody("text/plain".toMediaType()))
                                .build()
                        "http://cdn.example.com/bounce-hop" ->
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(302)
                                .message("Found")
                                .header("Location", "https://cdn.example.com/final.png")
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

        // Redirects to private IP, cleartext HTTP downgrade, and https->http->https bounce are
        // blocked BEFORE any http:// hop reaches downstream transport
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
        assertThrows(IOException::class.java) {
            imageClient
                .newCall(
                    Request.Builder().url("https://cdn.example.com/redirect-http-bounce").build()
                )
                .execute()
                .close()
        }
        assertTrue(
            seenDownstreamUrls.none { it.startsWith("http://", ignoreCase = true) },
            "cleartext HTTP redirect hop must never reach downstream transport: $seenDownstreamUrls",
        )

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
                val mediaModel = RocheImageModel.ServerMediaImage("media-id_1")
                val fetched = pipeline.fetchServerMedia(mediaModel, diskCache)
                assertEquals(DataSource.NETWORK, fetched.dataSource)
                assertArrayEquals(serverBytes, fetched.source.use { it.source().readByteArray() })
                assertEquals(
                    listOf("https://roche.tail5678.ts.net/api/v1/media/media-id_1"),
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

            suspend fun <T : Any> resolveWithCache(
                urls: List<String>,
                load: suspend (String) -> T?,
            ): T? {
                val ordered = cache.orderedCandidates(urls)
                for (candidate in ordered) {
                    val loaded = load(candidate)
                    if (loaded != null) {
                        cache.rememberWinner(urls, candidate)
                        return loaded
                    }
                    cache.clearIfMatches(urls, candidate)
                }
                return null
            }

            var bWorks = true
            val probed = mutableListOf<String>()
            val first =
                resolveWithCache(candidates) { url ->
                    probed += url
                    when {
                        url == urlB && bWorks -> "icon-B"
                        url == urlC -> "icon-C"
                        else -> null
                    }
                }
            assertEquals("icon-B", first)
            assertEquals(listOf(urlA, urlB), probed)
            assertEquals(listOf(urlB, urlA, urlC), cache.orderedCandidates(candidates))

            // If previously winning urlB later fails, winner is evicted and urlC becomes the new
            // winner
            probed.clear()
            bWorks = false
            val recovered =
                resolveWithCache(candidates) { url ->
                    probed += url
                    if (url == urlC) "icon-C" else null
                }
            assertEquals("icon-C", recovered)
            assertEquals(listOf(urlC, urlA, urlB), cache.orderedCandidates(candidates))

            // When all candidates fail, returns null so SiteFaviconBadge renders brand/monogram
            // glyph
            val exhausted = resolveWithCache(listOf(urlA, urlB)) { null }
            assertNull(exhausted)
            assertEquals(listOf(urlA, urlB), cache.orderedCandidates(listOf(urlA, urlB)))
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

    @Test
    fun `cancelling fetchServerMedia mid-stream aborts DiskCache editor cleanly so retry commits`() =
        runTest {
            val env = TestRocheEnv(tempDir, "cancel_editor_abort.preferences_pb")
            val diskCache =
                DiskCache.Builder()
                    .directory(File(tempDir, "coil_cancel_abort").toOkioPath())
                    .maxSizeBytes(1024L * 1024L)
                    .build()
            val serverBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
            val blockFirstStream = AtomicBoolean(true)
            val streamStarted = CompletableDeferred<Unit>()
            val streamCalls = AtomicInteger(0)

            val transport =
                object : HttpTransport {
                    override suspend fun execute(request: HttpRequest): HttpResponse =
                        HttpResponse(statusCode = 200, body = "", bodyBytes = serverBytes)

                    override suspend fun streamToFile(
                        request: HttpRequest,
                        targetFile: File,
                        maxBytes: Long,
                    ): Boolean {
                        streamCalls.incrementAndGet()
                        if (blockFirstStream.compareAndSet(true, false)) {
                            streamStarted.complete(Unit)
                            awaitCancellation()
                        }
                        targetFile.parentFile?.mkdirs()
                        targetFile.writeBytes(serverBytes)
                        return true
                    }
                }
            try {
                env.settings.update {
                    it.copy(
                        serverUrl = "https://roche.tail5678.ts.net",
                        bearerToken = "tok-cancel-test",
                    )
                }
                val pipeline =
                    RocheImageSourcePipeline(
                        mediaStorageLayout = MediaStorageLayout(null),
                        serverApi = tailnetServerApi(transport),
                        settings = env.settings,
                    )
                val model = RocheImageModel.ServerMediaImage("media-cancel-1")

                val cancelledJob =
                    launch(Dispatchers.IO) { pipeline.fetchServerMedia(model, diskCache) }
                streamStarted.await()
                cancelledJob.cancelAndJoin()
                assertNull(diskCache.openSnapshot(model.diskCacheKey))

                // Subsequent fetch must cleanly acquire editor and commit (proving no leaked lock)
                val recovered = pipeline.fetchServerMedia(model, diskCache)
                assertEquals(DataSource.NETWORK, recovered.dataSource)
                assertArrayEquals(serverBytes, recovered.source.use { it.source().readByteArray() })
                diskCache.openSnapshot(model.diskCacheKey).use { assertNotNull(it) }

                // Third fetch hits DiskCache with zero extra network streams
                val cached = pipeline.fetchServerMedia(model, diskCache)
                assertEquals(DataSource.DISK, cached.dataSource)
                assertEquals(2, streamCalls.get())
            } finally {
                diskCache.shutdown()
                env.close()
            }
        }

    @Test
    fun `inline retryAttempt creates distinct request models sharing cache keys and restarts pipeline`() =
        runTest {
            val env = TestRocheEnv(tempDir, "inline_retry_equality.preferences_pb")
            val diskCache =
                DiskCache.Builder()
                    .directory(File(tempDir, "coil_inline_retry").toOkioPath())
                    .maxSizeBytes(1024L * 1024L)
                    .build()
            val url = "https://cdn.example.com/inline-diagram.png"
            val m0 =
                checkNotNull(
                    resolveImageModel(
                        rawKey = url,
                        allowServerMedia = false,
                        offlineItemId = "entry-1",
                        retryAttempt = 0,
                    )
                )
            val m1 =
                checkNotNull(
                    resolveImageModel(
                        rawKey = url,
                        allowServerMedia = false,
                        offlineItemId = "entry-1",
                        retryAttempt = 1,
                    )
                )
            val m2 =
                checkNotNull(
                    resolveImageModel(
                        rawKey = url,
                        allowServerMedia = false,
                        offlineItemId = "entry-1",
                        retryAttempt = 2,
                    )
                )
            // Distinct data models guarantee Coil's AsyncImageModelEqualityDelegate.Default sees
            // each retryAttempt as a new request, while sharing identical disk/memory cache keys
            assertNotEquals(m0, m1)
            assertNotEquals(m1, m2)
            assertEquals(m0.diskCacheKey, m1.diskCacheKey)
            assertEquals(m0.cooldownKey, m1.cooldownKey)

            try {
                val failureTracker = ImageFailureTracker(clockMs = { 50_000L })
                val pipeline =
                    RocheImageSourcePipeline(
                        mediaStorageLayout = MediaStorageLayout(null),
                        serverApi = tailnetServerApi(HttpTransport { HttpResponse(500, "") }),
                        settings = env.settings,
                        failureTracker = failureTracker,
                    )
                val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 9, 8, 7)

                // Initial attempt fails -> enters cooldown
                val firstErr = runCatching {
                    pipeline.fetchPublicImage(
                        m0 as RocheImageModel.PublicImage,
                        diskCache,
                    ) {
                        throw IOException("503")
                    }
                }
                    .exceptionOrNull()
                pipeline.recordOutcome(m0, false, firstErr) { diskCache }
                assertTrue(failureTracker.isRecentlyFailed(url))

                // Tap-to-retry clears cooldown and loads m1 into shared DiskCache
                failureTracker.clear(url)
                val retried =
                    pipeline.fetchPublicImage(m1 as RocheImageModel.PublicImage, diskCache) { key ->
                        val editor = checkNotNull(diskCache.openEditor(key))
                        diskCache.fileSystem.write(editor.data) { write(pngBytes) }
                        val snapshot = checkNotNull(editor.commitAndOpenSnapshot())
                        SourceFetchResult(
                            source =
                                ImageSource(
                                    file = snapshot.data,
                                    fileSystem = diskCache.fileSystem,
                                    diskCacheKey = key,
                                    closeable = snapshot,
                                ),
                            mimeType = "image/png",
                            dataSource = DataSource.NETWORK,
                        )
                    } as SourceFetchResult
                assertArrayEquals(pngBytes, retried.source.use { it.source().readByteArray() })
                pipeline.recordOutcome(m1, true, null) { diskCache }

                // Subsequent composition with retryAttempt = 0 hits shared DiskCache directly
                val cached =
                    pipeline.fetchPublicImage(m0 as RocheImageModel.PublicImage, diskCache) {
                        error("should hit shared DiskCache entry written by retry")
                    } as SourceFetchResult
                assertEquals(DataSource.DISK, cached.dataSource)
                assertArrayEquals(pngBytes, cached.source.use { it.source().readByteArray() })
            } finally {
                diskCache.shutdown()
                env.close()
            }
        }

    @Test
    fun `validateRocheImageRequestData rejects raw URIs and isSafeServerMediaId blocks path traversal`() =
        runTest {
            val env = TestRocheEnv(tempDir, "defense_in_depth.preferences_pb")
            // Raw non-RocheImageModel payloads must be rejected fail-closed before any Coil fetcher
            listOf<Any>(
                    "file:///etc/passwd",
                    "content://com.android.contacts/data/1",
                    "data:image/png;base64,iVBORw0KGgo=",
                    "https://cdn.example.com/raw-string.png",
                    File("/etc/passwd"),
                )
                .forEach { rawData ->
                    assertThrows(IllegalArgumentException::class.java) {
                        validateRocheImageRequestData(rawData)
                    }
                }
            val validPublic = RocheImageModel.PublicImage("https://cdn.example.com/ok.png")
            val validServer = RocheImageModel.ServerMediaImage("media-123_abc.png")
            assertEquals(validPublic, validateRocheImageRequestData(validPublic))
            assertEquals(validServer, validateRocheImageRequestData(validServer))

            // Relative paths, traversal, schemes, colons, slashes, and whitespace are rejected as
            // ServerMediaImage even when allowServerMedia = true
            listOf(
                    "/cover.jpg",
                    "../secret",
                    "a/b",
                    "a\\b",
                    "foo:bar",
                    "media id",
                    ".",
                    "..",
                    "media..1",
                    "file:///etc/passwd",
                    "content://provider/item",
                    "data:image/png;base64,AA==",
                )
                .forEach { badId ->
                    assertFalse(isSafeServerMediaId(badId), "must reject unsafe media id: $badId")
                    assertNull(resolveImageModel(badId, allowServerMedia = true))
                    assertNull(resolveImageModel(badId, allowServerMedia = false))
                }
            // Valid server media ID is still rejected when allowServerMedia = false (thumbnailUrl)
            assertNull(resolveImageModel("media-123", allowServerMedia = false))
            assertEquals(
                RocheImageModel.ServerMediaImage("media-123"),
                resolveImageModel("media-123", allowServerMedia = true),
            )
            // buildEntryImageModels never promotes relative or opaque external URLs to server media
            val entryModels =
                buildEntryImageModels(
                    leadingPublicUrls = listOf("/cover.jpg", "../secret", "media-sneaky"),
                    serverMediaId = "media-123",
                    fallbackPublicUrls =
                        listOf("media-fallback", "https://cdn.example.com/fallback.png"),
                    offlineItemId = "entry-7",
                )
            assertEquals(
                listOf(
                    RocheImageModel.ServerMediaImage("media-123", offlineItemId = "entry-7"),
                    RocheImageModel.PublicImage(
                        "https://cdn.example.com/fallback.png",
                        offlineItemId = "entry-7",
                    ),
                ),
                entryModels,
            )

            // recordOutcome must NOT evaluate diskCacheProvider on success or non-failure outcomes
            try {
                val diskCacheLookups = AtomicInteger(0)
                val pipeline =
                    RocheImageSourcePipeline(
                        mediaStorageLayout = MediaStorageLayout(null),
                        serverApi = tailnetServerApi(HttpTransport { HttpResponse(500, "") }),
                        settings = env.settings,
                    )
                pipeline.recordOutcome(validPublic, succeeded = true, throwable = null) {
                    diskCacheLookups.incrementAndGet()
                    null
                }
                pipeline.recordOutcome(
                    validPublic,
                    succeeded = false,
                    throwable = ImageCooldownException(validPublic.url),
                ) {
                    diskCacheLookups.incrementAndGet()
                    null
                }
                pipeline.recordOutcome(
                    validServer,
                    succeeded = false,
                    throwable = ServerMediaUnavailableException(validServer.mediaId),
                ) {
                    diskCacheLookups.incrementAndGet()
                    null
                }
                pipeline.recordOutcome(
                    validPublic,
                    succeeded = false,
                    throwable = CancellationException("cancelled"),
                ) {
                    diskCacheLookups.incrementAndGet()
                    null
                }
                assertEquals(0, diskCacheLookups.get())

                // Only a genuine load/decode failure touches diskCacheProvider (on IO)
                pipeline.recordOutcome(
                    validPublic,
                    succeeded = false,
                    throwable = IOException("decode failed"),
                ) {
                    diskCacheLookups.incrementAndGet()
                    null
                }
                assertEquals(1, diskCacheLookups.get())
            } finally {
                env.close()
            }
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
