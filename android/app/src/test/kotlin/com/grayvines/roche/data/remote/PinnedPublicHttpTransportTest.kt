@file:Suppress("TooManyFunctions", "LongMethod", "MagicNumber")

package com.grayvines.roche.data.remote

import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.data.sync.NetworkTierProvider
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPOutputStream
import javax.net.SocketFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PinnedPublicHttpTransportTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `PublicPinnedDns blocks private mixed empty or non-public hosts and createPublicOkHttpClient hardens defaults`() {
        val pub1 = InetAddress.getByName("93.184.216.34")
        val pub2 = InetAddress.getByName("93.184.216.35")
        val pub3 = InetAddress.getByName("93.184.216.36")
        val pub4 = InetAddress.getByName("93.184.216.37")
        val pub5 = InetAddress.getByName("93.184.216.38")
        val privateIp = InetAddress.getByName("10.0.0.5")
        val loopbackIp = InetAddress.getByName("127.0.0.1")
        val tailnetIp = InetAddress.getByName("100.64.0.9")

        var resolverCalled = false
        val guardedDns =
            PublicPinnedDns(
                resolveAddresses = {
                    resolverCalled = true
                    arrayOf(pub1)
                }
            )
        listOf(
                "localhost",
                "internal.local",
                "roche.tail9876.ts.net",
                "127.0.0.1",
                "::1",
                "10.0.0.5",
                "",
            )
            .forEach { badHost ->
                assertThrows(UnknownHostException::class.java) { guardedDns.lookup(badHost) }
            }
        assertFalse(resolverCalled)

        // Mixed public + private DNS response (even past the 4-IP cap) must be rejected completely
        val mixedDns =
            PublicPinnedDns(
                resolveAddresses = {
                    arrayOf(pub1, pub2, pub3, pub4, privateIp)
                }
            )
        assertThrows(UnknownHostException::class.java) { mixedDns.lookup("rebind.example.com") }

        val loopbackDns = PublicPinnedDns(resolveAddresses = { arrayOf(loopbackIp) })
        assertThrows(UnknownHostException::class.java) { loopbackDns.lookup("loop.example.com") }

        val tailnetDns = PublicPinnedDns(resolveAddresses = { arrayOf(tailnetIp) })
        assertThrows(UnknownHostException::class.java) { tailnetDns.lookup("ts.example.com") }

        val emptyDns = PublicPinnedDns(resolveAddresses = { emptyArray() })
        assertThrows(UnknownHostException::class.java) { emptyDns.lookup("empty.example.com") }

        // Caps validated public IPs to MAX_PINNED_ADDRESS_ATTEMPTS while preserving order
        val multiDns = PublicPinnedDns(resolveAddresses = { arrayOf(pub1, pub2, pub3, pub4, pub5) })
        assertEquals(listOf(pub1, pub2, pub3, pub4), multiDns.lookup("cdn.example.com"))

        // Hardening overrides an unhardened OkHttpClient's proxy, redirects, and DNS
        val unsafeClient =
            OkHttpClient.Builder().followRedirects(true).followSslRedirects(true).build()
        val hardened = createPublicOkHttpClient(baseClient = unsafeClient)
        assertEquals(Proxy.NO_PROXY, hardened.proxy)
        assertFalse(hardened.followRedirects)
        assertFalse(hardened.followSslRedirects)
        assertTrue(hardened.dns is PublicPinnedDns)
        assertTrue(hardened.interceptors.firstOrNull() is PublicUrlRedirectInterceptor)
    }

    @Test
    fun `OkHttp real connect fails over validated public IPs and blocks DNS rebinding pre-socket`() =
        runTest {
            val badIp = InetAddress.getByName("93.184.216.34")
            val goodIp = InetAddress.getByName("93.184.216.35")
            val loopbackIp = InetAddress.getByName("127.0.0.1")
            val receivedHostHeader = CopyOnWriteArrayList<String>()

            ServerSocket(0, 0, InetAddress.getLoopbackAddress()).use { server ->
                val serverThread =
                    startSingleResponseHttpServer(server, "<rss/>", receivedHostHeader)
                val attemptedIps = CopyOnWriteArrayList<String>()
                val failoverBase =
                    OkHttpClient.Builder()
                        .dns(PublicPinnedDns(resolveAddresses = { arrayOf(badIp, goodIp) }))
                        .socketFactory(
                            RecordingRedirectSocketFactory(
                                failIp = badIp,
                                redirectIp = goodIp,
                                targetPort = server.localPort,
                                attemptedIps = attemptedIps,
                            )
                        )
                        .build()
                val transport =
                    PinnedPublicHttpTransport(
                        client = failoverBase,
                        isCleartextPermitted = { true },
                    )
                val response =
                    transport.execute(HttpRequest("GET", "http://origin.example.com/feed.xml"))
                assertEquals(200, response.statusCode)
                assertEquals("<rss/>", response.body)
                assertEquals(listOf("93.184.216.34", "93.184.216.35"), attemptedIps.toList())
                assertEquals(listOf("origin.example.com"), receivedHostHeader.toList())
                serverThread.join(2_000L)

                // Rebound DNS to loopback must fail BEFORE creating or connecting any socket
                val rebindAttempts = CopyOnWriteArrayList<String>()
                val rebindBase =
                    OkHttpClient.Builder()
                        .dns(PublicPinnedDns(resolveAddresses = { arrayOf(loopbackIp) }))
                        .socketFactory(
                            RecordingRedirectSocketFactory(
                                failIp = badIp,
                                redirectIp = goodIp,
                                targetPort = server.localPort,
                                attemptedIps = rebindAttempts,
                            )
                        )
                        .build()
                val rebindTransport =
                    PinnedPublicHttpTransport(
                        client = rebindBase,
                        isCleartextPermitted = { true },
                    )
                val err = runCatching {
                    rebindTransport.execute(HttpRequest("GET", "http://rebind.example.com/feed"))
                }
                    .exceptionOrNull()
                assertTrue(err is UnknownHostException)
                assertTrue(rebindAttempts.isEmpty())
            }
        }

    @Test
    fun `PinnedPublicHttpTransport follows redirects strips cross-origin auth supports POST and enforces maxRedirects`() =
        runTest {
            val seenRequests = CopyOnWriteArrayList<CapturedOkHttpRequest>()
            val mockBase =
                OkHttpClient.Builder()
                    .addInterceptor(
                        Interceptor { chain ->
                            val req = chain.request()
                            val urlStr = req.url.toString()
                            val bodyStr =
                                req.body?.let { body ->
                                    Buffer().apply { body.writeTo(this) }.readUtf8()
                                }
                            seenRequests.add(
                                CapturedOkHttpRequest(
                                    method = req.method,
                                    url = urlStr,
                                    headers = flattenOkHttpHeaders(req.headers),
                                    body = bodyStr,
                                )
                            )
                            when (urlStr) {
                                "https://origin.example.com/old.xml" ->
                                    fakeOkHttpResponse(
                                        request = req,
                                        code = 302,
                                        headers = mapOf("Location" to "/step2.xml"),
                                    )
                                "https://origin.example.com/step2.xml" ->
                                    fakeOkHttpResponse(
                                        request = req,
                                        code = 302,
                                        headers =
                                            mapOf(
                                                "Location" to "https://cdn.other.example/final.xml"
                                            ),
                                    )
                                "https://cdn.other.example/final.xml" ->
                                    fakeOkHttpResponse(
                                        request = req,
                                        code = 200,
                                        bodyBytes = "<rss/>".toByteArray(),
                                    )
                                "https://www.youtube.com/api/lounge/bc/bind" ->
                                    fakeOkHttpResponse(
                                        request = req,
                                        code = 200,
                                        bodyBytes = "ok".toByteArray(),
                                    )
                                "https://loop.example.com/start",
                                "https://loop.example.com/next" ->
                                    fakeOkHttpResponse(
                                        request = req,
                                        code = 302,
                                        headers = mapOf("Location" to "/next"),
                                    )
                                "https://missing.example.com/start" ->
                                    fakeOkHttpResponse(request = req, code = 302)
                                else -> error("Unexpected URL: $urlStr")
                            }
                        }
                    )
                    .build()

            val transport =
                PinnedPublicHttpTransport(
                    client = mockBase,
                    isCleartextPermitted = { false },
                )
            val response =
                transport.execute(
                    HttpRequest(
                        method = "GET",
                        url = "http://origin.example.com/old.xml",
                        headers =
                            mapOf(
                                "Host" to "evil.spoofed.example",
                                "Authorization" to "Bearer top-secret",
                                "Cookie" to "session=abc",
                                "X-YouTube-LoungeId-Token" to "lounge-secret",
                                "Accept" to "application/rss+xml",
                            ),
                    )
                )
            assertEquals(200, response.statusCode)
            assertEquals("<rss/>", response.body)
            assertEquals(
                listOf(
                    "https://origin.example.com/old.xml",
                    "https://origin.example.com/step2.xml",
                    "https://cdn.other.example/final.xml",
                ),
                seenRequests.map { it.url },
            )
            // Spoofed Host header is stripped on every hop
            assertFalse(
                seenRequests.any { req -> req.headers.keys.any { it.equals("Host", true) } }
            )
            // Same-origin relative redirect retains auth; cross-origin strips auth/cookie/lounge
            assertEquals("Bearer top-secret", seenRequests[1].headers["Authorization"])
            assertEquals("lounge-secret", seenRequests[1].headers["X-YouTube-LoungeId-Token"])
            val finalHeaders = seenRequests[2].headers
            assertFalse(finalHeaders.keys.any { it.equals("Authorization", ignoreCase = true) })
            assertFalse(finalHeaders.keys.any { it.equals("Cookie", ignoreCase = true) })
            assertFalse(
                finalHeaders.keys.any { it.equals("X-YouTube-LoungeId-Token", ignoreCase = true) }
            )
            assertEquals("application/rss+xml", finalHeaders["Accept"])

            // POST preserves explicit form Content-Type and body verbatim (SmartTube)
            seenRequests.clear()
            val noRedirectTransport =
                PinnedPublicHttpTransport(
                    client = mockBase,
                    maxRedirects = 0,
                    isCleartextPermitted = { false },
                )
            val postResp =
                noRedirectTransport.execute(
                    HttpRequest(
                        method = "POST",
                        url = "https://www.youtube.com/api/lounge/bc/bind",
                        headers =
                            mapOf(
                                "Content-Type" to
                                    "application/x-www-form-urlencoded; charset=UTF-8",
                                "X-YouTube-LoungeId-Token" to "tok-1",
                            ),
                        body = "count=0",
                    )
                )
            assertEquals(200, postResp.statusCode)
            assertEquals("count=0", seenRequests.single().body)
            assertEquals(
                "application/x-www-form-urlencoded; charset=UTF-8",
                seenRequests.single().headers["Content-Type"],
            )

            // maxRedirects = 0 blocks any redirect without following
            seenRequests.clear()
            val zeroRedirectErr = runCatching {
                noRedirectTransport.execute(HttpRequest("GET", "https://loop.example.com/start"))
            }
                .exceptionOrNull()
            assertTrue(zeroRedirectErr is IOException)
            assertEquals("Too many redirects", zeroRedirectErr?.message)
            assertEquals(1, seenRequests.size)

            // Redirect overflow throws IOException("Too many redirects")
            val loopTransport =
                PinnedPublicHttpTransport(
                    client = mockBase,
                    maxRedirects = 2,
                    isCleartextPermitted = { false },
                )
            val overflowErr = runCatching {
                loopTransport.execute(HttpRequest("GET", "https://loop.example.com/start"))
            }
                .exceptionOrNull()
            assertTrue(overflowErr is IOException)
            assertEquals("Too many redirects", overflowErr?.message)

            // Redirect missing Location throws IOException("Redirect missing Location header")
            val missingLocErr = runCatching {
                loopTransport.execute(HttpRequest("GET", "https://missing.example.com/start"))
            }
                .exceptionOrNull()
            assertTrue(missingLocErr is IOException)
            assertEquals(REDIRECT_MISSING_LOCATION_MESSAGE, missingLocErr?.message)
        }

    @Test
    fun `PinnedPublicHttpTransport enforces decompressed gzip byte budgets handles 204 and streams atomically`() =
        runTest {
            val smallPlain = "hello gzip world"
            val smallGzipped = gzipCompress(smallPlain.toByteArray())
            val bombGzipped = gzipCompress(ByteArray(4_096) { 'A'.code.toByte() })
            val binaryPayload = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)

            val mockBase =
                OkHttpClient.Builder()
                    .addInterceptor(
                        Interceptor { chain ->
                            val req = chain.request()
                            when (req.url.toString()) {
                                "https://cdn.example.com/ok.gz" ->
                                    fakeOkHttpResponse(
                                        request = req,
                                        code = 200,
                                        bodyBytes = smallGzipped,
                                        headers = mapOf("Content-Encoding" to "gzip"),
                                    )
                                "https://cdn.example.com/ok.xgz" ->
                                    fakeOkHttpResponse(
                                        request = req,
                                        code = 200,
                                        bodyBytes = smallGzipped,
                                        headers = mapOf("Content-Encoding" to "x-gzip"),
                                    )
                                "https://cdn.example.com/bomb.gz" ->
                                    fakeOkHttpResponse(
                                        request = req,
                                        code = 200,
                                        bodyBytes = bombGzipped,
                                        headers = mapOf("Content-Encoding" to "gzip"),
                                    )
                                "https://cdn.example.com/empty204" ->
                                    fakeOkHttpResponse(
                                        request = req,
                                        code = 204,
                                        headers = mapOf("Content-Encoding" to "gzip"),
                                    )
                                "https://cdn.example.com/not-image" ->
                                    fakeOkHttpResponse(
                                        request = req,
                                        code = 200,
                                        bodyBytes = "<html>nope</html>".toByteArray(),
                                        headers = mapOf("Content-Type" to "text/html"),
                                    )
                                else ->
                                    fakeOkHttpResponse(
                                        request = req,
                                        code = 200,
                                        bodyBytes = binaryPayload,
                                        headers = mapOf("Content-Type" to "image/png"),
                                    )
                            }
                        }
                    )
                    .build()

            val transport =
                PinnedPublicHttpTransport(
                    client = mockBase,
                    isCleartextPermitted = { false },
                )

            val gzipOk =
                transport.execute(
                    HttpRequest(
                        method = "GET",
                        url = "https://cdn.example.com/ok.gz",
                        maxResponseBytes = 1_024,
                    )
                )
            assertEquals(smallPlain, gzipOk.body)

            val xGzipOk =
                transport.execute(
                    HttpRequest(
                        method = "GET",
                        url = "https://cdn.example.com/ok.xgz",
                        maxResponseBytes = 1_024,
                    )
                )
            assertEquals(smallPlain, xGzipOk.body)
            assertTrue(isGzipContentEncoding(mapOf("Content-Encoding" to "x-gzip")))

            // Compressed payload is tiny (~40 bytes) but inflates to 4096 bytes > 256 byte cap!
            val bombErr = runCatching {
                transport.execute(
                    HttpRequest(
                        method = "GET",
                        url = "https://cdn.example.com/bomb.gz",
                        maxResponseBytes = 256,
                    )
                )
            }
                .exceptionOrNull()
            assertTrue(bombErr is ResponseTooLargeException)
            assertEquals(256L, (bombErr as ResponseTooLargeException).maxBytes)

            // BoundedInputStream rejects oversized gzip wire headers (e.g. huge FNAME field)
            val oversizedHeaderStream = ByteArrayInputStream(ByteArray(512) { 0x1f.toByte() })
            val bounded = BoundedInputStream(oversizedHeaderStream, maxBytes = 64L)
            assertThrows(ResponseTooLargeException::class.java) { bounded.readBytes().let {} }

            val empty204 = transport.execute(HttpRequest("GET", "https://cdn.example.com/empty204"))
            assertEquals(204, empty204.statusCode)
            assertEquals("", empty204.body)

            val targetFile = File(tempDir, "streamed.bin")
            assertTrue(
                transport.streamToFile(
                    request = HttpRequest("GET", "https://cdn.example.com/audio.mp3"),
                    targetFile = targetFile,
                    maxBytes = 16L,
                )
            )
            assertArrayEquals(binaryPayload, targetFile.readBytes())

            // Image content-type gate rejects HTML responses
            assertFalse(
                transport.streamToFile(
                    request =
                        HttpRequest(
                            method = "GET",
                            url = "https://cdn.example.com/not-image",
                            requireImageContentType = true,
                        ),
                    targetFile = File(tempDir, "rejected.png"),
                    maxBytes = 1_024L,
                )
            )

            // Overflow leaves existing file intact and deletes temporary .part files
            assertFalse(
                transport.streamToFile(
                    request = HttpRequest("GET", "https://cdn.example.com/audio.mp3"),
                    targetFile = targetFile,
                    maxBytes = 4L,
                )
            )
            assertArrayEquals(binaryPayload, targetFile.readBytes())
            assertTrue(tempDir.listFiles().orEmpty().none { it.name.endsWith(".part") })
        }

    @Test
    fun `PublicUrlValidator resolvePublicTarget upgrades cleartext rejects mixed DNS and defaults fail closed`() {
        val publicIp = InetAddress.getByName("93.184.216.34")
        val privateIp = InetAddress.getByName("10.0.0.5")

        val upgraded =
            PublicUrlValidator.resolvePublicTarget(
                rawUrl = "http://feeds.example.com/rss.xml",
                resolveAddresses = { arrayOf(publicIp) },
                upgradeCleartext = true,
            )
        assertEquals("https://feeds.example.com/rss.xml", upgraded.canonicalUrl)
        assertEquals("https", upgraded.scheme)
        assertEquals(443, upgraded.port)
        assertEquals(listOf(publicIp), upgraded.addresses)

        // Mixed public + private DNS response must be rejected completely
        assertThrows(IOException::class.java) {
            PublicUrlValidator.resolvePublicTarget(
                rawUrl = "https://rebind.example.com/rss.xml",
                resolveAddresses = { arrayOf(publicIp, privateIp) },
            )
        }

        // Default NetworkTierProvider fails closed on VPN status
        val defaultTierProvider = NetworkTierProvider { NetworkTier.WIFI }
        assertFalse(defaultTierProvider.isVpnTransportActive())
    }

    @Test
    fun `PinnedPublicHttpTransport streamToFile propagates CancellationException and cancels OkHttp call`() =
        runTest {
            val enteredInterceptor = CountDownLatch(1)
            val releaseInterceptor = CountDownLatch(1)
            val callWasCanceled = AtomicBoolean(false)
            val blockingBase =
                OkHttpClient.Builder()
                    .addInterceptor(
                        Interceptor { chain ->
                            enteredInterceptor.countDown()
                            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                            while (!chain.call().isCanceled() && System.nanoTime() < deadline) {
                                releaseInterceptor.await(10, TimeUnit.MILLISECONDS)
                            }
                            callWasCanceled.set(chain.call().isCanceled())
                            throw IOException("canceled")
                        }
                    )
                    .build()
            val transport =
                PinnedPublicHttpTransport(
                    client = blockingBase,
                    isCleartextPermitted = { false },
                )
            val streamJob =
                async(Dispatchers.IO) {
                    transport.streamToFile(
                        request = HttpRequest("GET", "https://cdn.example.com/thumb.png"),
                        targetFile = File(tempDir, "cancelled.png"),
                        maxBytes = 1024L,
                    )
                }
            assertTrue(
                withContext(Dispatchers.IO) { enteredInterceptor.await(5, TimeUnit.SECONDS) }
            )
            streamJob.cancel(CancellationException("scroll cancelled"))
            releaseInterceptor.countDown()
            val err = runCatching { streamJob.await() }.exceptionOrNull()
            assertTrue(err is CancellationException)
            val waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (!callWasCanceled.get() && System.nanoTime() < waitDeadline) {
                Thread.yield()
            }
            assertTrue(callWasCanceled.get())
            assertTrue(tempDir.listFiles().orEmpty().none { it.name.endsWith(".part") })
        }
}

private fun startSingleResponseHttpServer(
    server: ServerSocket,
    body: String,
    receivedHostHeader: CopyOnWriteArrayList<String>,
): Thread = Thread {
    runCatchingIgnoring {
        server.accept().use { clientSocket ->
            val reader = clientSocket.getInputStream().bufferedReader()
            reader
                .lineSequence()
                .takeWhile { it.isNotEmpty() }
                .filter { it.startsWith("Host:", ignoreCase = true) }
                .forEach { receivedHostHeader.add(it.substringAfter(':').trim()) }
            val crlf = "\r\n"
            val response =
                listOf(
                        "HTTP/1.1 200 OK",
                        "Content-Length: ${body.length}",
                        "Connection: close",
                        "",
                        body,
                    )
                    .joinToString(crlf)
            clientSocket.getOutputStream().write(response.toByteArray())
            clientSocket.getOutputStream().flush()
        }
    }
}
    .apply {
        isDaemon = true
        start()
    }

private data class CapturedOkHttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val body: String?,
)

private fun fakeOkHttpResponse(
    request: Request,
    code: Int,
    bodyBytes: ByteArray = ByteArray(0),
    headers: Map<String, String> = emptyMap(),
): Response {
    val builder =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 204) "No Content" else "OK")
    headers.forEach { (k, v) -> builder.header(k, v) }
    if (code != 204 && code != 304) {
        builder.body(bodyBytes.toResponseBody())
    }
    return builder.build()
}

private fun gzipCompress(raw: ByteArray): ByteArray {
    val bos = ByteArrayOutputStream()
    GZIPOutputStream(bos).use { it.write(raw) }
    return bos.toByteArray()
}

private class RecordingRedirectSocketFactory(
    private val failIp: InetAddress,
    private val redirectIp: InetAddress,
    private val targetPort: Int,
    private val attemptedIps: CopyOnWriteArrayList<String>,
) : SocketFactory() {
    override fun createSocket(): Socket =
        object : Socket() {
            override fun connect(endpoint: SocketAddress, timeout: Int) {
                val inet = endpoint as InetSocketAddress
                attemptedIps.add(inet.address.hostAddress.orEmpty())
                when (inet.address) {
                    failIp -> throw ConnectException("Simulated connection refused")
                    redirectIp ->
                        super.connect(
                            InetSocketAddress(InetAddress.getLoopbackAddress(), targetPort),
                            timeout,
                        )
                    else -> throw ConnectException("Unexpected address: ${inet.address}")
                }
            }
        }

    override fun createSocket(host: String, port: Int): Socket = error("unused")

    override fun createSocket(
        host: String,
        port: Int,
        localHost: InetAddress,
        localPort: Int,
    ): Socket = error("unused")

    override fun createSocket(host: InetAddress, port: Int): Socket = error("unused")

    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress,
        localPort: Int,
    ): Socket = error("unused")
}
