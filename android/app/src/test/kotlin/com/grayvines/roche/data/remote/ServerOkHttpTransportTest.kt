package com.grayvines.roche.data.remote

import com.grayvines.roche.core.runCatchingIgnoring
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ServerOkHttpTransportTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `ServerOkHttpTransport execute fails closed on VPN and blocks release cleartext loopback`() =
        runTest {
            val failClosed = ServerOkHttpTransport()
            try {
                listOf(
                        "https://roche/health",
                        "https://mac-mini.tail9876.ts.net/health",
                        "https://100.64.0.9/health",
                    )
                    .forEach { tailnetUrl ->
                        val err = runCatching {
                            failClosed.execute(HttpRequest("GET", tailnetUrl))
                        }
                            .exceptionOrNull()
                        assertTrue(err is IOException, "Expected VPN failure for $tailnetUrl")
                    }
            } finally {
                failClosed.close()
            }

            val releaseTransport =
                ServerOkHttpTransport(
                    vpnCheck = VpnTransportCheck { true },
                    allowCleartextLoopback = false,
                )
            try {
                listOf("http://127.0.0.1:8080/health", "http://10.0.2.2:8080/health").forEach { url
                    ->
                    val cleartextErr = runCatching {
                        releaseTransport.execute(HttpRequest("GET", url))
                    }
                        .exceptionOrNull()
                    assertTrue(cleartextErr is IOException, "Expected cleartext block for $url")
                }
            } finally {
                releaseTransport.close()
            }

            assertEquals(
                MAX_RESPONSE_CHARS,
                resolveResponseByteBudget(
                    HttpRequest("GET", "http://127.0.0.1:8080/sync"),
                    statusCode = 200,
                    defaultTextMaxBytes = MAX_RESPONSE_CHARS,
                ),
            )
            assertEquals(
                MAX_MEDIA_BYTES,
                resolveResponseByteBudget(
                    HttpRequest("GET", "http://127.0.0.1:8080/media/1", expectBinary = true),
                    statusCode = 200,
                    defaultTextMaxBytes = MAX_RESPONSE_CHARS,
                ),
            )
        }

    @Test
    fun `ServerOkHttpTransport execute serves JSON gzip binary and enforces byte budgets over loopback`() =
        runTest {
            val jsonBody = """{"status":"ok","service":"roche"}"""
            val gzipBody = gzipBytes(jsonBody.toByteArray())
            val bombGzip = gzipBytes(ByteArray(4_096) { 'B'.code.toByte() })
            val binaryBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x01, 0x02)
            val errJson = """{"title":"Not Found","status":404}"""
            val exact16 = "0123456789abcdef"
            val capturedRequests = CopyOnWriteArrayList<String>()

            val routes =
                mapOf(
                    "/json" to
                        LoopbackReply(
                            200,
                            jsonBody.toByteArray(),
                            mapOf("Content-Type" to "application/json"),
                        ),
                    "/gzip" to LoopbackReply(200, gzipBody, mapOf("Content-Encoding" to "gzip")),
                    "/binary" to
                        LoopbackReply(200, binaryBytes, mapOf("Content-Type" to "image/png")),
                    "/binary404" to
                        LoopbackReply(
                            404,
                            errJson.toByteArray(),
                            mapOf("Content-Type" to "application/problem+json"),
                        ),
                    "/exact" to LoopbackReply(200, exact16.toByteArray()),
                    "/overflow" to LoopbackReply(200, (exact16 + "!").toByteArray()),
                    "/bomb" to LoopbackReply(200, bombGzip, mapOf("Content-Encoding" to "gzip")),
                    "/enrich" to LoopbackReply(200, """{"enriched":true}""".toByteArray()),
                )

            val server = ServerSocket(0, 0, InetAddress.getLoopbackAddress())
            val serverThread =
                startLoopbackRouteServer(
                    server = server,
                    routes = routes,
                    expectedRequests = 8,
                    capturedRequestLines = capturedRequests,
                )
            val base = "http://127.0.0.1:${server.localPort}"
            val transport = ServerOkHttpTransport(vpnCheck = VpnTransportCheck { true })
            try {
                val jsonResp = transport.execute(HttpRequest("GET", "$base/json"))
                assertEquals(200, jsonResp.statusCode)
                assertEquals(jsonBody, jsonResp.body)
                assertNull(jsonResp.bodyBytes)

                val gzipResp = transport.execute(HttpRequest("GET", "$base/gzip"))
                assertEquals(200, gzipResp.statusCode)
                assertEquals(jsonBody, gzipResp.body)
                assertNull(gzipResp.bodyBytes)

                val binResp =
                    transport.execute(HttpRequest("GET", "$base/binary", expectBinary = true))
                assertEquals(200, binResp.statusCode)
                assertEquals("", binResp.body)
                assertArrayEquals(binaryBytes, binResp.bodyBytes)

                val bin404 =
                    transport.execute(HttpRequest("GET", "$base/binary404", expectBinary = true))
                assertEquals(404, bin404.statusCode)
                assertEquals(errJson, bin404.body)
                assertArrayEquals(errJson.toByteArray(), bin404.bodyBytes)

                val exactResp =
                    transport.execute(
                        HttpRequest("GET", "$base/exact", maxResponseBytes = exact16.length)
                    )
                assertEquals(exact16, exactResp.body)

                val overflowErr = runCatching {
                    transport.execute(
                        HttpRequest("GET", "$base/overflow", maxResponseBytes = exact16.length)
                    )
                }
                    .exceptionOrNull()
                assertTrue(overflowErr is ResponseTooLargeException)
                assertEquals(
                    exact16.length.toLong(),
                    (overflowErr as ResponseTooLargeException).maxBytes,
                )

                val bombErr = runCatching {
                    transport.execute(HttpRequest("GET", "$base/bomb", maxResponseBytes = 256))
                }
                    .exceptionOrNull()
                assertTrue(bombErr is ResponseTooLargeException)
                assertEquals(256L, (bombErr as ResponseTooLargeException).maxBytes)

                val postEmptyResp = transport.execute(HttpRequest("POST", "$base/enrich"))
                assertEquals(200, postEmptyResp.statusCode)
                assertEquals("""{"enriched":true}""", postEmptyResp.body)
            } finally {
                transport.close()
                runCatchingIgnoring { server.close() }
                serverThread.join(2_000L)
            }
            assertEquals(8, capturedRequests.size)
        }

    @Test
    fun `ServerOkHttpTransport same-origin redirects preserve auth rewrite POST 302 reject blank Location and cap redirects`() =
        runTest {
            val seen = CopyOnWriteArrayList<RecordedServerRequest>()
            val mockServerClient = buildSameOriginRedirectClient(seen)
            try {
                val transport =
                    ServerOkHttpTransport(
                        vpnCheck = VpnTransportCheck { true },
                        serverClient = mockServerClient,
                    )

                // Same-origin POST 302 -> GET, drops body/payload headers, retains auth, strips
                // Host
                val res302 =
                    transport.execute(
                        HttpRequest(
                            method = "POST",
                            url = "http://127.0.0.1:8080/post302",
                            headers =
                                mapOf(
                                    "Authorization" to "Bearer secret-tok",
                                    "Host" to "evil.spoof.test",
                                    "Content-Type" to "application/json",
                                    "Content-Length" to "11",
                                    "Transfer-Encoding" to "chunked",
                                    "Content-Encoding" to "gzip",
                                ),
                            body = """{"a":"bc"}""",
                        )
                    )
                assertEquals(200, res302.statusCode)
                assertEquals(2, seen.size)
                assertHeaderAbsent(seen[0].headers, "Host")
                assertEquals("GET", seen[1].method)
                assertNull(seen[1].body)
                assertEquals("Bearer secret-tok", seen[1].headers["Authorization"])
                assertHeaderAbsent(seen[1].headers, "Content-Type")
                assertHeaderAbsent(seen[1].headers, "Content-Length")
                assertHeaderAbsent(seen[1].headers, "Transfer-Encoding")
                assertHeaderAbsent(seen[1].headers, "Content-Encoding")

                // Same-origin POST 307 preserves method, body, default Content-Type, and auth
                seen.clear()
                val res307 =
                    transport.execute(
                        HttpRequest(
                            method = "POST",
                            url = "http://127.0.0.1:8080/post307",
                            headers = mapOf("Authorization" to "Bearer secret-tok"),
                            body = """{"keep":1}""",
                        )
                    )
                assertEquals(200, res307.statusCode)
                assertEquals("application/json", seen[0].headers["Content-Type"])
                assertEquals("POST", seen[1].method)
                assertEquals("""{"keep":1}""", seen[1].body)
                assertEquals("Bearer secret-tok", seen[1].headers["Authorization"])
                assertEquals("application/json", seen[1].headers["Content-Type"])

                listOf("/blank-loc", "/missing-loc").forEach { path ->
                    val err = runCatching {
                        transport.execute(HttpRequest("GET", "http://127.0.0.1:8080$path"))
                    }
                        .exceptionOrNull()
                    assertTrue(err is IOException)
                    assertEquals(REDIRECT_MISSING_LOCATION_MESSAGE, err?.message)
                }

                val schemeErr = runCatching {
                    transport.execute(HttpRequest("GET", "http://127.0.0.1:8080/bad-scheme"))
                }
                    .exceptionOrNull()
                assertTrue(schemeErr is IOException)
                assertEquals(INVALID_REDIRECT_TARGET_MESSAGE, schemeErr?.message)

                seen.clear()
                val loopErr = runCatching {
                    transport.execute(HttpRequest("GET", "http://127.0.0.1:8080/loop"))
                }
                    .exceptionOrNull()
                assertTrue(loopErr is IOException)
                assertEquals(TOO_MANY_REDIRECTS_MESSAGE, loopErr?.message)
                assertEquals(MAX_REDIRECTS + 1, seen.size)
            } finally {
                shutdownOkHttpClient(mockServerClient)
            }
        }

    @Test
    fun `ServerOkHttpTransport cross-origin redirects strip credentials tighten text budget and enforce unified hop cap`() =
        runTest {
            val serverSeen = CopyOnWriteArrayList<RecordedServerRequest>()
            val publicSeen = CopyOnWriteArrayList<RecordedServerRequest>()
            val mockServer = buildCrossOriginServerClient(serverSeen)
            val mockPublic = buildCrossOriginPublicClient(publicSeen)
            try {
                val transport =
                    ServerOkHttpTransport(
                        vpnCheck = VpnTransportCheck { true },
                        serverClient = mockServer,
                        publicClient = mockPublic,
                        isCleartextPermitted = { false },
                    )

                val publicResp =
                    transport.execute(
                        HttpRequest(
                            method = "GET",
                            url = "http://127.0.0.1:8080/to-public",
                            headers =
                                mapOf(
                                    "Authorization" to "Bearer server-secret",
                                    "Cookie" to "sid=abc",
                                    "Proxy-Authorization" to "Basic xyz",
                                    "X-YouTube-LoungeId-Token" to "lounge-secret",
                                    "Host" to "evil.test",
                                    "Accept" to "application/json",
                                ),
                        )
                    )
                assertEquals(200, publicResp.statusCode)
                assertEquals("public-ok", publicResp.body)
                assertEquals(1, serverSeen.size)
                assertEquals(1, publicSeen.size)
                val publicHeaders = publicSeen.single().headers
                assertHeaderAbsent(publicHeaders, "Authorization")
                assertHeaderAbsent(publicHeaders, "Cookie")
                assertHeaderAbsent(publicHeaders, "Proxy-Authorization")
                assertHeaderAbsent(publicHeaders, "X-YouTube-LoungeId-Token")
                assertHeaderAbsent(publicHeaders, "Host")
                assertEquals("application/json", publicHeaders["Accept"])

                // Cross-origin redirect tightens text budget from MAX_RESPONSE_CHARS (64 MB) to
                // DEFAULT_PUBLIC_TEXT_MAX_BYTES (10 MB)
                val serverCapErr = runCatching {
                    transport.execute(HttpRequest("GET", "http://127.0.0.1:8080/oversized-server"))
                }
                    .exceptionOrNull()
                assertTrue(serverCapErr is ResponseTooLargeException)
                assertEquals(
                    MAX_RESPONSE_CHARS.toLong(),
                    (serverCapErr as ResponseTooLargeException).maxBytes,
                )

                val publicCapErr = runCatching {
                    transport.execute(
                        HttpRequest("GET", "http://127.0.0.1:8080/to-public-oversized")
                    )
                }
                    .exceptionOrNull()
                assertTrue(publicCapErr is ResponseTooLargeException)
                assertEquals(
                    DEFAULT_PUBLIC_TEXT_MAX_BYTES.toLong(),
                    (publicCapErr as ResponseTooLargeException).maxBytes,
                )

                // Unified MAX_REDIRECTS cap across server + public hops (1 server + 5 public = 6)
                serverSeen.clear()
                publicSeen.clear()
                val unifiedOverflow = runCatching {
                    transport.execute(HttpRequest("GET", "http://127.0.0.1:8080/to-public-loop"))
                }
                    .exceptionOrNull()
                assertTrue(unifiedOverflow is IOException)
                assertEquals(TOO_MANY_REDIRECTS_MESSAGE, unifiedOverflow?.message)
                assertEquals(1, serverSeen.size)
                assertEquals(MAX_REDIRECTS, publicSeen.size)
            } finally {
                shutdownOkHttpClient(mockServer)
                shutdownOkHttpClient(mockPublic)
            }
        }

    @Test
    fun `ServerOkHttpTransport cross-origin redirects block private metadata tailnet bounce and DNS rebinding`() =
        runTest {
            val serverSeen = CopyOnWriteArrayList<RecordedServerRequest>()
            val publicSeen = CopyOnWriteArrayList<RecordedServerRequest>()
            val mockServer = buildCrossOriginServerClient(serverSeen)
            val mockPublic = buildCrossOriginPublicClient(publicSeen)
            val rebindPublicClient =
                OkHttpClient.Builder()
                    .dns(
                        PublicPinnedDns(
                            resolveAddresses = { arrayOf(InetAddress.getByName("169.254.169.254")) }
                        )
                    )
                    .build()
            try {
                val transport =
                    ServerOkHttpTransport(
                        vpnCheck = VpnTransportCheck { true },
                        serverClient = mockServer,
                        publicClient = mockPublic,
                        isCleartextPermitted = { false },
                    )

                val bounceErr = runCatching {
                    transport.execute(HttpRequest("GET", "http://127.0.0.1:8080/to-bounce-back"))
                }
                    .exceptionOrNull()
                assertTrue(bounceErr is IOException)
                assertEquals(1, serverSeen.size)
                assertEquals(1, publicSeen.size)

                listOf("/to-metadata", "/to-lan", "/to-other-port", "/to-tailnet").forEach { path ->
                    publicSeen.clear()
                    val err = runCatching {
                        transport.execute(HttpRequest("GET", "http://127.0.0.1:8080$path"))
                    }
                        .exceptionOrNull()
                    assertTrue(err is IOException, "Expected SSRF block for $path")
                    assertTrue(publicSeen.isEmpty(), "Public client must never run for $path")
                }

                val rebindTransport =
                    ServerOkHttpTransport(
                        vpnCheck = VpnTransportCheck { true },
                        serverClient = mockServer,
                        publicClient = rebindPublicClient,
                    )
                val rebindErr = runCatching {
                    rebindTransport.execute(HttpRequest("GET", "http://127.0.0.1:8080/to-rebind"))
                }
                    .exceptionOrNull()
                assertTrue(rebindErr is UnknownHostException)
            } finally {
                shutdownOkHttpClient(mockServer)
                shutdownOkHttpClient(mockPublic)
                shutdownOkHttpClient(rebindPublicClient)
            }
        }

    @Test
    fun `ServerOkHttpTransport streamToFile streams atomically enforces limits and handles cross-origin redirects safely`() =
        runTest {
            val payload = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            val target = File(tempDir, "media.png")
            target.writeBytes("keep-existing".toByteArray())

            val routes =
                mapOf(
                    "/ok.png" to LoopbackReply(200, payload, mapOf("Content-Type" to "image/png")),
                    "/unbounded-overflow" to
                        LoopbackReply(
                            statusCode = 200,
                            bodyBytes = ByteArray(32) { 0x42 },
                            headers = mapOf("Content-Type" to "image/png"),
                            includeContentLength = false,
                        ),
                    "/html" to
                        LoopbackReply(
                            200,
                            "<html>nope</html>".toByteArray(),
                            mapOf("Content-Type" to "text/html"),
                        ),
                    "/notfound" to LoopbackReply(404, "missing".toByteArray()),
                    "/redirect-ok" to
                        LoopbackReply(302, ByteArray(0), mapOf("Location" to "/ok.png")),
                    "/redirect-ssrf" to
                        LoopbackReply(
                            302,
                            ByteArray(0),
                            mapOf("Location" to "http://169.254.169.254/latest"),
                        ),
                )

            val server = ServerSocket(0, 0, InetAddress.getLoopbackAddress())
            val serverThread =
                startLoopbackRouteServer(
                    server = server,
                    routes = routes,
                    expectedRequests = 7,
                    capturedRequestLines = CopyOnWriteArrayList(),
                )
            val base = "http://127.0.0.1:${server.localPort}"
            val transport = ServerOkHttpTransport(vpnCheck = VpnTransportCheck { true })
            try {
                assertFalse(transport.streamToFile(HttpRequest("GET", "$base/ok.png"), target, 0L))
                assertFalse(transport.streamToFile(HttpRequest("GET", "$base/ok.png"), target, 4L))
                assertFalse(
                    transport.streamToFile(
                        HttpRequest("GET", "$base/unbounded-overflow"),
                        target,
                        8L,
                    )
                )
                assertFalse(
                    transport.streamToFile(
                        HttpRequest("GET", "$base/html", requireImageContentType = true),
                        target,
                        1_024L,
                    )
                )
                assertFalse(
                    transport.streamToFile(HttpRequest("GET", "$base/notfound"), target, 1_024L)
                )
                assertFalse(
                    transport.streamToFile(
                        HttpRequest("GET", "$base/redirect-ssrf"),
                        target,
                        1_024L,
                    )
                )
                assertEquals("keep-existing", target.readText())
                assertTrue(tempDir.listFiles().orEmpty().none { it.name.endsWith(".part") })

                assertTrue(
                    transport.streamToFile(
                        HttpRequest(
                            method = "GET",
                            url = "$base/redirect-ok",
                            headers = mapOf("Authorization" to "Bearer tok"),
                            requireImageContentType = true,
                        ),
                        target,
                        1_024L,
                    )
                )
                assertArrayEquals(payload, target.readBytes())
                assertTrue(tempDir.listFiles().orEmpty().none { it.name.endsWith(".part") })
            } finally {
                transport.close()
                runCatchingIgnoring { server.close() }
                serverThread.join(2_000L)
            }

            // Cross-origin streamToFile redirect strips credentials, switches to publicClient, and
            // blocks public -> Tailnet bounce
            verifyCrossOriginStreamRedirects(tempDir)
        }

    @Test
    fun `ServerOkHttpTransport streamToFile propagates CancellationException and preserves targetFile`() =
        runTest {
            val target = File(tempDir, "cancel-target.bin")
            target.writeText("do-not-overwrite")
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val callWasCanceled = AtomicBoolean(false)
            val blockingServer =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        entered.countDown()
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (!chain.call().isCanceled() && System.nanoTime() < deadline) {
                            release.await(10, TimeUnit.MILLISECONDS)
                        }
                        callWasCanceled.set(chain.call().isCanceled())
                        throw IOException("canceled")
                    }
                    .build()
            val transport =
                ServerOkHttpTransport(
                    vpnCheck = VpnTransportCheck { true },
                    serverClient = blockingServer,
                )
            try {
                val job =
                    async(Dispatchers.IO) {
                        transport.streamToFile(
                            request = HttpRequest("GET", "http://127.0.0.1:8080/slow.bin"),
                            targetFile = target,
                            maxBytes = 1_024L,
                        )
                    }
                assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
                job.cancel(CancellationException("user cancelled"))
                release.countDown()
                val err = runCatching { job.await() }.exceptionOrNull()
                assertTrue(err is CancellationException)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (!callWasCanceled.get() && System.nanoTime() < deadline) {
                    Thread.yield()
                }
                assertTrue(callWasCanceled.get())
                assertEquals("do-not-overwrite", target.readText())
                assertTrue(tempDir.listFiles().orEmpty().none { it.name.endsWith(".part") })
            } finally {
                shutdownOkHttpClient(blockingServer)
            }
        }

    @Test
    fun `ServerOkHttpTransport close shuts down owned clients rejects post-close calls and preserves injected clients`() =
        runTest {
            val publicCalls = AtomicInteger(0)
            val externalPublicClient =
                createPublicOkHttpClient(
                    baseClient =
                        OkHttpClient.Builder()
                            .addInterceptor { chain ->
                                publicCalls.incrementAndGet()
                                testResponse(
                                    chain.request(),
                                    200,
                                    bodyBytes = "alive".toByteArray(),
                                )
                            }
                            .build()
                )
            val externalServerClient = createServerOkHttpClient()
            val mockServer = buildCrossOriginServerClient(CopyOnWriteArrayList())
            try {
                // Owned serverClient shut down without breaking external publicClient
                val ownedTransport =
                    ServerOkHttpTransport(
                        vpnCheck = VpnTransportCheck { true },
                        publicClient = externalPublicClient,
                    )
                assertNotSame(
                    ownedTransport.executeServerClient.dispatcher,
                    externalPublicClient.dispatcher,
                )
                ownedTransport.close()
                assertTrue(ownedTransport.executeServerClient.dispatcher.executorService.isShutdown)
                assertFalse(externalPublicClient.dispatcher.executorService.isShutdown)

                val publicTransport = PinnedPublicHttpTransport(client = externalPublicClient)
                val afterClose =
                    publicTransport.execute(HttpRequest("GET", "https://example.com/health"))
                assertEquals(200, afterClose.statusCode)
                assertEquals("alive", afterClose.body)
                assertEquals(1, publicCalls.get())

                // Owned publicHopClient (publicClient == null) initialized by cross-origin redirect
                // IS shut down by close()
                val ownedPublicTransport =
                    ServerOkHttpTransport(
                        vpnCheck = VpnTransportCheck { true },
                        serverClient = mockServer,
                        publicClient = null,
                        publicHopClientBuilder = { base ->
                            createPublicHopOkHttpClient(baseClient = base)
                                .newBuilder()
                                .addInterceptor { chain ->
                                    testResponse(
                                        chain.request(),
                                        200,
                                        bodyBytes = "owned-public".toByteArray(),
                                    )
                                }
                                .build()
                        },
                    )
                assertNull(ownedPublicTransport.initializedPublicHopClient)
                val crossResp =
                    ownedPublicTransport.execute(
                        HttpRequest("GET", "http://127.0.0.1:8080/to-public")
                    )
                assertEquals("owned-public", crossResp.body)
                val ownedPublicClient =
                    checkNotNull(ownedPublicTransport.initializedPublicHopClient)
                assertNotSame(
                    ownedPublicTransport.executeServerClient.dispatcher,
                    ownedPublicClient.dispatcher,
                )
                assertFalse(ownedPublicClient.dispatcher.executorService.isShutdown)

                ownedPublicTransport.close()
                assertTrue(ownedPublicClient.dispatcher.executorService.isShutdown)
                assertNull(ownedPublicTransport.initializedPublicHopClient)

                // Post-close calls fail fast without lazily creating a leaked public hop client
                val closedServerErr = runCatching {
                    ownedPublicTransport.execute(HttpRequest("GET", "http://127.0.0.1:8080/x"))
                }
                    .exceptionOrNull()
                assertTrue(closedServerErr is IOException)
                assertEquals(TRANSPORT_CLOSED_MESSAGE, closedServerErr?.message)

                val closedPublicErr = runCatching {
                    ownedPublicTransport.execute(
                        HttpRequest("GET", "https://cdn.example.com/final", requirePublicIp = true)
                    )
                }
                    .exceptionOrNull()
                assertTrue(closedPublicErr is IOException)
                assertEquals(TRANSPORT_CLOSED_MESSAGE, closedPublicErr?.message)
                assertNull(ownedPublicTransport.initializedPublicHopClient)
                assertFalse(
                    ownedPublicTransport.streamToFile(
                        HttpRequest("GET", "http://127.0.0.1:8080/x"),
                        File(tempDir, "post-close.bin"),
                        1_024L,
                    )
                )

                // Externally injected serverClient is NOT shut down by close()
                val borrowedTransport =
                    ServerOkHttpTransport(
                        vpnCheck = VpnTransportCheck { true },
                        serverClient = externalServerClient,
                        publicClient = externalPublicClient,
                    )
                borrowedTransport.close()
                assertFalse(externalServerClient.dispatcher.executorService.isShutdown)
                assertFalse(externalPublicClient.dispatcher.executorService.isShutdown)
            } finally {
                shutdownOkHttpClient(mockServer)
                shutdownOkHttpClient(externalServerClient)
                shutdownOkHttpClient(externalPublicClient)
            }
        }
}

private suspend fun verifyCrossOriginStreamRedirects(tempDir: File) {
    val serverSeen = CopyOnWriteArrayList<RecordedServerRequest>()
    val publicSeen = CopyOnWriteArrayList<RecordedServerRequest>()
    val mockServer = buildCrossOriginServerClient(serverSeen)
    val mockPublic = buildCrossOriginPublicClient(publicSeen)
    val target = File(tempDir, "cross-origin-stream.bin")
    target.writeText("keep-before-cross-origin")
    try {
        val transport =
            ServerOkHttpTransport(
                vpnCheck = VpnTransportCheck { true },
                serverClient = mockServer,
                publicClient = mockPublic,
                isCleartextPermitted = { false },
            )
        // Bounce from public back to Tailnet returns false without overwriting targetFile
        assertFalse(
            transport.streamToFile(
                request = HttpRequest("GET", "http://127.0.0.1:8080/to-bounce-back"),
                targetFile = target,
                maxBytes = 1_024L,
            )
        )
        assertEquals("keep-before-cross-origin", target.readText())

        // Valid cross-origin redirect strips sensitive headers and streams via publicClient
        publicSeen.clear()
        assertTrue(
            transport.streamToFile(
                request =
                    HttpRequest(
                        method = "GET",
                        url = "http://127.0.0.1:8080/to-public",
                        headers =
                            mapOf(
                                "Authorization" to "Bearer server-secret",
                                "Cookie" to "sid=abc",
                                "Proxy-Authorization" to "Basic xyz",
                                "X-YouTube-LoungeId-Token" to "lounge-secret",
                                "Host" to "evil.test",
                                "Accept" to "application/octet-stream",
                            ),
                    ),
                targetFile = target,
                maxBytes = 1_024L,
            )
        )
        assertEquals("public-ok", target.readText())
        val headers = publicSeen.single().headers
        assertHeaderAbsent(headers, "Authorization")
        assertHeaderAbsent(headers, "Cookie")
        assertHeaderAbsent(headers, "Proxy-Authorization")
        assertHeaderAbsent(headers, "X-YouTube-LoungeId-Token")
        assertHeaderAbsent(headers, "Host")
        assertEquals("application/octet-stream", headers["Accept"])
    } finally {
        shutdownOkHttpClient(mockServer)
        shutdownOkHttpClient(mockPublic)
    }
}

private fun assertHeaderAbsent(headers: Map<String, String>, name: String) {
    assertFalse(
        headers.keys.any { it.equals(name, ignoreCase = true) },
        "Expected header $name to be absent",
    )
}

private fun buildSameOriginRedirectClient(
    seen: CopyOnWriteArrayList<RecordedServerRequest>
): OkHttpClient {
    val redirects =
        mapOf(
            "/post302" to (302 to "/done"),
            "/post307" to (307 to "/done307"),
            "/blank-loc" to (302 to "   "),
            "/missing-loc" to (302 to null),
            "/bad-scheme" to (302 to "file:///etc/passwd"),
            "/loop" to (302 to "/loop"),
        )
    return OkHttpClient.Builder()
        .addInterceptor { chain ->
            val req = chain.request()
            seen.add(recordRequest(req))
            val redirect = redirects[req.url.encodedPath]
            if (redirect != null) {
                val headers = redirect.second?.let { mapOf("Location" to it) }.orEmpty()
                testResponse(req, redirect.first, headers = headers)
            } else {
                testResponse(req, 200, bodyBytes = "ok".toByteArray())
            }
        }
        .build()
}

private fun buildCrossOriginServerClient(
    serverSeen: CopyOnWriteArrayList<RecordedServerRequest>
): OkHttpClient {
    val locations =
        mapOf(
            "/to-public" to "https://cdn.example.com/final",
            "/to-public-oversized" to "https://cdn.example.com/oversized",
            "/to-public-loop" to "https://cdn.example.com/loop",
            "/to-bounce-back" to "https://cdn.example.com/bounce-tailnet",
            "/to-metadata" to "http://169.254.169.254/latest/meta-data",
            "/to-lan" to "http://10.0.0.5/admin",
            "/to-other-port" to "http://127.0.0.1:9090/secret",
            "/to-tailnet" to "https://roche.tail9876.ts.net/api",
            "/to-rebind" to "https://rebind.example.com/secret",
        )
    return OkHttpClient.Builder()
        .addInterceptor { chain ->
            val req = chain.request()
            serverSeen.add(recordRequest(req))
            if (req.url.encodedPath == "/oversized-server") {
                declaredLengthResponse(req, MAX_RESPONSE_CHARS.toLong() + 1L)
            } else {
                val location =
                    locations[req.url.encodedPath]
                        ?: error("Unexpected server path: ${req.url.encodedPath}")
                testResponse(req, 302, headers = mapOf("Location" to location))
            }
        }
        .build()
}

private fun buildCrossOriginPublicClient(
    publicSeen: CopyOnWriteArrayList<RecordedServerRequest>
): OkHttpClient =
    createPublicOkHttpClient(
        baseClient =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    publicSeen.add(recordRequest(req))
                    when (req.url.encodedPath) {
                        "/final" -> testResponse(req, 200, bodyBytes = "public-ok".toByteArray())
                        "/oversized" ->
                            declaredLengthResponse(req, DEFAULT_PUBLIC_TEXT_MAX_BYTES.toLong() + 1L)
                        "/loop" ->
                            testResponse(
                                req,
                                302,
                                headers = mapOf("Location" to "https://cdn.example.com/loop"),
                            )
                        "/bounce-tailnet" ->
                            testResponse(
                                req,
                                302,
                                headers = mapOf("Location" to "https://roche.tail9876.ts.net/api"),
                            )
                        else -> error("Unexpected public path: ${req.url.encodedPath}")
                    }
                }
                .build()
    )

private data class RecordedServerRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val body: String?,
)

private fun recordRequest(request: Request): RecordedServerRequest =
    RecordedServerRequest(
        method = request.method,
        url = request.url.toString(),
        headers = flattenOkHttpHeaders(request.headers),
        body = request.body?.let { body -> Buffer().apply { body.writeTo(this) }.readUtf8() },
    )

private fun testResponse(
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
            .message("OK")
            .body(bodyBytes.toResponseBody())
    headers.forEach { (k, v) -> builder.header(k, v) }
    return builder.build()
}

private fun declaredLengthResponse(request: Request, declaredLength: Long): Response =
    Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(
            object : ResponseBody() {
                override fun contentType(): MediaType? = null

                override fun contentLength(): Long = declaredLength

                override fun source(): BufferedSource = Buffer()
            }
        )
        .build()

private class LoopbackReply(
    val statusCode: Int,
    val bodyBytes: ByteArray,
    val headers: Map<String, String> = emptyMap(),
    val includeContentLength: Boolean = true,
)

private fun startLoopbackRouteServer(
    server: ServerSocket,
    routes: Map<String, LoopbackReply>,
    expectedRequests: Int,
    capturedRequestLines: CopyOnWriteArrayList<String>,
): Thread = Thread {
    repeat(expectedRequests) {
        runCatchingIgnoring {
            server.accept().use { socket ->
                handleLoopbackConnection(socket, routes, capturedRequestLines)
            }
        }
    }
}
    .apply {
        isDaemon = true
        start()
    }

private fun handleLoopbackConnection(
    socket: Socket,
    routes: Map<String, LoopbackReply>,
    capturedRequestLines: CopyOnWriteArrayList<String>,
) {
    val crlf = "\r\n"
    val reader = socket.getInputStream().bufferedReader()
    val requestLine = reader.readLine().orEmpty()
    capturedRequestLines.add(requestLine)
    reader.lineSequence().takeWhile { it.isNotEmpty() }.forEach {}
    val path = requestLine.split(" ").getOrNull(1).orEmpty()
    val reply = routes[path] ?: LoopbackReply(404, ByteArray(0))
    val headerLines = buildList {
        add("HTTP/1.1 ${reply.statusCode} OK")
        reply.headers.forEach { (k, v) -> add("$k: $v") }
        if (reply.includeContentLength) {
            add("Content-Length: ${reply.bodyBytes.size}")
        }
        add("Connection: close")
        add("")
        add("")
    }
    socket.getOutputStream().apply {
        write(headerLines.joinToString(crlf).toByteArray())
        if (reply.bodyBytes.isNotEmpty()) {
            write(reply.bodyBytes)
        }
        flush()
    }
}

private fun gzipBytes(raw: ByteArray): ByteArray {
    val bos = ByteArrayOutputStream()
    GZIPOutputStream(bos).use { it.write(raw) }
    return bos.toByteArray()
}
