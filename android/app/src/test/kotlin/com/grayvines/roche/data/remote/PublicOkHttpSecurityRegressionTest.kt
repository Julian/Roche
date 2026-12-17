package com.grayvines.roche.data.remote

import com.grayvines.roche.core.isPublicHost
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.playback.createAudioOkHttpClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import javax.net.SocketFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.Cache
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okio.BufferedSink
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PublicOkHttpSecurityRegressionTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `PublicUrlRedirectInterceptor blocks direct IP literals non-standard encodings zone IDs ports and credentials pre-connect`() {
        val proceedCalls = AtomicInteger(0)
        val countingBase =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    proceedCalls.incrementAndGet()
                    regressionOkResponse(chain.request(), 200)
                }
                .build()
        val client =
            createPublicOkHttpClient(
                baseClient = countingBase,
                config = PublicHttpClientConfig(isCleartextPermitted = { false }),
            )

        BLOCKED_INITIAL_TARGETS.forEach { badUrl ->
            val err = runCatching {
                client.newCall(Request.Builder().url(badUrl).build()).execute().close()
            }
                .exceptionOrNull()
            assertTrue(err is IOException, "Expected IOException for initial URL: $badUrl")
        }
        assertEquals(0, proceedCalls.get(), "chain.proceed must never run for blocked initial URLs")

        // IPv6 zone IDs are blocked in both UrlSecurity.isPublicHost and PublicPinnedDns
        assertFalse(isPublicHost("[2606:2800:220:1::1%eth0]"))
        assertFalse(isPublicHost("[fe80::1%eth0]"))
        var resolverInvoked = false
        val dns =
            PublicPinnedDns(
                resolveAddresses = {
                    resolverInvoked = true
                    arrayOf(InetAddress.getByName("93.184.216.34"))
                }
            )
        assertThrows(UnknownHostException::class.java) { dns.lookup("2606:2800:220:1::1%eth0") }
        assertThrows(UnknownHostException::class.java) { dns.lookup("[2606:2800:220:1::1%eth0]") }
        assertFalse(resolverInvoked)
    }

    @Test
    fun `PublicUrlRedirectInterceptor blocks unsafe redirect Locations including scheme-relative and alternate IP encodings`() {
        val blockedLocations = BLOCKED_INITIAL_TARGETS + "//127.0.0.1/x"
        blockedLocations.forEach { targetLocation ->
            val hopUrls = mutableListOf<String>()
            val base =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        hopUrls += req.url.toString()
                        regressionOkResponse(req, 302, mapOf("Location" to targetLocation))
                    }
                    .build()
            val client =
                createPublicOkHttpClient(
                    baseClient = base,
                    config = PublicHttpClientConfig(isCleartextPermitted = { false }),
                )
            val err = runCatching {
                client
                    .newCall(Request.Builder().url("https://pod.example.com/start").build())
                    .execute()
                    .close()
            }
                .exceptionOrNull()
            assertTrue(err is IOException, "Expected IOException for redirect to: $targetLocation")
            assertEquals(
                listOf("https://pod.example.com/start"),
                hopUrls,
                "Redirect target must be blocked pre-connect: $targetLocation",
            )
        }
    }

    @Test
    fun `derived SmartTube and Media3 clients deduplicate redirect interceptors enforce maxRedirects=0 and strip hostile base config`() =
        runTest {
            val hostileProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 8888))
            val hostileCookieJar =
                object : CookieJar {
                    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit

                    override fun loadForRequest(url: HttpUrl): List<Cookie> = emptyList()
                }
            val hostileAuth = Authenticator { _, _ -> null }
            val hostileDns = Dns { listOf(InetAddress.getByName("127.0.0.1")) }
            val hostileCache = Cache(File(tempDir, "hostile-cache"), 4_096L)
            val hostileClient =
                OkHttpClient.Builder()
                    .proxy(hostileProxy)
                    .cookieJar(hostileCookieJar)
                    .authenticator(hostileAuth)
                    .proxyAuthenticator(hostileAuth)
                    .cache(hostileCache)
                    .dns(hostileDns)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .addNetworkInterceptor { chain -> chain.proceed(chain.request()) }
                    .build()

            val baseHardened = createPublicOkHttpClient(baseClient = hostileClient)
            val smartTubeTransport =
                PinnedPublicHttpTransport(client = baseHardened, maxRedirects = 0)
            val audioClient = createAudioOkHttpClient(baseClient = baseHardened)

            listOf(baseHardened, smartTubeTransport.executeClient, audioClient).forEach { client ->
                assertHardenedClientInvariants(client)
            }

            // Deriving maxRedirects = 0 from an already-hardened client with maxRedirects = 5
            // enforces zero redirects rather than stacking interceptors.
            val redirectCalls = AtomicInteger(0)
            val mockBase =
                createPublicOkHttpClient(
                    baseClient =
                        OkHttpClient.Builder()
                            .addInterceptor { chain ->
                                redirectCalls.incrementAndGet()
                                regressionOkResponse(
                                    chain.request(),
                                    302,
                                    mapOf("Location" to "https://www.youtube.com/next"),
                                )
                            }
                            .build()
                )
            val derivedSmartTube = PinnedPublicHttpTransport(client = mockBase, maxRedirects = 0)
            assertHardenedClientInvariants(derivedSmartTube.executeClient)
            val err = runCatching {
                derivedSmartTube.execute(HttpRequest("GET", "https://www.youtube.com/start"))
            }
                .exceptionOrNull()
            assertTrue(err is IOException)
            assertEquals("Too many redirects", err?.message)
            assertEquals(1, redirectCalls.get())
            hostileCache.close()
        }

    @Test
    fun `real socket gzip bypasses OkHttp BridgeInterceptor auto-decompression and enforces decompressed and declared caps`() =
        runTest {
            val publicIp = InetAddress.getByName("93.184.216.35")
            val validPayload = "real socket gzip payload"
            val validGzip = gzipBytes(validPayload.toByteArray())
            val bombGzip = gzipBytes(ByteArray(4_096) { 'Z'.code.toByte() })
            val oversizedWire = gzipBytes(ByteArray(2_048) { idx -> (idx % 251).toByte() })
            val capturedAcceptEncoding = CopyOnWriteArrayList<String>()

            ServerSocket(0, 0, InetAddress.getLoopbackAddress()).use { server ->
                val responses =
                    listOf(
                        RawHttpSocketResponse(200, "gzip", validGzip),
                        RawHttpSocketResponse(200, "gzip", bombGzip),
                        RawHttpSocketResponse(200, "gzip", oversizedWire, declaredLength = 512L),
                    )
                val serverThread =
                    startMultiResponseGzipServer(server, responses, capturedAcceptEncoding)
                val base =
                    OkHttpClient.Builder()
                        .dns(PublicPinnedDns(resolveAddresses = { arrayOf(publicIp) }))
                        .socketFactory(LoopbackRedirectSocketFactory(publicIp, server.localPort))
                        .build()
                val transport =
                    PinnedPublicHttpTransport(client = base, isCleartextPermitted = { true })

                val ok =
                    transport.execute(
                        HttpRequest("GET", "http://gzip.example.com/ok.gz", maxResponseBytes = 512)
                    )
                assertEquals(validPayload, ok.body)
                assertEquals("gzip", ok.headerValue("Content-Encoding"))

                val bombErr = runCatching {
                    transport.execute(
                        HttpRequest(
                            "GET",
                            "http://gzip.example.com/bomb.gz",
                            maxResponseBytes = 256,
                        )
                    )
                }
                    .exceptionOrNull()
                assertTrue(bombErr is ResponseTooLargeException)
                assertEquals(256L, (bombErr as ResponseTooLargeException).maxBytes)

                val declaredErr = runCatching {
                    transport.execute(
                        HttpRequest(
                            "GET",
                            "http://gzip.example.com/oversized.gz",
                            maxResponseBytes = 128,
                        )
                    )
                }
                    .exceptionOrNull()
                assertTrue(declaredErr is ResponseTooLargeException)
                assertEquals(128L, (declaredErr as ResponseTooLargeException).maxBytes)

                serverThread.join(2_000L)
                assertEquals(
                    listOf("gzip, deflate, br", "gzip, deflate, br", "gzip, deflate, br"),
                    capturedAcceptEncoding.toList(),
                )
            }
        }

    @Test
    fun `redirects strip Transfer-Encoding and Content-Encoding and preserve query-only path`() {
        assertEquals(
            "https://pod.example.com/shows/ep1.mp3?token=abc",
            resolveRedirectUrl("https://pod.example.com/shows/ep1.mp3?old=1", "?token=abc"),
        )
        assertEquals(
            "https://pod.example.com/shows/ep1.mp3?token=abc",
            resolveRedirectUrl("https://pod.example.com/shows/ep1.mp3#frag", "?token=abc"),
        )

        val seenRequests = mutableListOf<Request>()
        val base =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    seenRequests += req
                    when (req.url.toString()) {
                        "https://pod.example.com/submit?old=1" ->
                            regressionOkResponse(req, 302, mapOf("Location" to "?token=abc"))
                        "https://pod.example.com/upload" ->
                            regressionOkResponse(req, 303, mapOf("Location" to "/done"))
                        else -> regressionOkResponse(req, 200)
                    }
                }
                .build()
        val client =
            createPublicOkHttpClient(
                baseClient = base,
                config = PublicHttpClientConfig(isCleartextPermitted = { false }),
            )

        val postReq =
            Request.Builder()
                .url("https://pod.example.com/submit?old=1")
                .post("data".toByteArray().toRequestBody(contentType = null))
                .header("Transfer-Encoding", "chunked")
                .header("Content-Encoding", "gzip")
                .header("Content-Type", "application/json")
                .header("Content-Length", "4")
                .build()
        client.newCall(postReq).execute().use { res ->
            assertEquals("https://pod.example.com/submit?token=abc", res.request.url.toString())
        }
        assertPayloadHeadersStripped(seenRequests.last())

        val putReq =
            Request.Builder()
                .url("https://pod.example.com/upload")
                .put("data".toByteArray().toRequestBody(contentType = null))
                .header("Transfer-Encoding", "chunked")
                .header("Content-Encoding", "br")
                .build()
        client.newCall(putReq).execute().close()
        assertPayloadHeadersStripped(seenRequests.last())
    }

    @Test
    fun `307 and 308 redirects fail fast when request body is one-shot`() {
        val base =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val code = if (req.url.encodedPath == "/r307") 307 else 308
                    regressionOkResponse(req, code, mapOf("Location" to "/retry"))
                }
                .build()
        val client =
            createPublicOkHttpClient(
                baseClient = base,
                config = PublicHttpClientConfig(isCleartextPermitted = { false }),
            )
        listOf("https://pod.example.com/r307", "https://pod.example.com/r308").forEach { url ->
            val oneShotBody =
                object : RequestBody() {
                    override fun contentType(): MediaType? = null

                    override fun isOneShot(): Boolean = true

                    override fun writeTo(sink: BufferedSink) = Unit
                }
            val err = runCatching {
                client
                    .newCall(Request.Builder().url(url).post(oneShotBody).build())
                    .execute()
                    .close()
            }
                .exceptionOrNull()
            assertTrue(err is IOException, "Expected IOException for one-shot redirect: $url")
        }
    }

    @Test
    fun `execute cancels OkHttp call immediately during stalled body read on coroutine cancellation`() =
        runTest {
            val publicIp = InetAddress.getByName("93.184.216.35")
            val headersSent = CountDownLatch(1)
            val releaseServer = CountDownLatch(1)
            val socketClosed = AtomicBoolean(false)

            ServerSocket(0, 0, InetAddress.getLoopbackAddress()).use { server ->
                val serverThread =
                    startStalledBodyServer(server, headersSent, releaseServer, socketClosed)
                val base =
                    OkHttpClient.Builder()
                        .dns(PublicPinnedDns(resolveAddresses = { arrayOf(publicIp) }))
                        .socketFactory(LoopbackRedirectSocketFactory(publicIp, server.localPort))
                        .build()
                val transport =
                    PinnedPublicHttpTransport(client = base, isCleartextPermitted = { true })

                val job =
                    async(Dispatchers.IO) {
                        transport.execute(HttpRequest("GET", "http://stall.example.com/slow"))
                    }
                assertTrue(withContext(Dispatchers.IO) { headersSent.await(5, TimeUnit.SECONDS) })
                job.cancel(CancellationException("cancel during stalled body read"))
                val err = runCatching { job.await() }.exceptionOrNull()
                releaseServer.countDown()
                serverThread.join(2_000L)
                assertTrue(err is CancellationException)
                assertTrue(socketClosed.get())
            }
        }
}

private val BLOCKED_INITIAL_TARGETS =
    listOf(
        "https://127.0.0.1/x",
        "https://10.0.0.1/x",
        "https://169.254.169.254/latest/meta-data",
        "https://100.64.0.1/x",
        "https://[::1]/x",
        "https://[fd7a:115c:a1e0::1]/x",
        "https://[::ffff:127.0.0.1]/x",
        "https://0x7f000001/x",
        "https://2130706433/x",
        "https://0177.0.0.1/x",
        "https://127.1/x",
        "https://localhost./x",
        "https://user:pass@example.com/x",
        "https://example.com:9090/x",
    )

private fun assertHardenedClientInvariants(client: OkHttpClient) {
    assertEquals(1, client.interceptors.count { it is PublicUrlRedirectInterceptor })
    assertTrue(client.interceptors.first() is PublicUrlRedirectInterceptor)
    assertTrue(client.networkInterceptors.isEmpty())
    assertEquals(Proxy.NO_PROXY, client.proxy)
    assertEquals(CookieJar.NO_COOKIES, client.cookieJar)
    assertEquals(Authenticator.NONE, client.authenticator)
    assertEquals(Authenticator.NONE, client.proxyAuthenticator)
    assertNull(client.cache)
    assertFalse(client.followRedirects)
    assertFalse(client.followSslRedirects)
    assertTrue(client.dns is PublicPinnedDns)
}

private fun regressionOkResponse(
    request: Request,
    code: Int,
    headers: Map<String, String> = emptyMap(),
): Response {
    val builder =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
            .body(ResponseBody.EMPTY)
    headers.forEach { (k, v) -> builder.header(k, v) }
    return builder.build()
}

private fun assertPayloadHeadersStripped(request: Request) {
    assertEquals("GET", request.method)
    assertNull(request.header("Transfer-Encoding"))
    assertNull(request.header("Content-Encoding"))
    assertNull(request.header("Content-Type"))
    assertNull(request.header("Content-Length"))
}

private class RawHttpSocketResponse(
    val code: Int,
    val contentEncoding: String,
    val wireBytes: ByteArray,
    val declaredLength: Long = wireBytes.size.toLong(),
)

private fun startMultiResponseGzipServer(
    server: ServerSocket,
    responses: List<RawHttpSocketResponse>,
    capturedAcceptEncoding: CopyOnWriteArrayList<String>,
): Thread = Thread {
    val crlf = "\r\n"
    responses.forEach { reply ->
        runCatchingIgnoring {
            server.accept().use { socket ->
                val reader = socket.getInputStream().bufferedReader()
                reader
                    .lineSequence()
                    .takeWhile { it.isNotEmpty() }
                    .filter { it.startsWith("Accept-Encoding:", ignoreCase = true) }
                    .forEach { capturedAcceptEncoding.add(it.substringAfter(':').trim()) }
                val headerBlock =
                    listOf(
                            "HTTP/1.1 ${reply.code} OK",
                            "Content-Encoding: ${reply.contentEncoding}",
                            "Content-Length: ${reply.declaredLength}",
                            "Connection: close",
                            "",
                            "",
                        )
                        .joinToString(crlf)
                socket.getOutputStream().apply {
                    write(headerBlock.toByteArray())
                    write(reply.wireBytes)
                    flush()
                }
            }
        }
    }
}
    .apply {
        isDaemon = true
        start()
    }

private fun startStalledBodyServer(
    server: ServerSocket,
    headersSent: CountDownLatch,
    releaseServer: CountDownLatch,
    socketClosed: AtomicBoolean,
): Thread = Thread {
    val crlf = "\r\n"
    runCatchingIgnoring {
        server.accept().use { socket ->
            socket.soTimeout = 3_000
            val reader = socket.getInputStream().bufferedReader()
            reader.lineSequence().takeWhile { it.isNotEmpty() }.forEach {}
            val headerBlock =
                listOf("HTTP/1.1 200 OK", "Content-Length: 1024", "Connection: close", "", "")
                    .joinToString(crlf)
            socket.getOutputStream().write(headerBlock.toByteArray())
            socket.getOutputStream().flush()
            headersSent.countDown()
            val eof = runCatching { socket.getInputStream().read() }.getOrDefault(-1)
            socketClosed.set(eof == -1)
            releaseServer.await(2, TimeUnit.SECONDS)
        }
    }
}
    .apply {
        isDaemon = true
        start()
    }

private fun gzipBytes(raw: ByteArray): ByteArray {
    val bos = ByteArrayOutputStream()
    GZIPOutputStream(bos).use { it.write(raw) }
    return bos.toByteArray()
}

private class LoopbackRedirectSocketFactory(
    private val expectedPublicIp: InetAddress,
    private val targetPort: Int,
) : SocketFactory() {
    override fun createSocket(): Socket =
        object : Socket() {
            override fun connect(endpoint: SocketAddress, timeout: Int) {
                val inet = endpoint as InetSocketAddress
                require(inet.address == expectedPublicIp) {
                    "Unexpected connect IP: ${inet.address}"
                }
                super.connect(
                    InetSocketAddress(InetAddress.getLoopbackAddress(), targetPort),
                    timeout,
                )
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
