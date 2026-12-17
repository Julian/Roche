package com.grayvines.roche.data.remote

import com.grayvines.roche.data.feeds.LocalFeedPoller
import java.io.IOException
import java.net.ConnectException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HttpTransportParityAndErrorSanitizationTest {
    @Test
    fun `ServerOkHttpTransport decodes Brotli JSON and rejects Brotli decompression bomb`() =
        runTest {
            val brJson = decodeParityHex(PARITY_BROTLI_JSON_OK_HEX)
            val brBomb = decodeParityHex(PARITY_BROTLI_BOMB_128K_HEX)
            val mockServer =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        when (req.url.encodedPath) {
                            "/api/br-ok" ->
                                parityMockResponse(
                                    request = req,
                                    bodyBytes = brJson,
                                    headers =
                                        listOf(
                                            "Content-Encoding" to "br",
                                            "Content-Type" to "application/json",
                                        ),
                                )
                            "/api/br-bomb" ->
                                parityMockResponse(
                                    request = req,
                                    bodyBytes = brBomb,
                                    headers =
                                        listOf(
                                            "Content-Encoding" to "br",
                                            "Content-Type" to "application/json",
                                        ),
                                )
                            else -> error("Unexpected path: ${req.url.encodedPath}")
                        }
                    }
                    .build()
            val transport =
                ServerOkHttpTransport(
                    vpnCheck = VpnTransportCheck { true },
                    serverClient = mockServer,
                )
            try {
                val ok = transport.execute(HttpRequest("GET", "http://127.0.0.1:8080/api/br-ok"))
                assertEquals(200, ok.statusCode)
                assertEquals("""{"status":"ok","note":"Café — br"}""", ok.body)

                val bombErr = runCatching {
                    transport.execute(
                        HttpRequest(
                            method = "GET",
                            url = "http://127.0.0.1:8080/api/br-bomb",
                            maxResponseBytes = 256,
                        )
                    )
                }
                    .exceptionOrNull()
                assertTrue(bombErr is ResponseTooLargeException)
                assertEquals(256L, (bombErr as ResponseTooLargeException).maxBytes)
            } finally {
                transport.close()
                shutdownOkHttpClient(mockServer)
            }
        }

    @Test
    fun `MIME-aware direct UTF-8 fast path preserves JSON XML plain text and falls back on Windows-1252`() =
        runTest {
            val jsonWithMeta =
                """{"a":"<meta charset='shift_jis'>","b":"<meta charset=windows-1252>","note":"Café — \"ok\""}"""
            val rssWithMeta =
                """<?xml version="1.0" encoding="utf-8"?><rss version="2.0"><channel>""" +
                    """<title>RSS Meta</title><item><title>Cafés — Post</title>""" +
                    """<description>&lt;meta charset='windows-1252'&gt; Café — ok</description>""" +
                    """<link>https://parity.example.com/1</link></item></channel></rss>"""
            val plainWithLeadingWs =
                listOf("", "  indented plain text", "  Café — line 2").joinToString("\n")
            val xmlStylesheet =
                """<?xml-stylesheet href="encoding.xsl"?><rss version="2.0"><channel>""" +
                    """<title>Styled — Feed</title><item><title>Item</title>""" +
                    """<link>https://parity.example.com/2</link></item></channel></rss>"""
            val invalidUtf8Win1252 =
                "Caf".toByteArray(Charsets.US_ASCII) +
                    byteArrayOf(0xE9.toByte(), 0x20, 0x97.toByte()) +
                    " Fallback".toByteArray(Charsets.US_ASCII)

            // Fast-path eligibility assertions
            assertTrue(canDecodeDirectlyAsUtf8(jsonWithMeta.toByteArray(), "application/json"))
            assertTrue(canDecodeDirectlyAsUtf8(rssWithMeta.toByteArray(), "application/rss+xml"))
            assertTrue(canDecodeDirectlyAsUtf8(plainWithLeadingWs.toByteArray(), "text/plain"))
            assertTrue(canDecodeDirectlyAsUtf8(xmlStylesheet.toByteArray(), "application/xml"))
            assertTrue(canDecodeDirectlyAsUtf8(invalidUtf8Win1252, "text/plain"))
            assertFalse(
                canDecodeDirectlyAsUtf8(
                    "<meta charset='windows-1252'><p>hi</p>".toByteArray(),
                    "text/html",
                )
            )
            assertFalse(
                canDecodeDirectlyAsUtf8(
                    """  <?xml version="1.0"?><rss/>""".toByteArray(),
                    "application/xml",
                )
            )
            assertFalse(
                canDecodeDirectlyAsUtf8("plain".toByteArray(), "text/plain; charset=ISO-8859-1")
            )

            val mockBase =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        when (req.url.encodedPath) {
                            "/json" ->
                                parityMockResponse(
                                    request = req,
                                    bodyBytes = jsonWithMeta.toByteArray(Charsets.UTF_8),
                                    headers = listOf("Content-Type" to "application/json"),
                                )
                            "/rss" ->
                                parityMockResponse(
                                    request = req,
                                    bodyBytes = rssWithMeta.toByteArray(Charsets.UTF_8),
                                    headers = listOf("Content-Type" to "application/rss+xml"),
                                )
                            "/plain" ->
                                parityMockResponse(
                                    request = req,
                                    bodyBytes = plainWithLeadingWs.toByteArray(Charsets.UTF_8),
                                    headers = listOf("Content-Type" to "text/plain"),
                                )
                            "/stylesheet" ->
                                parityMockResponse(
                                    request = req,
                                    bodyBytes = xmlStylesheet.toByteArray(Charsets.UTF_8),
                                    headers = listOf("Content-Type" to "application/xml"),
                                )
                            "/win1252-fallback" ->
                                parityMockResponse(
                                    request = req,
                                    bodyBytes = invalidUtf8Win1252,
                                    headers = listOf("Content-Type" to "text/plain"),
                                )
                            else -> error("Unexpected path: ${req.url.encodedPath}")
                        }
                    }
                    .build()
            try {
                val transport =
                    PinnedPublicHttpTransport(client = mockBase, isCleartextPermitted = { false })

                assertEquals(
                    jsonWithMeta,
                    transport.execute(HttpRequest("GET", "https://parity.example.com/json")).body,
                )
                val rssBody =
                    transport.execute(HttpRequest("GET", "https://parity.example.com/rss")).body
                assertEquals(rssWithMeta, rssBody)
                assertEquals(
                    "Cafés — Post",
                    LocalFeedPoller.parseFeedXml(rssBody, "https://parity.example.com/rss")
                        .items
                        .single()
                        .title,
                )
                assertEquals(
                    plainWithLeadingWs,
                    transport.execute(HttpRequest("GET", "https://parity.example.com/plain")).body,
                )
                val styledBody =
                    transport
                        .execute(HttpRequest("GET", "https://parity.example.com/stylesheet"))
                        .body
                assertEquals(xmlStylesheet, styledBody)
                assertEquals(
                    "Styled — Feed",
                    LocalFeedPoller.parseFeedXml(
                            styledBody,
                            "https://parity.example.com/stylesheet",
                        )
                        .title,
                )
                assertEquals(
                    "Café — Fallback",
                    transport
                        .execute(HttpRequest("GET", "https://parity.example.com/win1252-fallback"))
                        .body,
                )
            } finally {
                shutdownOkHttpClient(mockBase)
            }
        }

    @Test
    fun `identity mixed identity-br and too-many stacked Content-Encoding layers behave accurately`() =
        runTest {
            val brJson = decodeParityHex(PARITY_BROTLI_JSON_OK_HEX)
            val mockBase =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        when (req.url.encodedPath) {
                            "/identity" ->
                                parityMockResponse(
                                    request = req,
                                    bodyBytes = "plain identity".toByteArray(),
                                    headers = listOf("Content-Encoding" to "identity"),
                                )
                            "/identity-br" ->
                                parityMockResponse(
                                    request = req,
                                    bodyBytes = brJson,
                                    headers =
                                        listOf(
                                            "Content-Encoding" to "identity, br, identity",
                                            "Content-Type" to "application/json",
                                        ),
                                )
                            "/too-many" ->
                                parityMockResponse(
                                    request = req,
                                    bodyBytes = byteArrayOf(0x01, 0x02),
                                    headers =
                                        listOf(
                                            "Content-Encoding" to "gzip, gzip, gzip, gzip, gzip"
                                        ),
                                )
                            else -> error("Unexpected path: ${req.url.encodedPath}")
                        }
                    }
                    .build()
            try {
                val transport =
                    PinnedPublicHttpTransport(client = mockBase, isCleartextPermitted = { false })

                assertEquals(
                    "plain identity",
                    transport.execute(HttpRequest("GET", "https://enc.example.com/identity")).body,
                )
                assertEquals(
                    """{"status":"ok","note":"Café — br"}""",
                    transport
                        .execute(HttpRequest("GET", "https://enc.example.com/identity-br"))
                        .body,
                )

                val tooManyErr = runCatching {
                    transport.execute(HttpRequest("GET", "https://enc.example.com/too-many"))
                }
                    .exceptionOrNull()
                assertTrue(tooManyErr is IOException)
                assertFalse(tooManyErr is ResponseTooLargeException)
                assertTrue(tooManyErr?.message.orEmpty().contains("Too many stacked"))
            } finally {
                shutdownOkHttpClient(mockBase)
            }
        }

    @Test
    fun `truncateToMaxResponseBytes sends identity encoding and non-2xx binary errors decompress safely`() =
        runTest {
            val brErrJson = decodeParityHex(PARITY_BROTLI_ERROR_JSON_HEX)
            val brBomb = decodeParityHex(PARITY_BROTLI_BOMB_128K_HEX)
            val capturedAcceptEncodings = CopyOnWriteArrayList<String>()

            // Unit check on buildOkHttpRequest for truncateToMaxResponseBytes with expectBinary =
            // false
            val truncateReq =
                buildOkHttpRequest(
                    HttpRequest(
                        method = "GET",
                        url = "https://trunc.example.com/prefix",
                        expectBinary = false,
                        maxResponseBytes = 16,
                        truncateToMaxResponseBytes = true,
                    ),
                    "https://trunc.example.com/prefix",
                )
            assertEquals("identity", truncateReq.header(HEADER_ACCEPT_ENCODING))

            val mockBase =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        capturedAcceptEncodings.add(req.header(HEADER_ACCEPT_ENCODING).orEmpty())
                        when (req.url.encodedPath) {
                            "/prefix" ->
                                parityMockResponse(
                                    request = req,
                                    bodyBytes = "0123456789abcdef-extra".toByteArray(),
                                    headers = listOf("Content-Type" to "text/plain"),
                                )
                            "/bin-404-br" ->
                                parityMockResponse(
                                    request = req,
                                    code = 404,
                                    bodyBytes = brErrJson,
                                    headers =
                                        listOf(
                                            "Content-Encoding" to "br",
                                            "Content-Type" to "application/problem+json",
                                        ),
                                )
                            "/bin-502-bogus" ->
                                parityMockResponse(
                                    request = req,
                                    code = 502,
                                    bodyBytes = "Bad Gateway".toByteArray(),
                                    headers =
                                        listOf(
                                            "Content-Encoding" to "bogus",
                                            "Content-Type" to "text/plain",
                                        ),
                                )
                            "/bin-500-bomb" ->
                                parityMockResponse(
                                    request = req,
                                    code = 500,
                                    bodyBytes = brBomb,
                                    headers = listOf("Content-Encoding" to "br"),
                                )
                            else -> error("Unexpected path: ${req.url.encodedPath}")
                        }
                    }
                    .build()
            try {
                val transport =
                    PinnedPublicHttpTransport(client = mockBase, isCleartextPermitted = { false })

                val prefixResp =
                    transport.execute(
                        HttpRequest(
                            method = "GET",
                            url = "https://trunc.example.com/prefix",
                            expectBinary = false,
                            maxResponseBytes = 16,
                            truncateToMaxResponseBytes = true,
                        )
                    )
                assertEquals("0123456789abcdef", prefixResp.body)

                val bin404 =
                    transport.execute(
                        HttpRequest(
                            method = "GET",
                            url = "https://trunc.example.com/bin-404-br",
                            expectBinary = true,
                        )
                    )
                assertEquals(404, bin404.statusCode)
                assertEquals(
                    """{"title":"Not Found","status":404,"detail":"Compressed error"}""",
                    bin404.body,
                )
                assertArrayEquals(brErrJson, bin404.bodyBytes)

                val bin502 =
                    transport.execute(
                        HttpRequest(
                            method = "GET",
                            url = "https://trunc.example.com/bin-502-bogus",
                            expectBinary = true,
                        )
                    )
                assertEquals(502, bin502.statusCode)
                assertEquals("Bad Gateway", bin502.body)

                val bombErr = runCatching {
                    transport.execute(
                        HttpRequest(
                            method = "GET",
                            url = "https://trunc.example.com/bin-500-bomb",
                            expectBinary = true,
                            maxResponseBytes = 256,
                        )
                    )
                }
                    .exceptionOrNull()
                assertTrue(bombErr is ResponseTooLargeException)
                assertEquals(256L, (bombErr as ResponseTooLargeException).maxBytes)

                assertEquals(
                    listOf("identity", "identity", "identity", "identity"),
                    capturedAcceptEncodings.toList(),
                )
            } finally {
                shutdownOkHttpClient(mockBase)
            }
        }

    @Test
    fun `resolveResponseByteBudget clamps zero negative and Int MAX_VALUE inputs defensively`() {
        val zeroReq = HttpRequest("GET", "https://budget.example.com/a", maxResponseBytes = 0)
        val negativeReq = HttpRequest("GET", "https://budget.example.com/b", maxResponseBytes = -1)
        val maxIntReq =
            HttpRequest("GET", "https://budget.example.com/c", maxResponseBytes = Int.MAX_VALUE)

        assertEquals(
            1,
            resolveResponseByteBudget(
                request = zeroReq,
                statusCode = 200,
                defaultTextMaxBytes = DEFAULT_PUBLIC_TEXT_MAX_BYTES,
                maxTextBytesCap = MAX_PUBLIC_FEED_BYTES,
            ),
        )
        assertEquals(
            1,
            resolveResponseByteBudget(
                request = negativeReq,
                statusCode = 200,
                defaultTextMaxBytes = DEFAULT_PUBLIC_TEXT_MAX_BYTES,
                maxTextBytesCap = MAX_PUBLIC_FEED_BYTES,
            ),
        )
        assertEquals(
            MAX_PUBLIC_FEED_BYTES,
            resolveResponseByteBudget(
                request = maxIntReq,
                statusCode = 200,
                defaultTextMaxBytes = DEFAULT_PUBLIC_TEXT_MAX_BYTES,
                maxTextBytesCap = MAX_PUBLIC_FEED_BYTES,
            ),
        )
        assertEquals(
            DEFAULT_PUBLIC_TEXT_MAX_BYTES,
            resolveResponseByteBudget(
                request = maxIntReq,
                statusCode = 200,
                defaultTextMaxBytes = DEFAULT_PUBLIC_TEXT_MAX_BYTES,
            ),
        )
        assertEquals(
            1,
            resolveResponseByteBudget(
                request = HttpRequest("GET", "https://budget.example.com/d"),
                statusCode = 200,
                defaultTextMaxBytes = 0,
            ),
        )
    }

    @Test
    fun `LocalFeedPoller error sanitizers strip controls scrub IPs pick first non-blank line and preserve surrogate pairs`() {
        // Leading newlines are skipped to pick first non-blank line; ANSI/control chars stripped
        assertEquals(
            "Connection reset",
            LocalFeedPoller.sanitizeFeedFetchError(
                IOException(listOf("", "", "  Connection reset", "second").joinToString("\n"))
            ),
        )
        assertEquals(
            "[31mStream aborted",
            LocalFeedPoller.sanitizeFeedFetchError(
                IOException("\u001B[31mStream\u0007\u0000  aborted")
            ),
        )
        assertEquals(
            "Feed fetch failed",
            LocalFeedPoller.sanitizeFeedFetchError(IOException(" \n\u0000\u0007\t ")),
        )

        // Resolved IPv4 and IPv6 endpoint suffixes are scrubbed from ConnectException messages
        assertEquals(
            "Failed to connect to feeds.example.com",
            LocalFeedPoller.sanitizeFeedFetchError(
                ConnectException("Failed to connect to feeds.example.com/93.184.216.34:443")
            ),
        )
        assertEquals(
            "Failed to connect to feeds.example.com",
            LocalFeedPoller.sanitizeFeedFetchError(
                ConnectException("Failed to connect to feeds.example.com/[2606:2800:220:1::1]:443")
            ),
        )
        assertEquals(
            "failed to connect to feeds.example.com (port 443) from (port 48123) after 10000ms",
            LocalFeedPoller.sanitizeFeedFetchError(
                ConnectException(
                    "failed to connect to feeds.example.com/2606:2800:220:1::1 (port 443) " +
                        "from /fd7a:115c:a1e0::42 (port 48123) after 10000ms"
                )
            ),
        )
        assertEquals(
            "Failed to connect to feeds.example.com",
            LocalFeedPoller.sanitizeFeedFetchError(
                ConnectException("Failed to connect to feeds.example.com/[fe80::1%wlan0]:443")
            ),
        )

        // Leading >1,024 ASCII spaces before an XML prolog falls back to Rust FFI
        val paddedXml =
            (" ".repeat(1_040) + """<?xml version="1.0" encoding="ISO-8859-1"?><r/>""").toByteArray(
                Charsets.ISO_8859_1
            )
        assertFalse(canDecodeDirectlyAsUtf8(paddedXml, "application/xml"))
        assertFalse(canDecodeDirectlyAsUtf8(paddedXml, null))

        // ResponseTooLargeException and corrupt compressed stream messages remain clear
        assertEquals(
            "Response exceeds maximum allowed size of 1024 bytes",
            LocalFeedPoller.sanitizeFeedFetchError(ResponseTooLargeException(maxBytes = 1_024L)),
        )
        assertEquals(
            "Invalid br-compressed HTTP body: unexpected eof",
            LocalFeedPoller.sanitizeFeedFetchError(
                IOException("Invalid br-compressed HTTP body: unexpected eof")
            ),
        )

        // UTF-16 surrogate pair straddling index 119-120 must NOT leave an unpaired high surrogate
        val rocket = "\uD83D\uDE80"
        val fetchStraddle =
            LocalFeedPoller.sanitizeFeedFetchError(IOException("a".repeat(119) + rocket + "tail"))
        assertEquals(119, fetchStraddle.length)
        assertFalse(fetchStraddle.last().isHighSurrogate())

        // "Feed XML parse failed: " is 23 chars; 23 + 96 = 119 chars before rocket
        val parseStraddle =
            LocalFeedPoller.sanitizeFeedParseError(
                IllegalArgumentException("b".repeat(96) + rocket + "tail")
            )
        assertEquals(119, parseStraddle.length)
        assertFalse(parseStraddle.last().isHighSurrogate())

        // Full surrogate pair ending exactly at index 119-120 (indices 118..119) is preserved
        val fetchExactPair =
            LocalFeedPoller.sanitizeFeedFetchError(IOException("a".repeat(118) + rocket + "tail"))
        assertEquals(120, fetchExactPair.length)
        assertTrue(fetchExactPair.endsWith(rocket))
    }
}

private fun parityMockResponse(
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

private fun decodeParityHex(hex: String): ByteArray =
    ByteArray(hex.length / 2) { index ->
        hex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
    }

// Valid RFC 7932 Brotli encoding of `{"status":"ok","note":"Café — br"}`.
private const val PARITY_BROTLI_JSON_OK_HEX =
    "0f12807b22737461747573223a226f6b222c226e6f7465223a22436166c3a920e28094206272227d03"

// Valid RFC 7932 Brotli encoding of `{"title":"Not Found","status":404,"detail":"Compressed
// error"}`.
private const val PARITY_BROTLI_ERROR_JSON_HEX =
    "1f3d00a02c0e6c5b48f60d3358e944e107b5080dcbde1a724a1d96be8279ab363ad8800387c05e17fb6163ec7c25" +
        "baad7c5ae11fc311b0a46974d0d8225706"

// Valid RFC 7932 Brotli decompression bomb: 14 compressed bytes expand to 131,072 bytes of 'A'.
private const val PARITY_BROTLI_BOMB_128K_HEX = "5fffff815f22281e0b0472ef0300"
