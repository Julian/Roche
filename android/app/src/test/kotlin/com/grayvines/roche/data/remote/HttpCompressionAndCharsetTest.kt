package com.grayvines.roche.data.remote

import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.data.ManagedTestDatabase
import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.upsertFeed
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream
import javax.net.SocketFactory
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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import uniffi.roche_core_ffi.FfiFeedException

class HttpCompressionAndCharsetTest {
    @Test
    fun `real socket Brotli RSS feed with UTF-8 BOM decodes cleanly through PublicWebFetcher and LocalFeedPoller`() =
        runTest {
            val publicIp = InetAddress.getByName("93.184.216.36")
            val capturedAcceptEncoding = CopyOnWriteArrayList<String>()
            val brotliRssBytes = decodeHex(BROTLI_RSS_WITH_BOM_HEX)

            ServerSocket(0, 0, InetAddress.getLoopbackAddress()).use { server ->
                val serverThread =
                    startRawSocketServer(
                        server = server,
                        replies =
                            listOf(
                                SocketReply(
                                    headers =
                                        listOf(
                                            "Content-Encoding" to "br",
                                            "Content-Type" to "application/rss+xml; charset=utf-8",
                                        ),
                                    bodyBytes = brotliRssBytes,
                                )
                            ),
                        capturedAcceptEncoding = capturedAcceptEncoding,
                    )
                val base =
                    OkHttpClient.Builder()
                        .dns(PublicPinnedDns(resolveAddresses = { arrayOf(publicIp) }))
                        .socketFactory(PinnedLoopbackSocketFactory(publicIp, server.localPort))
                        .build()
                try {
                    val transport =
                        PinnedPublicHttpTransport(client = base, isCleartextPermitted = { true })
                    val fetcher = PublicWebFetcher(transport = transport)

                    val feedXml =
                        fetcher.fetchFeedXml("http://petzold.example.com/rss.xml").getOrThrow()
                    assertTrue(feedXml.startsWith("""<?xml version="1.0" encoding="utf-8"?>"""))

                    val parsed =
                        LocalFeedPoller.parseFeedXml(
                            xml = feedXml,
                            feedUrl = "http://petzold.example.com/rss.xml",
                            feedType = "rss",
                        )
                    assertEquals("Charles Petzold", parsed.title)
                    assertEquals("https://www.charlespetzold.com/", parsed.siteUrl)
                    assertEquals(1, parsed.items.size)
                    assertEquals("Café — Brotli Feed", parsed.items.single().title)
                    assertEquals(
                        "https://www.charlespetzold.com/blog/2026/01/brotli.html",
                        parsed.items.single().url,
                    )

                    serverThread.join(2_000L)
                    assertEquals(listOf("gzip, deflate, br"), capturedAcceptEncoding.toList())
                } finally {
                    shutdownOkHttpClient(base)
                }
            }
        }

    @Test
    fun `deflate zlib raw RFC 1951 multi-member gzip and stacked Content-Encoding headers decompress accurately`() =
        runTest {
            val rssPayload =
                """<?xml version="1.0"?><rss version="2.0"><channel><title>Codec Feed</title>""" +
                    """<item><title>Entry</title><link>https://codec.example.com/1</link></item>""" +
                    """</channel></rss>"""
            val rssBytes = rssPayload.toByteArray(Charsets.UTF_8)
            val zlibBytes = deflateBytes(rssBytes, nowrap = false)
            val rawDeflateBytes = deflateBytes(rssBytes, nowrap = true)
            val multiMemberGzip =
                gzipBytes(rssBytes.copyOfRange(0, 40)) +
                    gzipBytes(rssBytes.copyOfRange(40, rssBytes.size))
            val stackedGzipThenBrotli = decodeHex(BROTLI_OF_GZIP_RSS_HEX)

            val mockBase =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        when (req.url.encodedPath) {
                            "/zlib" ->
                                buildMockResponse(
                                    request = req,
                                    bodyBytes = zlibBytes,
                                    headers = listOf("Content-Encoding" to "deflate"),
                                )
                            "/raw-deflate" ->
                                buildMockResponse(
                                    request = req,
                                    bodyBytes = rawDeflateBytes,
                                    headers = listOf("Content-Encoding" to "DEFLATE"),
                                )
                            "/multi-gzip" ->
                                buildMockResponse(
                                    request = req,
                                    bodyBytes = multiMemberGzip,
                                    headers = listOf("Content-Encoding" to "gzip"),
                                )
                            "/stacked-single-header" ->
                                buildMockResponse(
                                    request = req,
                                    bodyBytes = stackedGzipThenBrotli,
                                    headers = listOf("Content-Encoding" to "gzip, br"),
                                )
                            "/stacked-multi-header" ->
                                buildMockResponse(
                                    request = req,
                                    bodyBytes = stackedGzipThenBrotli,
                                    headers =
                                        listOf(
                                            "Content-Encoding" to "gzip",
                                            "Content-Encoding" to "br",
                                        ),
                                )
                            else -> error("Unexpected path: ${req.url.encodedPath}")
                        }
                    }
                    .build()

            val transport =
                PinnedPublicHttpTransport(client = mockBase, isCleartextPermitted = { false })
            try {
                for (path in listOf("/zlib", "/raw-deflate", "/multi-gzip")) {
                    val res =
                        transport.execute(HttpRequest("GET", "https://codec.example.com$path"))
                    assertEquals(rssPayload, res.body, "Mismatch for $path")
                }

                for (path in listOf("/stacked-single-header", "/stacked-multi-header")) {
                    val res =
                        transport.execute(HttpRequest("GET", "https://codec.example.com$path"))
                    val batch =
                        LocalFeedPoller.parseFeedXml(res.body, "https://codec.example.com$path")
                    assertEquals("Stacked", batch.title, "Failed stacked decode for $path")
                    assertEquals("Two Layers", batch.items.single().title)
                }
            } finally {
                shutdownOkHttpClient(mockBase)
            }
        }

    @Test
    fun `Brotli bomb throws ResponseTooLargeException and unsupported or corrupt encodings fail with IOException`() =
        runTest {
            val brotliBomb = decodeHex(BROTLI_BOMB_128K_HEX)
            val mockBase =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        when (req.url.encodedPath) {
                            "/br-bomb" ->
                                buildMockResponse(
                                    request = req,
                                    bodyBytes = brotliBomb,
                                    headers = listOf("Content-Encoding" to "br"),
                                )
                            "/bogus-encoding" ->
                                buildMockResponse(
                                    request = req,
                                    bodyBytes = byteArrayOf(0x01, 0x02, 0x03, 0x04),
                                    headers = listOf("Content-Encoding" to "bogus"),
                                )
                            "/corrupt-br" ->
                                buildMockResponse(
                                    request = req,
                                    bodyBytes = "not valid brotli bytes".toByteArray(),
                                    headers = listOf("Content-Encoding" to "br"),
                                )
                            else -> error("Unexpected path: ${req.url.encodedPath}")
                        }
                    }
                    .build()

            val transport =
                PinnedPublicHttpTransport(client = mockBase, isCleartextPermitted = { false })
            try {
                val bombErr = runCatching {
                    transport.execute(
                        HttpRequest(
                            "GET",
                            "https://sec.example.com/br-bomb",
                            maxResponseBytes = 1_024,
                        )
                    )
                }
                    .exceptionOrNull()
                assertTrue(bombErr is ResponseTooLargeException)
                assertEquals(1_024L, (bombErr as ResponseTooLargeException).maxBytes)

                val unsupportedErr = runCatching {
                    transport.execute(HttpRequest("GET", "https://sec.example.com/bogus-encoding"))
                }
                    .exceptionOrNull()
                assertTrue(unsupportedErr is IOException)
                assertFalse(unsupportedErr is ResponseTooLargeException)
                assertTrue(
                    unsupportedErr
                        ?.message
                        .orEmpty()
                        .contains("Unsupported Content-Encoding: bogus")
                )

                val corruptErr = runCatching {
                    transport.execute(HttpRequest("GET", "https://sec.example.com/corrupt-br"))
                }
                    .exceptionOrNull()
                assertTrue(corruptErr is IOException)
                assertFalse(corruptErr is ResponseTooLargeException)
                assertTrue(
                    corruptErr?.message.orEmpty().contains("Invalid br-compressed HTTP body")
                )
            } finally {
                shutdownOkHttpClient(mockBase)
            }
        }

    @Test
    fun `UTF-16LE BOM ISO-8859-1 XML prolog and Windows-1252 Content-Type decode cleanly into parseFeedXml`() =
        runTest {
            val utf16Xml =
                """<?xml version="1.0" encoding="utf-16"?><rss version="2.0"><channel>""" +
                    """<title>UTF-16 Feed</title><item><title>Café — Unicode</title>""" +
                    """<link>https://charset.example.com/utf16</link></item></channel></rss>"""
            val utf16LeWithBom =
                byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + utf16Xml.toByteArray(Charsets.UTF_16LE)

            val latin1Prefix =
                """<?xml version="1.0" encoding="ISO-8859-1"?><rss version="2.0"><channel><title>Caf"""
                    .toByteArray(Charsets.US_ASCII)
            val latin1Mid = " ".toByteArray(Charsets.US_ASCII)
            val latin1Suffix =
                """ News</title><item><title>Resume</title><link>https://charset.example.com/latin1</link></item></channel></rss>"""
                    .toByteArray(Charsets.US_ASCII)
            val latin1XmlBytes =
                latin1Prefix +
                    byteArrayOf(0xE9.toByte()) +
                    latin1Mid +
                    byteArrayOf(0x97.toByte()) +
                    latin1Suffix

            val win1252NoProlog =
                """<rss version="2.0"><channel><title>Header Charset</title><item><title>Caf"""
                    .toByteArray(Charsets.US_ASCII) +
                    byteArrayOf(0xE9.toByte(), 0x20, 0x97.toByte()) +
                    """ Win1252</title><link>https://charset.example.com/win1252</link></item></channel></rss>"""
                        .toByteArray(Charsets.US_ASCII)

            val mockBase =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        when (req.url.encodedPath) {
                            "/utf16le.xml" ->
                                buildMockResponse(
                                    request = req,
                                    bodyBytes = utf16LeWithBom,
                                    headers = listOf("Content-Type" to "application/xml"),
                                )
                            "/latin1.xml" ->
                                buildMockResponse(
                                    request = req,
                                    bodyBytes = latin1XmlBytes,
                                    headers = listOf("Content-Type" to "application/rss+xml"),
                                )
                            "/win1252.xml" ->
                                buildMockResponse(
                                    request = req,
                                    bodyBytes = win1252NoProlog,
                                    headers =
                                        listOf("Content-Type" to "text/xml; charset=windows-1252"),
                                )
                            else -> error("Unexpected path: ${req.url.encodedPath}")
                        }
                    }
                    .build()

            val fetcher =
                PublicWebFetcher(
                    transport =
                        PinnedPublicHttpTransport(
                            client = mockBase,
                            isCleartextPermitted = { false },
                        )
                )
            try {
                val utf16Body =
                    fetcher.fetchFeedXml("https://charset.example.com/utf16le.xml").getOrThrow()
                assertTrue(utf16Body.startsWith("""<?xml version="1.0" encoding="UTF-8"?>"""))
                val utf16Parsed =
                    LocalFeedPoller.parseFeedXml(
                        utf16Body,
                        "https://charset.example.com/utf16le.xml",
                    )
                assertEquals("UTF-16 Feed", utf16Parsed.title)
                assertEquals("Café — Unicode", utf16Parsed.items.single().title)

                val latin1Body =
                    fetcher.fetchFeedXml("https://charset.example.com/latin1.xml").getOrThrow()
                assertTrue(latin1Body.startsWith("""<?xml version="1.0" encoding="UTF-8"?>"""))
                val latin1Parsed =
                    LocalFeedPoller.parseFeedXml(
                        latin1Body,
                        "https://charset.example.com/latin1.xml",
                    )
                assertEquals("Café — News", latin1Parsed.title)

                val win1252Body =
                    fetcher.fetchFeedXml("https://charset.example.com/win1252.xml").getOrThrow()
                val win1252Parsed =
                    LocalFeedPoller.parseFeedXml(
                        win1252Body,
                        "https://charset.example.com/win1252.xml",
                    )
                assertEquals("Header Charset", win1252Parsed.title)
                assertEquals("Café — Win1252", win1252Parsed.items.single().title)
            } finally {
                shutdownOkHttpClient(mockBase)
            }
        }

    @Test
    fun `resolveResponseByteBudget allows 50 MiB feed cap on public transport while keeping 10 MiB default and cross-origin cap`() =
        runTest {
            assertEquals(50 * 1024 * 1024, MAX_PUBLIC_FEED_BYTES)

            // PinnedPublicHttpTransport budget rules (default 10 MiB, upper cap 50 MiB for feeds)
            val feedReq =
                HttpRequest(
                    method = "GET",
                    url = "https://feeds.example.com/large.xml",
                    maxResponseBytes = MAX_PUBLIC_FEED_BYTES,
                )
            assertEquals(
                MAX_PUBLIC_FEED_BYTES,
                resolveResponseByteBudget(
                    request = feedReq,
                    statusCode = 200,
                    defaultTextMaxBytes = DEFAULT_PUBLIC_TEXT_MAX_BYTES,
                    maxTextBytesCap = MAX_PUBLIC_FEED_BYTES,
                ),
            )
            // Non-2xx error pages stay bounded to defaultTextMaxBytes (10 MiB)
            assertEquals(
                DEFAULT_PUBLIC_TEXT_MAX_BYTES,
                resolveResponseByteBudget(
                    request = feedReq,
                    statusCode = 502,
                    defaultTextMaxBytes = DEFAULT_PUBLIC_TEXT_MAX_BYTES,
                    maxTextBytesCap = MAX_PUBLIC_FEED_BYTES,
                ),
            )
            // Requests without explicit maxResponseBytes keep the 10 MiB default
            assertEquals(
                DEFAULT_PUBLIC_TEXT_MAX_BYTES,
                resolveResponseByteBudget(
                    request = HttpRequest("GET", "https://feeds.example.com/default"),
                    statusCode = 200,
                    defaultTextMaxBytes = DEFAULT_PUBLIC_TEXT_MAX_BYTES,
                    maxTextBytesCap = MAX_PUBLIC_FEED_BYTES,
                ),
            )
            // HTML/JSON requests with explicit 5 MiB limit stay at 5 MiB
            assertEquals(
                MAX_PUBLIC_HTML_BYTES,
                resolveResponseByteBudget(
                    request =
                        HttpRequest(
                            method = "GET",
                            url = "https://feeds.example.com/post.html",
                            maxResponseBytes = MAX_PUBLIC_HTML_BYTES,
                        ),
                    statusCode = 200,
                    defaultTextMaxBytes = DEFAULT_PUBLIC_TEXT_MAX_BYTES,
                    maxTextBytesCap = MAX_PUBLIC_FEED_BYTES,
                ),
            )
            // Requests exceeding MAX_PUBLIC_FEED_BYTES are clamped to 50 MiB
            assertEquals(
                MAX_PUBLIC_FEED_BYTES,
                resolveResponseByteBudget(
                    request =
                        HttpRequest(
                            method = "GET",
                            url = "https://feeds.example.com/huge.xml",
                            maxResponseBytes = 100 * 1024 * 1024,
                        ),
                    statusCode = 200,
                    defaultTextMaxBytes = DEFAULT_PUBLIC_TEXT_MAX_BYTES,
                    maxTextBytesCap = MAX_PUBLIC_FEED_BYTES,
                ),
            )

            // ServerOkHttpTransport cross-origin redirects omit maxTextBytesCap, tightening even
            // an explicit 50 MiB maxResponseBytes down to DEFAULT_PUBLIC_TEXT_MAX_BYTES (10 MiB)
            assertEquals(
                DEFAULT_PUBLIC_TEXT_MAX_BYTES,
                resolveResponseByteBudget(
                    request = feedReq.copy(requirePublicIp = true),
                    statusCode = 200,
                    defaultTextMaxBytes = DEFAULT_PUBLIC_TEXT_MAX_BYTES,
                ),
            )

            // End-to-end check: PinnedPublicHttpTransport rejects > 50 MiB with exact 50 MiB cap,
            // while ServerOkHttpTransport cross-origin redirect rejects > 10 MiB with 10 MiB cap.
            val oversizedPublicClient =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        val declared =
                            if (req.url.encodedPath == "/over-50m") {
                                MAX_PUBLIC_FEED_BYTES.toLong() + 1L
                            } else {
                                DEFAULT_PUBLIC_TEXT_MAX_BYTES.toLong() + 1L
                            }
                        buildDeclaredLengthResponse(req, declared)
                    }
                    .build()
            val mockServer =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        buildMockResponse(
                            request = chain.request(),
                            code = 302,
                            headers = listOf("Location" to "https://cdn.example.com/over-10m"),
                        )
                    }
                    .build()
            val serverTransport =
                ServerOkHttpTransport(
                    vpnCheck = VpnTransportCheck { true },
                    serverClient = mockServer,
                    publicClient = oversizedPublicClient,
                    isCleartextPermitted = { false },
                )
            try {
                val publicTransport =
                    PinnedPublicHttpTransport(
                        client = oversizedPublicClient,
                        isCleartextPermitted = { false },
                    )
                val feedCapErr = runCatching {
                    publicTransport.execute(
                        HttpRequest(
                            method = "GET",
                            url = "https://feeds.example.com/over-50m",
                            maxResponseBytes = MAX_PUBLIC_FEED_BYTES,
                        )
                    )
                }
                    .exceptionOrNull()
                assertTrue(feedCapErr is ResponseTooLargeException)
                assertEquals(
                    MAX_PUBLIC_FEED_BYTES.toLong(),
                    (feedCapErr as ResponseTooLargeException).maxBytes,
                )

                val crossOriginErr = runCatching {
                    serverTransport.execute(
                        HttpRequest(
                            method = "GET",
                            url = "http://127.0.0.1:8080/redirect",
                            maxResponseBytes = MAX_PUBLIC_FEED_BYTES,
                        )
                    )
                }
                    .exceptionOrNull()
                assertTrue(crossOriginErr is ResponseTooLargeException)
                assertEquals(
                    DEFAULT_PUBLIC_TEXT_MAX_BYTES.toLong(),
                    (crossOriginErr as ResponseTooLargeException).maxBytes,
                )
            } finally {
                serverTransport.close()
                shutdownOkHttpClient(mockServer)
                shutdownOkHttpClient(oversizedPublicClient)
            }
        }

    @Test
    fun `LocalFeedPoller records descriptive sanitized parse errors and fetch encoding errors`() =
        runTest {
            // Unit checks for sanitizeFeedParseError formatting, control-char stripping, and cap
            assertEquals(
                "Feed XML parse failed",
                LocalFeedPoller.sanitizeFeedParseError(IllegalArgumentException()),
            )
            assertEquals(
                "Feed XML parse failed",
                LocalFeedPoller.sanitizeFeedParseError(
                    IllegalArgumentException("  \u0000\u0007\n\t ")
                ),
            )
            assertEquals(
                "Feed XML parse failed: Unsupported feed root element: html",
                LocalFeedPoller.sanitizeFeedParseError(
                    FfiFeedException.InvalidInput("Unsupported feed root element: html")
                ),
            )
            assertEquals(
                "Feed XML parse failed: Bad token at line 1",
                LocalFeedPoller.sanitizeFeedParseError(
                    IllegalArgumentException("  Bad\u0000\ttoken\r\n   at line 1\u0007  ")
                ),
            )
            val truncated =
                LocalFeedPoller.sanitizeFeedParseError(IllegalArgumentException("x".repeat(300)))
            assertEquals(120, truncated.length)
            assertTrue(truncated.startsWith("Feed XML parse failed: xxx"))

            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val feed =
                    FeedRow(
                        id = "f-diag",
                        title = "Diagnostics Feed",
                        url = "https://diag.example.com/rss.xml",
                        feedType = "rss",
                    )
                dao.upsertFeed(feed)

                val htmlFetcher = PublicWebFetcher {
                    HttpResponse(
                        statusCode = 200,
                        body = "<!DOCTYPE html><html><body>502 Bad Gateway</body></html>",
                    )
                }
                val htmlResult =
                    LocalFeedPoller.pollFeed(
                        dao = dao,
                        publicWebFetcher = htmlFetcher,
                        feed = checkNotNull(dao.getFeedById("f-diag")),
                        localPeerId = "peer-local",
                        writeLock = managed.database.writeLock,
                    )
                assertTrue(htmlResult.isFailure)
                assertEquals(
                    "Feed XML parse failed: Unsupported feed root element: html",
                    dao.getFeedById("f-diag")?.lastError,
                )

                val emptyFetcher = PublicWebFetcher {
                    HttpResponse(statusCode = 200, body = "   \n  ")
                }
                val emptyResult =
                    LocalFeedPoller.pollFeed(
                        dao = dao,
                        publicWebFetcher = emptyFetcher,
                        feed = checkNotNull(dao.getFeedById("f-diag")),
                        localPeerId = "peer-local",
                        writeLock = managed.database.writeLock,
                    )
                assertTrue(emptyResult.isFailure)
                assertEquals(
                    "Feed XML parse failed: Feed XML is empty",
                    dao.getFeedById("f-diag")?.lastError,
                )

                val bogusEncodingClient =
                    OkHttpClient.Builder()
                        .addInterceptor { chain ->
                            buildMockResponse(
                                request = chain.request(),
                                bodyBytes = byteArrayOf(0x55, 0x66, 0x77),
                                headers = listOf("Content-Encoding" to "bogus"),
                            )
                        }
                        .build()
                val bogusFetcher =
                    PublicWebFetcher(
                        transport =
                            PinnedPublicHttpTransport(
                                client = bogusEncodingClient,
                                isCleartextPermitted = { false },
                            )
                    )
                try {
                    val bogusResult =
                        LocalFeedPoller.pollFeed(
                            dao = dao,
                            publicWebFetcher = bogusFetcher,
                            feed = checkNotNull(dao.getFeedById("f-diag")),
                            localPeerId = "peer-local",
                            writeLock = managed.database.writeLock,
                        )
                    assertTrue(bogusResult.isFailure)
                    assertEquals(
                        "Unsupported Content-Encoding: bogus",
                        dao.getFeedById("f-diag")?.lastError,
                    )
                } finally {
                    shutdownOkHttpClient(bogusEncodingClient)
                }
            }
        }
}

private class SocketReply(
    val headers: List<Pair<String, String>>,
    val bodyBytes: ByteArray,
    val code: Int = 200,
)

private fun startRawSocketServer(
    server: ServerSocket,
    replies: List<SocketReply>,
    capturedAcceptEncoding: CopyOnWriteArrayList<String>,
): Thread = Thread {
    val crlf = "\r\n"
    replies.forEach { reply ->
        runCatchingIgnoring {
            server.accept().use { socket ->
                val reader = socket.getInputStream().bufferedReader()
                reader
                    .lineSequence()
                    .takeWhile { it.isNotEmpty() }
                    .filter { it.startsWith("Accept-Encoding:", ignoreCase = true) }
                    .forEach { capturedAcceptEncoding.add(it.substringAfter(':').trim()) }
                val headerLines = buildList {
                    add("HTTP/1.1 ${reply.code} OK")
                    reply.headers.forEach { (name, value) -> add("$name: $value") }
                    add("Content-Length: ${reply.bodyBytes.size}")
                    add("Connection: close")
                    add("")
                    add("")
                }
                socket.getOutputStream().apply {
                    write(headerLines.joinToString(crlf).toByteArray(Charsets.US_ASCII))
                    write(reply.bodyBytes)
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

private fun buildMockResponse(
    request: Request,
    code: Int = 200,
    bodyBytes: ByteArray = ByteArray(0),
    headers: List<Pair<String, String>> = emptyList(),
): Response {
    val builder =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
            .body(bodyBytes.toResponseBody())
    headers.forEach { (name, value) -> builder.addHeader(name, value) }
    return builder.build()
}

private fun buildDeclaredLengthResponse(request: Request, declaredLength: Long): Response =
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

private fun gzipBytes(raw: ByteArray): ByteArray =
    ByteArrayOutputStream().use { bos ->
        GZIPOutputStream(bos).use { it.write(raw) }
        bos.toByteArray()
    }

private fun deflateBytes(raw: ByteArray, nowrap: Boolean): ByteArray {
    val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, nowrap)
    return try {
        ByteArrayOutputStream().use { bos ->
            DeflaterOutputStream(bos, deflater).use { it.write(raw) }
            bos.toByteArray()
        }
    } finally {
        deflater.end()
    }
}

private fun decodeHex(hex: String): ByteArray =
    ByteArray(hex.length / 2) { index ->
        hex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
    }

private class PinnedLoopbackSocketFactory(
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

// Valid RFC 7932 Brotli encoding of UTF-8 BOM + Charles Petzold RSS 2.0 XML feed.
private const val BROTLI_RSS_WITH_BOM_HEX =
    "1f1301009d07b64d6a1b5958781e3b1b0f6b2123a877c193a9bbbfeab6540d6d" +
        "2afda9ab5e382897ffc95eb5dcf19b3d00b66b1fd495b4407e8b1388120b3010" +
        "ca2e5710b2e4de791b2b9bf7f9b54b8a31b75b1997b907481d94a412983dae5e" +
        "713cddf3cb019838a8c71c41bc1279ebb025c107cbdbfa36da07318d2d496644" +
        "30933105347241372dd2f09489d0862282777327"

// Valid RFC 7932 Brotli encoding wrapping a gzip-compressed RSS 2.0 XML feed (Content-Encoding:
// gzip, br).
private const val BROTLI_OF_GZIP_RSS_HEX =
    "0f43801f8b08000000000000ff454e5d0e82300cbe0ae100abfa686ab9806f7a" +
        "8165d4b0d06d843688b77791808fdfff87dd9aa45978d658f2ad3dbb53db11ce" +
        "aa7fee5239c230f89c59082d9a303dcc87917b840d62344ebbf67c97e6ee3f35" +
        "7fc812f34883d9a457801773af8e579f2661174a02dddb7e3e84ad0d8e4da887" +
        "e80b804b14b1ab00000003"

// Valid RFC 7932 Brotli decompression bomb: 14 compressed bytes expand to 131,072 bytes of 'A'.
private const val BROTLI_BOMB_128K_HEX = "5fffff815f22281e0b0472ef0300"
