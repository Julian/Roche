package com.grayvines.roche.data.remote

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.buffer
import okio.source
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StrictGzipAndStreamingEdgeCasesTest {
    @Test
    fun `ThresholdGzipOutputStream enforces exact 4096 boundary for single-byte and straddling writes`() {
        val below = ByteArray(4_095) { 'a'.code.toByte() }
        val belowBody = encodeJsonWithGzipThreshold(4_096) { out -> out.write(below) }
        assertFalse(belowBody.isGzipped)
        assertEquals(4_095, belowBody.byteCount)
        assertArrayEquals(below, belowBody.bytes.copyOf(belowBody.byteCount))

        val exact = ByteArray(4_096) { 'b'.code.toByte() }
        val exactBody = encodeJsonWithGzipThreshold(4_096) { out -> out.write(exact) }
        assertTrue(exactBody.isGzipped)
        assertArrayEquals(exact, gunzipBytes(exactBody.bytes.copyOf(exactBody.byteCount)))

        val above = ByteArray(4_097) { 'c'.code.toByte() }
        val aboveBody = encodeJsonWithGzipThreshold(4_096) { out -> out.write(above) }
        assertTrue(aboveBody.isGzipped)
        assertArrayEquals(above, gunzipBytes(aboveBody.bytes.copyOf(aboveBody.byteCount)))

        // Multi-byte write straddling 4,096 boundary (4,090 + 16 = 4,106)
        val firstPart = ByteArray(4_090) { 'd'.code.toByte() }
        val secondPart = ByteArray(16) { 'e'.code.toByte() }
        val straddleBody =
            encodeJsonWithGzipThreshold(4_096) { out ->
                out.write(firstPart)
                out.write(secondPart)
            }
        assertTrue(straddleBody.isGzipped)
        assertArrayEquals(
            firstPart + secondPart,
            gunzipBytes(straddleBody.bytes.copyOf(straddleBody.byteCount)),
        )

        // Single-byte write(Int) crossing 4,096 (4,095 + 1)
        val oneByteCross =
            encodeJsonWithGzipThreshold(4_096) { out ->
                out.write(below)
                out.write('Z'.code)
            }
        assertTrue(oneByteCross.isGzipped)
        assertArrayEquals(
            below + byteArrayOf('Z'.code.toByte()),
            gunzipBytes(oneByteCross.bytes.copyOf(oneByteCross.byteCount)),
        )
    }

    @Test
    fun `StrictGzipInputStream handles zero-available chunked multi-member optional headers and strict errors`() =
        runTest {
            val peerJson =
                """{"server_peer_id":"srv-strict","sync_seq":11,"server_hlc":"001795100000011-0000-srv-strict","sync_timestamp":"2026-09-01T00:00:00Z"}"""
            val part1 = gzipBytes(peerJson.substring(0, 35).toByteArray(Charsets.UTF_8))
            val part2 = gzipBytes(peerJson.substring(35).toByteArray(Charsets.UTF_8))
            val multiMember = part1 + part2

            // Custom InputStream that returns 0 from available() and yields tiny 7-byte chunks:
            // GZIPInputStream would silently drop member 2, StrictGzipInputStream decodes both!
            val decodedMulti =
                StrictGzipInputStream(ZeroAvailableChunkedInputStream(multiMember, chunkSize = 7))
                    .use { it.readBytes() }
            assertEquals(peerJson, decodedMulti.toString(Charsets.UTF_8))

            // Optional RFC 1952 header fields (FEXTRA + FNAME + FCOMMENT + FHCRC)
            val fullHeaderGzip = buildFullOptionalHeaderGzip(peerJson.toByteArray(Charsets.UTF_8))
            val decodedHeader =
                StrictGzipInputStream(ByteArrayInputStream(fullHeaderGzip)).use { it.readBytes() }
            assertEquals(peerJson, decodedHeader.toString(Charsets.UTF_8))

            // Valid gzip + trailing non-gzip garbage -> IOException (NOT silently ignored!)
            val trailingJunk = gzipBytes(peerJson.toByteArray()) + "trailing-garbage".toByteArray()
            val junkErr = runCatching {
                StrictGzipInputStream(ByteArrayInputStream(trailingJunk)).use { it.readBytes() }
            }
                .exceptionOrNull()
            assertTrue(junkErr is IOException)
            assertFalse(junkErr is ResponseTooLargeException)

            // Truncated gzip trailer (missing last 2 bytes of 8-byte trailer) -> IOException
            val validGz = gzipBytes(peerJson.toByteArray())
            val truncatedTrailer = validGz.copyOf(validGz.size - 2)
            val truncErr = runCatching {
                StrictGzipInputStream(ByteArrayInputStream(truncatedTrailer)).use { it.readBytes() }
            }
                .exceptionOrNull()
            assertTrue(truncErr is IOException)

            // CancellableBoundedInputStream clamps read(b, off, len) so delegate is never read
            // past maxBytes + 1 even when caller requests 16 KiB.
            val totalReadFromDelegate = AtomicInteger(0)
            val countingSource =
                object : InputStream() {
                    override fun read(): Int {
                        totalReadFromDelegate.incrementAndGet()
                        return 'A'.code
                    }

                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        b.fill('A'.code.toByte(), off, off + len)
                        totalReadFromDelegate.addAndGet(len)
                        return len
                    }
                }
            val bounded =
                CancellableBoundedInputStream(
                    delegate = countingSource,
                    maxBytes = 100L,
                    coroutineContext = coroutineContext,
                )
            val clampErr = runCatching { bounded.read(ByteArray(16_384)) }.exceptionOrNull()
            assertTrue(clampErr is ResponseTooLargeException)
            assertEquals(101, totalReadFromDelegate.get())
        }

    @Test
    fun `streaming inbound JSON enforces exact budget trailing wire overflow charsets empty bodies and gzipped RFC 9457 errors`() =
        runTest {
            val peerJson = """{"server_peer_id":"srv-edge","sync_seq":5}"""
            val peerBytes = peerJson.toByteArray(Charsets.UTF_8)
            val validGz = gzipBytes(peerBytes)
            val utf16LeBom = UTF16_LE_BOM_BYTES + peerJson.toByteArray(Charsets.UTF_16LE)
            val latin1Json =
                """{"server_peer_id":"srv-latin1","sync_seq":6,"active_peers":[{"peer_id":"p1","device_name":"Caf"""
                    .toByteArray(Charsets.US_ASCII) +
                    byteArrayOf(0xE9.toByte()) +
                    "\"}]}".toByteArray(Charsets.US_ASCII)
            val gzip429 =
                gzipBytes(
                    """{"type":"urn:roche:problem:pairing-rate-limited","title":"Too Many Requests","status":429,"detail":"Slow down","retry_after_seconds":30}"""
                        .toByteArray(Charsets.UTF_8)
                )

            val mockClient =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        when (req.url.encodedPath) {
                            "/exact-id" -> buildZeroAvailResponse(req, peerBytes)
                            "/over-id" -> buildZeroAvailResponse(req, peerBytes + ' '.code.toByte())
                            "/exact-gz" ->
                                buildZeroAvailResponse(
                                    req = req,
                                    bodyBytes = validGz,
                                    headers = listOf("Content-Encoding" to "gzip"),
                                )
                            "/utf16" -> buildZeroAvailResponse(req, utf16LeBom)
                            "/latin1" ->
                                buildZeroAvailResponse(
                                    req = req,
                                    bodyBytes = latin1Json,
                                    contentType = "application/json; charset=iso-8859-1",
                                )
                            "/empty-204" -> buildZeroAvailResponse(req, ByteArray(0), code = 204)
                            "/empty-gz" ->
                                buildZeroAvailResponse(
                                    req = req,
                                    bodyBytes = ByteArray(0),
                                    headers = listOf("Content-Encoding" to "gzip"),
                                )
                            "/api/v1/sync/peer" ->
                                buildZeroAvailResponse(
                                    req = req,
                                    bodyBytes = gzip429,
                                    code = 429,
                                    headers = listOf("Content-Encoding" to "gzip"),
                                    contentType = "application/problem+json",
                                )
                            else -> error("Unexpected path: ${req.url.encodedPath}")
                        }
                    }
                    .build()

            val vpnCheck = VpnTransportCheck { true }
            val transport = ServerOkHttpTransport(vpnCheck = vpnCheck, serverClient = mockClient)
            try {
                // Exact maxResponseBytes succeeds (identity and gzip)
                val exactId =
                    transport.executeStreamingJson(
                        request =
                            HttpRequest(
                                method = "GET",
                                url = "$EDGE_SERVER_URL/exact-id",
                                maxResponseBytes = peerBytes.size,
                            ),
                        decodeStream = ::parsePeerSyncResponseStream,
                        decodeString = ::parsePeerSyncResponseJson,
                    )
                assertEquals("srv-edge", exactId.parsedBody?.serverPeerId)

                val exactGz =
                    transport.executeStreamingJson(
                        request =
                            HttpRequest(
                                method = "GET",
                                url = "$EDGE_SERVER_URL/exact-gz",
                                maxResponseBytes = maxOf(peerBytes.size, validGz.size),
                            ),
                        decodeStream = ::parsePeerSyncResponseStream,
                        decodeString = ::parsePeerSyncResponseJson,
                    )
                assertEquals("srv-edge", exactGz.parsedBody?.serverPeerId)

                // maxResponseBytes + 1 throws ResponseTooLargeException
                val overIdErr = runCatching {
                    transport.executeStreamingJson(
                        request =
                            HttpRequest(
                                method = "GET",
                                url = "$EDGE_SERVER_URL/over-id",
                                maxResponseBytes = peerBytes.size,
                            ),
                        decodeStream = ::parsePeerSyncResponseStream,
                        decodeString = ::parsePeerSyncResponseJson,
                    )
                }
                    .exceptionOrNull()
                assertTrue(overIdErr is ResponseTooLargeException)

                // UTF-16LE BOM and ISO-8859-1 charset fallback decode cleanly
                val utf16Res =
                    transport.executeStreamingJson(
                        request = HttpRequest("GET", "$EDGE_SERVER_URL/utf16"),
                        decodeStream = ::parsePeerSyncResponseStream,
                        decodeString = ::parsePeerSyncResponseJson,
                    )
                assertEquals("srv-edge", utf16Res.parsedBody?.serverPeerId)

                val latin1Res =
                    transport.executeStreamingJson(
                        request = HttpRequest("GET", "$EDGE_SERVER_URL/latin1"),
                        decodeStream = ::parsePeerSyncResponseStream,
                        decodeString = ::parsePeerSyncResponseJson,
                    )
                assertEquals("Café", latin1Res.parsedBody?.activePeers?.single()?.deviceName)

                // Empty 204 and empty gzip 200 throw ApiProtocolException
                for (path in listOf("/empty-204", "/empty-gz")) {
                    val emptyErr = runCatching {
                        transport.executeStreamingJson(
                            request = HttpRequest("GET", "$EDGE_SERVER_URL$path"),
                            decodeStream = ::parsePeerSyncResponseStream,
                            decodeString = ::parsePeerSyncResponseJson,
                        )
                    }
                        .exceptionOrNull()
                    assertTrue(
                        emptyErr is ApiProtocolException,
                        "Expected protocol error for $path",
                    )
                }

                // Gzipped non-2xx RFC 9457 error body parses cleanly into ProblemDetailsException
                val api = RocheServerApi(vpnCheck = vpnCheck, transport = transport)
                val problemErr = runCatching {
                    api.syncPeer(EDGE_SERVER_URL, "tok", PeerSyncRequestDto(peerId = "p1"))
                }
                    .exceptionOrNull()
                assertTrue(problemErr is ProblemDetailsException)
                val problem = problemErr as ProblemDetailsException
                assertEquals(429, problem.statusCode)
                assertEquals(RocheProblemTypes.PAIRING_RATE_LIMITED, problem.problemType)
                assertEquals(30L, problem.retryAfterSeconds)
            } finally {
                transport.close()
                shutdownOkHttpClient(mockClient)
            }
        }

    @Test
    fun `streaming inbound gzip enforces maxResponseBytes on trailing wire chunk and multi-member overflow`() =
        runTest {
            val peerBytes = """{"server_peer_id":"srv-edge","sync_seq":5}""".toByteArray()
            val validGz = gzipBytes(peerBytes)
            val trailingWireChunks = listOf(validGz, ByteArray(300) { 'X'.code.toByte() })
            val emptyGz = gzipBytes(ByteArray(0))
            val trailingMultiMemberOverflow = (1..15).fold(validGz) { acc, _ -> acc + emptyGz }

            val mockClient =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        when (req.url.encodedPath) {
                            "/trailing-wire-overflow" ->
                                buildChunkedZeroAvailResponse(
                                    req = req,
                                    chunks = trailingWireChunks,
                                    headers = listOf("Content-Encoding" to "gzip"),
                                )
                            "/trailing-gzip-wire-overflow" ->
                                buildZeroAvailResponse(
                                    req = req,
                                    bodyBytes = trailingMultiMemberOverflow,
                                    headers = listOf("Content-Encoding" to "gzip"),
                                )
                            else -> error("Unexpected path: ${req.url.encodedPath}")
                        }
                    }
                    .build()
            val transport =
                ServerOkHttpTransport(
                    vpnCheck = VpnTransportCheck { true },
                    serverClient = mockClient,
                )
            try {
                for (path in listOf("/trailing-wire-overflow", "/trailing-gzip-wire-overflow")) {
                    val trailingWireErr = runCatching {
                        transport.executeStreamingJson(
                            request =
                                HttpRequest(
                                    method = "GET",
                                    url = "$EDGE_SERVER_URL$path",
                                    maxResponseBytes = 256,
                                ),
                            decodeStream = ::parsePeerSyncResponseStream,
                            decodeString = ::parsePeerSyncResponseJson,
                        )
                    }
                        .exceptionOrNull()
                    assertTrue(
                        trailingWireErr is ResponseTooLargeException,
                        "Expected ResponseTooLargeException for $path, got $trailingWireErr",
                    )
                    assertEquals(256L, (trailingWireErr as ResponseTooLargeException).maxBytes)
                }
            } finally {
                transport.close()
                shutdownOkHttpClient(mockClient)
            }
        }

    @Test
    fun `executeStreamingJson handles 307 308 same-origin cross-origin and 301 302 303 redirects with explicit Content-Type`() =
        runTest {
            val serverSeen = CopyOnWriteArrayList<CapturedStreamingReq>()
            val publicSeen = CopyOnWriteArrayList<CapturedStreamingReq>()
            val okSyncBody = """{"server_peer_id":"srv-redir","sync_seq":1}""".toByteArray()

            val mockServer =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        serverSeen.add(captureReq(req))
                        when (req.url.encodedPath) {
                            "/same-307" -> redirectReply(req, 307, "/done")
                            "/same-308" -> redirectReply(req, 308, "/done")
                            "/cross-307" ->
                                redirectReply(req, 307, "https://public.example.com/sync-final")
                            "/cross-308" ->
                                redirectReply(req, 308, "https://public.example.com/sync-final")
                            "/to-get-301" -> redirectReply(req, 301, "/done")
                            "/to-get-302" -> redirectReply(req, 302, "/done")
                            "/to-get-303" -> redirectReply(req, 303, "/done")
                            "/done" -> buildZeroAvailResponse(req, okSyncBody)
                            else -> error("Unexpected server path: ${req.url.encodedPath}")
                        }
                    }
                    .build()
            val mockPublic =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        publicSeen.add(captureReq(req))
                        buildZeroAvailResponse(req, okSyncBody)
                    }
                    .build()

            val transport =
                ServerOkHttpTransport(
                    vpnCheck = VpnTransportCheck { true },
                    serverClient = mockServer,
                    publicClient = mockPublic,
                    isCleartextPermitted = { false },
                )
            try {
                val rawPayload = """{"peer_id":"redir","pad":"${"x".repeat(4_500)}"}"""
                val preparedGzip =
                    encodeJsonWithGzipThreshold(4_096) { out ->
                        out.write(rawPayload.toByteArray(Charsets.UTF_8))
                    }
                assertTrue(preparedGzip.isGzipped)

                // Same-origin 307 & 308 replay gzipped body, auth, and explicit Content-Type
                for (path in listOf("/same-307", "/same-308")) {
                    serverSeen.clear()
                    val outcome =
                        transport.executeStreamingJson(
                            request =
                                HttpRequest(
                                    method = "POST",
                                    url = "$EDGE_SERVER_URL$path",
                                    headers =
                                        mapOf(
                                            "Authorization" to "Bearer secret",
                                            "Content-Type" to "application/vnd.roche+json",
                                        ),
                                    compressBodyGzip = true,
                                ),
                            preparedBody = preparedGzip,
                            streamUncompressedBody = { out ->
                                out.write(rawPayload.toByteArray(Charsets.UTF_8))
                            },
                            decodeStream = ::parsePeerSyncResponseStream,
                            decodeString = ::parsePeerSyncResponseJson,
                        )
                    assertEquals("srv-redir", outcome.parsedBody?.serverPeerId)
                    assertEquals(2, serverSeen.size)
                    val hop2 = serverSeen[1]
                    assertEquals("POST", hop2.method)
                    assertEquals("Bearer secret", hop2.authorization)
                    assertEquals("gzip", hop2.contentEncoding)
                    assertEquals("application/vnd.roche+json", hop2.bodyContentType)
                    assertEquals(rawPayload, gunzipBytes(hop2.bodyBytes).toString(Charsets.UTF_8))
                }

                // Cross-origin 307 & 308 strip Authorization, drop gzip, replay uncompressed body
                // via publicClient
                for (path in listOf("/cross-307", "/cross-308")) {
                    serverSeen.clear()
                    publicSeen.clear()
                    val outcome =
                        transport.executeStreamingJson(
                            request =
                                HttpRequest(
                                    method = "POST",
                                    url = "$EDGE_SERVER_URL$path",
                                    headers = mapOf("Authorization" to "Bearer secret"),
                                    compressBodyGzip = true,
                                ),
                            preparedBody = preparedGzip,
                            streamUncompressedBody = { out ->
                                out.write(rawPayload.toByteArray(Charsets.UTF_8))
                            },
                            decodeStream = ::parsePeerSyncResponseStream,
                            decodeString = ::parsePeerSyncResponseJson,
                        )
                    assertEquals("srv-redir", outcome.parsedBody?.serverPeerId)
                    assertEquals(1, publicSeen.size)
                    val pub = publicSeen.single()
                    assertEquals("POST", pub.method)
                    assertNull(pub.authorization)
                    assertNull(pub.contentEncoding)
                    assertEquals(rawPayload, pub.bodyBytes.toString(Charsets.UTF_8))
                }

                // 301, 302, 303 rewrite POST -> GET with no body and no Content-Encoding
                for (path in listOf("/to-get-301", "/to-get-302", "/to-get-303")) {
                    serverSeen.clear()
                    val outcome =
                        transport.executeStreamingJson(
                            request =
                                HttpRequest(
                                    method = "POST",
                                    url = "$EDGE_SERVER_URL$path",
                                    headers = mapOf("Authorization" to "Bearer secret"),
                                    compressBodyGzip = true,
                                ),
                            preparedBody = preparedGzip,
                            streamUncompressedBody = { out ->
                                out.write(rawPayload.toByteArray(Charsets.UTF_8))
                            },
                            decodeStream = ::parsePeerSyncResponseStream,
                            decodeString = ::parsePeerSyncResponseJson,
                        )
                    assertEquals("srv-redir", outcome.parsedBody?.serverPeerId)
                    val hop2 = serverSeen[1]
                    assertEquals("GET", hop2.method)
                    assertNull(hop2.contentEncoding)
                    assertEquals(0, hop2.bodyBytes.size)
                }
            } finally {
                transport.close()
                shutdownOkHttpClient(mockServer)
                shutdownOkHttpClient(mockPublic)
            }
        }

    @Test
    fun `discoverServer Happy-Eyeballs stagger preserves candidate 0 priority and syncPeer fails fast on VPN-off`() =
        runTest {
            val probedUrls = CopyOnWriteArrayList<String>()
            val api =
                RocheServerApi(
                    vpnCheck = VpnTransportCheck { true },
                    optimisticGzip = false,
                    gzipCapabilityStore = null,
                    discoveryStaggerMs = DEFAULT_DISCOVERY_STAGGER_MS,
                ) { request ->
                    probedUrls.add(request.url)
                    when (request.url) {
                        "https://roche.tail9876.ts.net/health" -> {
                            delay(20L)
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    """{"status":"ok","service":"roche","canonical_url":"https://roche.tail9876.ts.net"}""",
                            )
                        }
                        "https://roche.tail9876.ts.net:8443/health" -> {
                            delay(5L)
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    """{"status":"ok","service":"roche","canonical_url":"https://roche.tail9876.ts.net:8443"}""",
                            )
                        }
                        else -> {
                            HttpResponse(statusCode = 404, body = "{}")
                        }
                    }
                }

            val discovered =
                api.discoverServer(
                    extraCandidates =
                        listOf(
                            "https://roche.tail9876.ts.net",
                            "https://roche.tail9876.ts.net:8443",
                        )
                )
            // Even though :8443 would respond in 5ms vs 20ms, Happy-Eyeballs 150ms stagger lets
            // priority candidate 0 win cleanly before candidate 1 even starts!
            assertEquals("https://roche.tail9876.ts.net", discovered?.preferredUrl)
            assertEquals(listOf("https://roche.tail9876.ts.net/health"), probedUrls.toList())

            // VPN-off fails fast before sending/encoding, and VPN-on validates only once per sync!
            val vpnOn = AtomicBoolean(false)
            val vpnCheckCount = AtomicInteger(0)
            val sharedVpn = VpnTransportCheck {
                vpnCheckCount.incrementAndGet()
                vpnOn.get()
            }
            val mockClient =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        buildZeroAvailResponse(
                            chain.request(),
                            """{"server_peer_id":"srv-vpn","sync_seq":1}""".toByteArray(),
                        )
                    }
                    .build()
            val transport = ServerOkHttpTransport(vpnCheck = sharedVpn, serverClient = mockClient)
            try {
                val syncApi = RocheServerApi(vpnCheck = sharedVpn, transport = transport)
                val vpnOffErr = runCatching {
                    syncApi.syncPeer(
                        serverUrl = "https://roche.tail9876.ts.net",
                        token = "tok",
                        request = PeerSyncRequestDto(peerId = "p1"),
                    )
                }
                    .exceptionOrNull()
                assertTrue(vpnOffErr is IOException)
                assertEquals(1, vpnCheckCount.get())

                vpnOn.set(true)
                vpnCheckCount.set(0)
                val synced =
                    syncApi.syncPeer(
                        serverUrl = "https://roche.tail9876.ts.net",
                        token = "tok",
                        request = PeerSyncRequestDto(peerId = "p1"),
                    )
                assertNotNull(synced)
                assertEquals(1, vpnCheckCount.get())
            } finally {
                transport.close()
                shutdownOkHttpClient(mockClient)
            }
        }
}

private class CapturedStreamingReq(
    val method: String,
    val authorization: String?,
    val contentEncoding: String?,
    val bodyContentType: String?,
    val bodyBytes: ByteArray,
)

private fun captureReq(req: Request): CapturedStreamingReq {
    val buf = Buffer()
    req.body?.writeTo(buf)
    return CapturedStreamingReq(
        method = req.method,
        authorization = req.header("Authorization"),
        contentEncoding = req.header("Content-Encoding"),
        bodyContentType = req.body?.contentType()?.toString(),
        bodyBytes = buf.readByteArray(),
    )
}

private fun redirectReply(req: Request, code: Int, location: String): Response =
    Response.Builder()
        .request(req)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("Redirect")
        .header("Location", location)
        .body(ByteArray(0).toResponseBody())
        .build()

private fun buildZeroAvailResponse(
    req: Request,
    bodyBytes: ByteArray,
    code: Int = 200,
    headers: List<Pair<String, String>> = emptyList(),
    contentType: String = "application/json",
): Response =
    buildStreamingResponse(
        req = req,
        inputStream = ZeroAvailableChunkedInputStream(bodyBytes, chunkSize = 11),
        code = code,
        headers = headers,
        contentType = contentType,
    )

private fun buildChunkedZeroAvailResponse(
    req: Request,
    chunks: List<ByteArray>,
    headers: List<Pair<String, String>> = emptyList(),
): Response =
    buildStreamingResponse(
        req = req,
        inputStream = ExplicitChunksZeroAvailInputStream(chunks),
        code = 200,
        headers = headers,
        contentType = "application/json",
    )

private fun buildStreamingResponse(
    req: Request,
    inputStream: InputStream,
    code: Int,
    headers: List<Pair<String, String>>,
    contentType: String,
): Response {
    val body =
        object : ResponseBody() {
            override fun contentType(): MediaType? = null

            override fun contentLength(): Long = -1L

            override fun source(): BufferedSource = inputStream.source().buffer()
        }
    val builder =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
            .header("Content-Type", contentType)
            .body(body)
    headers.forEach { (k, v) -> builder.addHeader(k, v) }
    return builder.build()
}

private class ExplicitChunksZeroAvailInputStream(private val chunks: List<ByteArray>) :
    InputStream() {
    private var chunkIndex = 0
    private var chunkOffset = 0

    override fun available(): Int = 0

    override fun read(): Int {
        val buf = ByteArray(1)
        val count = read(buf, 0, 1)
        return if (count == -1) -1 else buf[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        while (chunkIndex < chunks.size && chunkOffset >= chunks[chunkIndex].size) {
            chunkIndex++
            chunkOffset = 0
        }
        if (chunkIndex >= chunks.size) return -1
        val current = chunks[chunkIndex]
        val count = minOf(len, current.size - chunkOffset)
        System.arraycopy(current, chunkOffset, b, off, count)
        chunkOffset += count
        return count
    }
}

private class ZeroAvailableChunkedInputStream(
    private val data: ByteArray,
    private val chunkSize: Int,
) : InputStream() {
    private var offset = 0

    override fun available(): Int = 0

    override fun read(): Int = if (offset >= data.size) -1 else data[offset++].toInt() and 0xFF

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (offset >= data.size) return -1
        val count = minOf(len, chunkSize, data.size - offset)
        System.arraycopy(data, offset, b, off, count)
        offset += count
        return count
    }
}

private fun buildFullOptionalHeaderGzip(plain: ByteArray): ByteArray {
    val headerOut = ByteArrayOutputStream()
    // 10-byte base header with FHCRC (0x02) | FEXTRA (0x04) | FNAME (0x08) | FCOMMENT (0x10)
    headerOut.write(byteArrayOf(0x1F, 0x8B.toByte(), 0x08, 0x1E, 0, 0, 0, 0, 0, 0xFF.toByte()))
    // FEXTRA: XLEN=3 + 3 bytes
    headerOut.write(
        byteArrayOf(0x03, 0x00, 'R'.code.toByte(), 'C'.code.toByte(), 'H'.code.toByte())
    )
    // FNAME: "sync.json\0"
    headerOut.write("sync.json".toByteArray(Charsets.US_ASCII))
    headerOut.write(0)
    // FCOMMENT: "comment\0"
    headerOut.write("comment".toByteArray(Charsets.US_ASCII))
    headerOut.write(0)
    val headerCrc = CRC32().apply { update(headerOut.toByteArray()) }.value.toInt() and 0xFFFF
    headerOut.write(headerCrc and 0xFF)
    headerOut.write(headerCrc ushr 8 and 0xFF)

    // Raw DEFLATE payload
    val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
    val deflated = ByteArrayOutputStream()
    try {
        deflater.setInput(plain)
        deflater.finish()
        val buf = ByteArray(1_024)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            if (n > 0) deflated.write(buf, 0, n)
        }
    } finally {
        deflater.end()
    }

    // 8-byte little-endian trailer (CRC32 + ISIZE)
    val payloadCrc = CRC32().apply { update(plain) }.value
    val trailer = ByteArrayOutputStream()
    for (shift in listOf(0, 8, 16, 24)) {
        trailer.write((payloadCrc ushr shift and 0xFF).toInt())
    }
    val isize = plain.size.toLong() and 0xFFFF_FFFFL
    for (shift in listOf(0, 8, 16, 24)) {
        trailer.write((isize ushr shift and 0xFF).toInt())
    }
    return headerOut.toByteArray() + deflated.toByteArray() + trailer.toByteArray()
}

private fun gzipBytes(raw: ByteArray): ByteArray =
    ByteArrayOutputStream().use { bos ->
        GZIPOutputStream(bos).use { it.write(raw) }
        bos.toByteArray()
    }

private fun gunzipBytes(compressed: ByteArray): ByteArray =
    GZIPInputStream(ByteArrayInputStream(compressed)).use { it.readBytes() }

private const val EDGE_SERVER_URL = "http://127.0.0.1:8080"
