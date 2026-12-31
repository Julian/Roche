package com.grayvines.roche.data.remote

import androidx.media3.common.PlaybackException
import com.grayvines.roche.core.EXTERNAL_BROWSER_USER_AGENT
import com.grayvines.roche.core.isPublicInetAddress
import com.grayvines.roche.core.isPublicResolvedInetAddress
import com.grayvines.roche.playback.ROCHE_AUDIO_USER_AGENT
import com.grayvines.roche.playback.cast.CastAudioSourceResolver
import com.grayvines.roche.playback.createAudioOkHttpClient
import com.grayvines.roche.playback.defaultPlaybackUri
import com.grayvines.roche.playback.formatMedia3PlaybackErrorDetail
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PodcastDownloadNetworkingTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `PublicPinnedDns permits well-known NAT64 public IPv4 while blocking private NAT64 and raw literals`() {
        val nat64Public = InetAddress.getByName("64:ff9b::3.226.15.8")
        assertFalse(isPublicInetAddress(nat64Public))
        assertTrue(isPublicResolvedInetAddress(nat64Public))
        assertEquals(
            listOf(nat64Public),
            PublicPinnedDns(resolveAddresses = { arrayOf(nat64Public) })
                .lookup("serve.castfire.com"),
        )

        // Raw URL literals in 64:ff9b::/96 must still be rejected by URL syntax validation.
        assertThrows(IOException::class.java) {
            validatePublicHttpTarget("https://[64:ff9b::3.226.15.8]/audio.mp3")
        }

        // Private/special embedded IPv4 and local-use NAT64 remain strictly blocked in DNS too.
        listOf(
                "64:ff9b::127.0.0.1",
                "64:ff9b::10.0.0.1",
                "64:ff9b::169.254.169.254",
                "64:ff9b::100.64.0.1",
                "64:ff9b::192.168.1.1",
                "64:ff9b::192.0.2.1",
                "64:ff9b:1::3.226.15.8",
            )
            .forEach { badIp ->
                val addr = InetAddress.getByName(badIp)
                assertFalse(isPublicResolvedInetAddress(addr), "Expected blocked NAT64 IP: $badIp")
                assertThrows(
                    UnknownHostException::class.java,
                    {
                        PublicPinnedDns(resolveAddresses = { arrayOf(addr) })
                            .lookup("cdn.example.com")
                    },
                    "Expected PublicPinnedDns to block: $badIp",
                )
            }
    }

    @Test
    fun `podcast download and audio clients follow multi-hop DAI redirect chains past 5 hops`() =
        runTest {
            val payload = ByteArray(16_384) { idx -> (idx % 251).toByte() }
            val hopTargets =
                mapOf(
                    "https://pdst.fm/e/ep.mp3" to "https://tracking.swap.fm/track/abc/ep.mp3",
                    "https://tracking.swap.fm/track/abc/ep.mp3" to "https://pscrb.fm/rss/p/ep.mp3",
                    "https://pscrb.fm/rss/p/ep.mp3" to "https://serve.castfire.com/audio/ep.mp3",
                    "https://serve.castfire.com/audio/ep.mp3" to
                        "https://d2ffk1w24woq0d.cloudfront.net/audio/123~ep.mp3?spec=abc",
                    "https://d2ffk1w24woq0d.cloudfront.net/audio/123~ep.mp3?spec=abc" to
                        "https://d2ffk1w24woq0d.cloudfront.net/audio/123~ep.mp3?spec=abc&attempt=1",
                    "https://d2ffk1w24woq0d.cloudfront.net/audio/123~ep.mp3?spec=abc&attempt=1" to
                        "https://d2ffk1w24woq0d.cloudfront.net/audio/123~ep.mp3?spec=abc&attempt=2",
                    "https://d2ffk1w24woq0d.cloudfront.net/audio/123~ep.mp3?spec=abc&attempt=2" to
                        "https://cdn.final.example/audio/ep.mp3",
                )
            val mockBase =
                OkHttpClient.Builder()
                    .addInterceptor(
                        Interceptor { chain ->
                            val req = chain.request()
                            val url = req.url.toString()
                            val next = hopTargets[url]
                            when {
                                next != null ->
                                    mockResponse(req, 302, headers = mapOf("Location" to next))
                                url == "https://cdn.final.example/audio/ep.mp3" ->
                                    mockResponse(req, 200, bodyBytes = payload)
                                url.startsWith("https://loop.example.com/hop") ->
                                    mockResponse(
                                        req,
                                        302,
                                        headers =
                                            mapOf("Location" to "https://loop.example.com/hop"),
                                    )
                                else -> error("Unexpected URL: $url")
                            }
                        }
                    )
                    .build()

            val transport =
                PinnedPublicHttpTransport(client = mockBase, isCleartextPermitted = { false })
            val targetFile = File(tempDir, "search_engine.mp3")
            val progressEvents = CopyOnWriteArrayList<Pair<Long, Long?>>()
            val streamResult =
                transport.streamToFileDetailed(
                    request = HttpRequest("GET", "https://pdst.fm/e/ep.mp3"),
                    targetFile = targetFile,
                    maxBytes = 1024L * 1024L,
                    onProgress = { bytes, total -> progressEvents.add(bytes to total) },
                )
            assertEquals(StreamToFileResult.Success(payload.size.toLong()), streamResult)
            assertArrayEquals(payload, targetFile.readBytes())
            assertTrue(progressEvents.isNotEmpty())
            assertEquals(0L to payload.size.toLong(), progressEvents.first())
            assertEquals(payload.size.toLong() to payload.size.toLong(), progressEvents.last())

            // Streaming audio OkHttp client also follows the 7-hop DAI redirect chain.
            val audioClient =
                createAudioOkHttpClient(baseClient = mockBase, isCleartextPermitted = { false })
            audioClient
                .newCall(Request.Builder().url("https://pdst.fm/e/ep.mp3").build())
                .execute()
                .use { response ->
                    assertEquals(200, response.code)
                    assertArrayEquals(payload, response.body.bytes())
                }

            // Exceeding STREAM_MAX_REDIRECTS still terminates cleanly with TOO_MANY_REDIRECTS.
            val loopResult =
                transport.streamToFileDetailed(
                    request = HttpRequest("GET", "https://loop.example.com/hop"),
                    targetFile = File(tempDir, "loop.mp3"),
                    maxBytes = 1024L,
                )
            assertEquals(
                StreamFailureReason.TOO_MANY_REDIRECTS,
                (loopResult as StreamToFileResult.Failure).reason,
            )
        }

    @Test
    fun `non-authority URL encoding handles podcast query chars while keeping authority strict`() =
        runTest {
            val complexUrl =
                "https://cdn.example.com/audio/ep[1].mp3?tags=news|tech&meta={\"a\":1}&pct=50%&v=^2"
            val validated = validatePublicHttpTarget(complexUrl)
            assertEquals("cdn.example.com", validated.asciiHost)
            assertTrue(validated.canonicalUrl.contains("%5B1%5D"))
            assertTrue(validated.canonicalUrl.contains("news%7Ctech"))
            assertTrue(validated.canonicalUrl.contains("pct=50%25"))
            assertTrue(CastAudioSourceResolver.isValidPublicCastUrl(complexUrl))

            val resolvedLocation =
                resolveRedirectUrl(
                    baseUrl = "https://tracker.example.com/start",
                    location =
                        "https://cdn.example.com/ep.mp3?ctx=a|b&arr=[1,2]&ref=https://x.test/y|z",
                )
            assertEquals(
                "https://cdn.example.com/ep.mp3?ctx=a%7Cb&arr=%5B1,2%5D&ref=https://x.test/y%7Cz",
                resolvedLocation,
            )

            // Relative redirect containing "://" inside a query parameter still encodes safely.
            val relativeWithUrlParam =
                resolveRedirectUrl(
                    baseUrl = "https://tracker.example.com/start",
                    location = "/next?dest=https://cdn.example.com/a|b",
                )
            assertEquals(
                "https://tracker.example.com/next?dest=https://cdn.example.com/a%7Cb",
                relativeWithUrlParam,
            )

            // Authority smuggling / credentials / control characters remain strictly blocked.
            listOf(
                    "https://user:pass@cdn.example.com/ep.mp3",
                    "https://127.0.0.1\\@cdn.example.com/ep.mp3",
                    "https://cdn.example.com%2f@evil.example/ep.mp3",
                    "https://cdn.example.com/ep.mp3\r\nX-Injected: 1",
                )
                .forEach { badUrl ->
                    assertThrows(
                        IOException::class.java,
                        { validatePublicHttpTarget(badUrl) },
                        "Expected rejection for unsafe URL: $badUrl",
                    )
                    assertFalse(CastAudioSourceResolver.isValidPublicCastUrl(badUrl))
                }
        }

    @Test
    fun `streamToFileDetailed reports indeterminate progress and typed HTTP or size failures`() =
        runTest {
            val chunkedPayload = "podcast-audio-bytes".toByteArray()
            val mockBase =
                OkHttpClient.Builder()
                    .addInterceptor(
                        Interceptor { chain ->
                            val req = chain.request()
                            when (req.url.encodedPath) {
                                "/chunked.mp3" -> chunkedMockResponse(req, chunkedPayload)
                                "/forbidden.mp3" -> mockResponse(req, 403)
                                "/empty.mp3" -> mockResponse(req, 200, bodyBytes = ByteArray(0))
                                "/huge.mp3" -> mockResponse(req, 200, bodyBytes = ByteArray(64))
                                else -> error("Unexpected path: ${req.url.encodedPath}")
                            }
                        }
                    )
                    .build()
            val transport =
                PinnedPublicHttpTransport(client = mockBase, isCleartextPermitted = { false })

            val events = CopyOnWriteArrayList<Pair<Long, Long?>>()
            val ok =
                transport.streamToFileDetailed(
                    request = HttpRequest("GET", "https://cdn.example.com/chunked.mp3"),
                    targetFile = File(tempDir, "chunked.mp3"),
                    maxBytes = 1024L,
                    onProgress = { bytes, total -> events.add(bytes to total) },
                )
            assertEquals(StreamToFileResult.Success(chunkedPayload.size.toLong()), ok)
            assertTrue(events.all { (_, total) -> total == null })
            assertEquals(chunkedPayload.size.toLong(), events.last().first)

            val forbidden =
                transport.streamToFileDetailed(
                    request = HttpRequest("GET", "https://cdn.example.com/forbidden.mp3"),
                    targetFile = File(tempDir, "forbidden.mp3"),
                    maxBytes = 1024L,
                ) as StreamToFileResult.Failure
            assertEquals(StreamFailureReason.HTTP_ERROR, forbidden.reason)
            assertEquals(403, forbidden.httpStatusCode)

            val empty =
                transport.streamToFileDetailed(
                    request = HttpRequest("GET", "https://cdn.example.com/empty.mp3"),
                    targetFile = File(tempDir, "empty.mp3"),
                    maxBytes = 1024L,
                ) as StreamToFileResult.Failure
            assertEquals(StreamFailureReason.EMPTY_RESPONSE, empty.reason)

            val tooLarge =
                transport.streamToFileDetailed(
                    request = HttpRequest("GET", "https://cdn.example.com/huge.mp3"),
                    targetFile = File(tempDir, "huge.mp3"),
                    maxBytes = 16L,
                ) as StreamToFileResult.Failure
            assertEquals(StreamFailureReason.FILE_TOO_LARGE, tooLarge.reason)

            val blockedHost =
                transport.streamToFileDetailed(
                    request = HttpRequest("GET", "https://127.0.0.1/private.mp3"),
                    targetFile = File(tempDir, "private.mp3"),
                    maxBytes = 1024L,
                ) as StreamToFileResult.Failure
            assertEquals(StreamFailureReason.HOST_OR_IP_BLOCKED, blockedHost.reason)
            assertNull(blockedHost.httpStatusCode)
        }

    @Test
    fun `URL upgrades pathless redirects duplicate fragments NBSP Cast and log redaction behave safely`() {
        // Explicit :80 port must be dropped when upgrading http:// -> https://.
        val upgraded =
            validateAndUpgradePublicUrl(
                rawUrl = "http://cdn.example.com:80/audio/ep.mp3?a=1|2",
                isCleartextPermitted = { false },
            )
        assertEquals("https://cdn.example.com/audio/ep.mp3?a=1%7C2", upgraded.canonicalUrl)

        // Pathless base URLs must resolve relative Locations cleanly without authority gluing.
        assertEquals(
            "https://cdn.example.com/ep.mp3",
            resolveRedirectUrl("https://cdn.example.com", "ep.mp3"),
        )
        assertEquals(
            "https://cdn.example.com/.evil.com/x",
            resolveRedirectUrl("https://cdn.example.com", ".evil.com/x"),
        )

        // Duplicate '#' and NBSP encode safely; fragments are stripped on canonical HTTP URLs;
        // control chars (including trailing NUL) and invalid schemes are rejected across all
        // entrypoints.
        assertEquals(
            "https://cdn.example.com/ep%C2%A01.mp3#sec%23sub",
            encodeNonAuthorityHttpUrlChars("https://cdn.example.com/ep\u00A01.mp3#sec#sub"),
        )
        val dupFrag = validatePublicHttpTarget("https://cdn.example.com/ep\u00A01.mp3#sec#sub")
        assertEquals("https://cdn.example.com/ep%C2%A01.mp3", dupFrag.canonicalUrl)
        assertThrows(IOException::class.java) {
            validatePublicHttpTarget("https://cdn.example.com/ep.mp3\u0000")
        }
        assertThrows(IOException::class.java) {
            validateAndUpgradePublicUrl("https://cdn.example.com/ep.mp3\u0000") { false }
        }
        assertThrows(IOException::class.java) {
            validateAndUpgradePublicUrl("http://cdn.example.com/ep.mp3\u0000") { false }
        }
        assertNull(
            CastAudioSourceResolver.canonicalizePublicCastUrl(
                "https://cdn.example.com/ep.mp3\u0000"
            )
        )
        assertNull(defaultPlaybackUri("https://cdn.example.com/ep.mp3\u0000"))
        assertNull(resolveRedirectUrl("https://cdn.example.com/start", "/next\u0000"))
        assertThrows(IOException::class.java) {
            validatePublicHttpTarget("1http://cdn.example.com/ep.mp3")
        }

        // Media3 audio streaming aligns User-Agent with non-bot external fetcher UA.
        assertEquals(EXTERNAL_BROWSER_USER_AGENT, ROCHE_AUDIO_USER_AGENT)
        assertFalse(ROCHE_AUDIO_USER_AGENT.contains("http", ignoreCase = true))

        // Disallowed MIME type checks cover text/*, image/*, *+xml, and *+json.
        assertTrue(isDisallowedAudioOrBinaryContentType("application/rss+xml; charset=utf-8"))
        assertTrue(isDisallowedAudioOrBinaryContentType("application/problem+json"))
        assertTrue(isDisallowedAudioOrBinaryContentType("text/csv"))
        assertTrue(isDisallowedAudioOrBinaryContentType("image/png"))
        assertFalse(isDisallowedAudioOrBinaryContentType("audio/mpeg"))
        assertFalse(isDisallowedAudioOrBinaryContentType("application/octet-stream"))
        assertFalse(isDisallowedAudioOrBinaryContentType("application/pdf"))

        // Cast resolvers emit encoded canonical URLs while preserving public HTTP/HTTPS schemes.
        assertEquals(
            "https://cdn.example.com/ep%5B1%5D.mp3?tag=a%7Cb",
            CastAudioSourceResolver.resolvePublicAudioUrl(
                remoteAudioUrl = "https://cdn.example.com/ep[1].mp3?tag=a|b",
                fallbackSource = null,
            ),
        )
        assertEquals(
            "https://cdn.example.com/art%5B1%5D.jpg?q=a%7Cb",
            CastAudioSourceResolver.resolvePublicArtworkUrl(
                "https://cdn.example.com/art[1].jpg?q=a|b"
            ),
        )

        // Log redaction strips userinfo, path, and query tokens.
        assertEquals(
            "https://cdn.example.com/<redacted>",
            redactUrlForLog("https://user:secret@cdn.example.com/private/token/ep.mp3?key=abc"),
        )
        assertEquals("[redacted-url]", redactUrlForLog("/data/local/secret.mp3"))
    }

    @Test
    fun `stream validation rejects 206 204 gzip and HTML markup payloads and classifies storage or timeout`() =
        runTest {
            val htmlErrorPage =
                "<!DOCTYPE html><html><body>Access Denied</body></html>".toByteArray()
            val mockBase =
                OkHttpClient.Builder()
                    .addInterceptor(
                        Interceptor { chain ->
                            val req = chain.request()
                            when (req.url.encodedPath) {
                                "/partial.mp3" ->
                                    mockResponse(req, 206, bodyBytes = "part".toByteArray())
                                "/nocontent.mp3" -> mockResponse(req, 204)
                                "/gzipped.mp3" ->
                                    mockResponse(
                                        req,
                                        200,
                                        bodyBytes = "compressed".toByteArray(),
                                        headers = mapOf("Content-Encoding" to "gzip"),
                                    )
                                "/html-header.mp3" ->
                                    mockResponse(
                                        req,
                                        200,
                                        bodyBytes = htmlErrorPage,
                                        headers =
                                            mapOf("Content-Type" to "text/html; charset=utf-8"),
                                    )
                                "/html-octets.mp3" ->
                                    mockResponse(
                                        req,
                                        200,
                                        bodyBytes = htmlErrorPage,
                                        headers =
                                            mapOf("Content-Type" to "application/octet-stream"),
                                    )
                                "/interrupted.mp3" -> throw InterruptedIOException("read aborted")
                                else -> error("Unexpected path: ${req.url.encodedPath}")
                            }
                        }
                    )
                    .build()
            val transport =
                PinnedPublicHttpTransport(client = mockBase, isCleartextPermitted = { false })
            val fetcher = PublicWebFetcher(transport = transport)

            val partial =
                transport.streamToFileDetailed(
                    request = HttpRequest("GET", "https://cdn.example.com/partial.mp3"),
                    targetFile = File(tempDir, "partial.mp3"),
                    maxBytes = 1024L,
                ) as StreamToFileResult.Failure
            assertEquals(StreamFailureReason.HTTP_ERROR, partial.reason)
            assertEquals(206, partial.httpStatusCode)

            val noContent =
                transport.streamToFileDetailed(
                    request = HttpRequest("GET", "https://cdn.example.com/nocontent.mp3"),
                    targetFile = File(tempDir, "nocontent.mp3"),
                    maxBytes = 1024L,
                ) as StreamToFileResult.Failure
            assertEquals(StreamFailureReason.HTTP_ERROR, noContent.reason)
            assertEquals(204, noContent.httpStatusCode)

            val gzipped =
                transport.streamToFileDetailed(
                    request = HttpRequest("GET", "https://cdn.example.com/gzipped.mp3"),
                    targetFile = File(tempDir, "gzipped.mp3"),
                    maxBytes = 1024L,
                ) as StreamToFileResult.Failure
            assertEquals(StreamFailureReason.INVALID_CONTENT_TYPE, gzipped.reason)

            val htmlHeaderFile = File(tempDir, "html_header.mp3")
            val htmlHeader =
                fetcher.streamBinaryToFileDetailed(
                    fileUrl = "https://cdn.example.com/html-header.mp3",
                    targetFile = htmlHeaderFile,
                    rejectMarkupPayload = true,
                ) as StreamToFileResult.Failure
            assertEquals(StreamFailureReason.INVALID_CONTENT_TYPE, htmlHeader.reason)
            assertFalse(htmlHeaderFile.exists())

            val htmlOctetsFile = File(tempDir, "html_octets.mp3")
            val htmlOctets =
                fetcher.streamBinaryToFileDetailed(
                    fileUrl = "https://cdn.example.com/html-octets.mp3",
                    targetFile = htmlOctetsFile,
                    rejectMarkupPayload = true,
                ) as StreamToFileResult.Failure
            assertEquals(StreamFailureReason.INVALID_CONTENT_TYPE, htmlOctets.reason)
            assertFalse(htmlOctetsFile.exists())

            val timedOut =
                transport.streamToFileDetailed(
                    request = HttpRequest("GET", "https://cdn.example.com/interrupted.mp3"),
                    targetFile = File(tempDir, "interrupted.mp3"),
                    maxBytes = 1024L,
                ) as StreamToFileResult.Failure
            assertEquals(StreamFailureReason.TIMEOUT, timedOut.reason)

            // Non-directory parent blocks staging file creation -> STORAGE_ERROR.
            val blockingFile = File(tempDir, "not_a_dir").apply { writeText("x") }
            val storageErr =
                copyStreamToTargetFileDetailed(
                    input = "audio".byteInputStream(),
                    targetFile = File(blockingFile, "ep.mp3"),
                    maxBytes = 1024L,
                )
                    as StreamToFileResult.Failure
            assertEquals(StreamFailureReason.STORAGE_ERROR, storageErr.reason)
        }

    @Test
    fun `StreamProgressThrottle rate-limits intermediate ticks while reporting first and final bytes`() {
        var nowNs = 1_000_000_000L
        val reported = mutableListOf<Pair<Long, Long?>>()
        val throttle =
            StreamProgressThrottle(
                listener = { bytes, total -> reported.add(bytes to total) },
                totalBytes = 1000L,
                nanoClock = { nowNs },
            )
        throttle.maybeReport(100L) // First bytes reported immediately.
        nowNs += 50_000_000L
        throttle.maybeReport(300L) // Within 200ms window -> suppressed.
        nowNs += 200_000_000L
        throttle.maybeReport(600L) // Past 200ms window -> reported.
        nowNs += 10_000_000L
        throttle.maybeReport(900L) // Suppressed.
        throttle.reportFinal(1000L) // Always reported on completion.
        assertEquals(listOf(100L to 1000L, 600L to 1000L, 1000L to 1000L), reported)
    }

    @Test
    fun `formatMedia3PlaybackErrorDetail and defaultPlaybackUri classify causes and block unsafe URLs`() {
        assertNull(defaultPlaybackUri(""))
        assertNull(defaultPlaybackUri("https://127.0.0.1/private.mp3"))
        assertNull(defaultPlaybackUri("javascript:alert(1)"))

        assertEquals(
            "server error",
            formatMedia3PlaybackErrorDetail(null, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS),
        )
        assertEquals(
            "audio file not found",
            formatMedia3PlaybackErrorDetail(null, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND),
        )
        assertEquals(
            "connection timed out",
            formatMedia3PlaybackErrorDetail(
                SocketTimeoutException("timed out"),
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            ),
        )
        assertEquals(
            "connection timed out",
            formatMedia3PlaybackErrorDetail(
                InterruptedIOException("canceled"),
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            ),
        )
        assertEquals(
            "too many redirects",
            formatMedia3PlaybackErrorDetail(
                IOException(TOO_MANY_REDIRECTS_MESSAGE),
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            ),
        )
        assertEquals(
            "host blocked",
            formatMedia3PlaybackErrorDetail(
                IOException("Blocked private IP target"),
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            ),
        )
        // UnknownHostException thrown by PublicPinnedDns with "Blocked ..." must classify as
        // "host blocked" rather than transient "host unreachable".
        assertEquals(
            "host blocked",
            formatMedia3PlaybackErrorDetail(
                UnknownHostException("Blocked private or local IP for upstream host: cdn.example"),
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            ),
        )
        assertEquals(
            "host unreachable",
            formatMedia3PlaybackErrorDetail(
                UnknownHostException("no host"),
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            ),
        )
        assertEquals(
            "invalid audio URL",
            formatMedia3PlaybackErrorDetail(
                IOException("Malformed URL"),
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            ),
        )
        assertEquals(
            "unsupported audio format",
            formatMedia3PlaybackErrorDetail(
                null,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            ),
        )
    }

    @Test
    fun `ServerPinnedDns and PublicPinnedDns handle NAT64 scoped IPv6 host ports and fullwidth chars`() {
        val nat64Public = InetAddress.getByName("64:ff9b::93.184.216.34")
        val nat64Local = InetAddress.getByName("64:ff9b:1::93.184.216.34")
        assertEquals(
            listOf(nat64Public),
            ServerPinnedDns(resolveAddresses = { arrayOf(nat64Public) })
                .lookup("server.example.com"),
        )
        assertThrows(UnknownHostException::class.java) {
            ServerPinnedDns(resolveAddresses = { arrayOf(nat64Local) }).lookup("server.example.com")
        }
        listOf(
                "127.0.0.1:8080",
                "[127.0.0.1:8080]",
                "[::1]:8080",
                "server\uFF05example.com",
                "server\uFF1A8080",
            )
            .forEach { badHost ->
                assertThrows(
                    UnknownHostException::class.java,
                    {
                        ServerPinnedDns(resolveAddresses = { arrayOf(nat64Public) }).lookup(badHost)
                    },
                    "Expected ServerPinnedDns to reject host: $badHost",
                )
            }
        val scopedNat64 = Inet6Address.getByAddress("serve.castfire.com", nat64Public.address, 1)
        assertThrows(UnknownHostException::class.java) {
            PublicPinnedDns(resolveAddresses = { arrayOf(scopedNat64) })
                .lookup("serve.castfire.com")
        }
    }
}

private fun chunkedMockResponse(request: Request, bodyBytes: ByteArray): Response =
    Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(Buffer().write(bodyBytes).asResponseBody(contentLength = -1L))
        .build()

private fun mockResponse(
    request: Request,
    code: Int,
    bodyBytes: ByteArray = ByteArray(0),
    headers: Map<String, String> = emptyMap(),
): Response {
    val contentType =
        headers.entries
            .firstOrNull { (k, _) -> k.equals("Content-Type", ignoreCase = true) }
            ?.value
            ?.toMediaType()
    val builder =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(bodyBytes.toResponseBody(contentType))
    headers.forEach { (name, value) -> builder.header(name, value) }
    return builder.build()
}
