package com.grayvines.roche.data.boards

import com.grayvines.roche.core.RocheDispatchers
import com.grayvines.roche.core.SYNC_MAX_URL_LEN
import com.grayvines.roche.core.extractPreviewThumbnailFromHtml
import com.grayvines.roche.core.youtubeThumbnailUrl
import com.grayvines.roche.data.remote.HtmlHeadEndScanner
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.drainHtmlHeadPrefix
import com.grayvines.roche.data.remote.looksLikeBinaryPrefix
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import uniffi.roche_core_ffi.FfiHttpBodyException

@OptIn(ExperimentalCoroutinesApi::class)
class BoardPreviewRepositoryTest {

    @Test
    fun `canonicalizePreviewUrl strips fragments enforces length cap and blocks non-public URLs`() {
        assertEquals(
            "https://example.com/post?a=1",
            canonicalizePreviewUrl("https://example.com/post?a=1#section-2"),
        )
        assertNull(canonicalizePreviewUrl("http://127.0.0.1/secret"))
        assertNull(canonicalizePreviewUrl("http://192.168.1.5/page"))
        assertNull(canonicalizePreviewUrl("https://user:pass@example.com/page"))
        assertNull(canonicalizePreviewUrl("localpdf://doc-1"))
        val oversized = "https://example.com/" + "a".repeat(SYNC_MAX_URL_LEN)
        assertNull(canonicalizePreviewUrl(oversized))
    }

    @Test
    fun `validateUsablePreviewThumbnail enforces HTTPS and rejects SVG favicons and pixels`() {
        assertEquals(
            "https://cdn.example.com/hero.jpg",
            validateUsablePreviewThumbnail("https://cdn.example.com/hero.jpg"),
        )
        assertNull(validateUsablePreviewThumbnail("http://cdn.example.com/hero.jpg"))
        assertNull(validateUsablePreviewThumbnail("https://cdn.example.com/logo.svg"))
        assertNull(validateUsablePreviewThumbnail("https://cdn.example.com/favicon.ico"))
        assertNull(
            validateUsablePreviewThumbnail("https://s.w.org/images/core/emoji/15/72x72/1f600.png")
        )
        assertNull(validateUsablePreviewThumbnail("https://127.0.0.1/card.png"))
    }

    @Test
    fun `HtmlHeadEndScanner skips comments scripts and meta attributes and stops at real head close`() =
        runTest {
            val html =
                listOf(
                        "<html><head>",
                        "<!-- </head> in comment -->",
                        """<script>const x = "</head>";</script>""",
                        "<title>Test </head> Title</title>",
                        """<meta property="og:title" content="a </head> b">""",
                        """<meta property="og:image" content="/hero.webp">""",
                        "</head><body>" + "X".repeat(65_536) + "</body></html>",
                    )
                    .joinToString("\n")

            val bytes = html.toByteArray(Charsets.UTF_8)
            val found = HtmlHeadEndScanner().use { scanner -> scanner.feedChunk(bytes, bytes.size) }
            assertTrue(found > 0)
            val prefix = String(bytes, 0, found, Charsets.UTF_8)
            assertTrue(prefix.contains("""og:image"""))
            assertFalse(prefix.contains("<body>"))

            // Incremental chunk-by-chunk feeding produces the exact same head boundary.
            val chunkedFound =
                HtmlHeadEndScanner().use { scanner ->
                    var offset = -1
                    var pos = 0
                    while (pos < bytes.size && offset < 0) {
                        val end = minOf(pos + 7, bytes.size)
                        val chunk = bytes.copyOfRange(pos, end)
                        offset = scanner.feedChunk(chunk, chunk.size)
                        pos = end
                    }
                    offset
                }
            assertEquals(found, chunkedFound)

            // Implicit <body> cutoff when </head> is omitted.
            val implicitBodyHtml =
                """<html><head><meta property="og:image" content="/implicit.webp"><body><p>Body</p></body></html>"""
            val implicitBytes = implicitBodyHtml.toByteArray(Charsets.UTF_8)
            val implicitFound =
                HtmlHeadEndScanner().use { scanner -> scanner.feedChunk(implicitBytes) }
            assertEquals(implicitBodyHtml.indexOf("<body>"), implicitFound)

            val drained =
                drainHtmlHeadPrefix(
                    stream = ByteArrayInputStream(bytes),
                    maxBytes = PREVIEW_MAX_HEAD_BYTES,
                    stopAtHeadEnd = true,
                    rejectBinaryPrefix = true,
                )
            assertNotNull(drained)
            assertTrue(drained!!.size < 16_384)
            assertEquals(
                "https://example.com/hero.webp",
                extractPreviewThumbnailFromHtml(
                    String(drained, Charsets.UTF_8),
                    "https://example.com/post",
                ),
            )
        }

    @Test
    fun `fetchHtmlHeadPrefix short-circuits non-HTML and binary payloads and captures finalUrl`() =
        runTest {
            val transport = HttpTransport { req ->
                when (req.url) {
                    "https://example.com/doc" -> {
                        HttpResponse(
                            statusCode = 200,
                            body = "%PDF-1.7 binary",
                            headers = mapOf("Content-Type" to "application/pdf"),
                        )
                    }
                    "https://example.com/png-no-ct" -> {
                        HttpResponse(
                            statusCode = 200,
                            body = "",
                            bodyBytes =
                                byteArrayOf(
                                    0x89.toByte(),
                                    0x50,
                                    0x4E,
                                    0x47,
                                    0x0D,
                                    0x0A,
                                    0x1A,
                                    0x0A,
                                ),
                        )
                    }
                    "https://example.com/short" -> {
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """<html><head><meta property="og:image" content="../img/card.jpg"></head></html>""",
                            headers = mapOf("Content-Type" to "text/html; charset=utf-8"),
                            finalUrl = "https://blog.example.com/2026/post/index.html",
                        )
                    }
                    else -> {
                        HttpResponse(statusCode = 404, body = "")
                    }
                }
            }
            val fetcher = PublicWebFetcher(transport)

            assertNull(fetcher.fetchHtmlHeadPrefix("https://example.com/doc").getOrThrow())
            assertNull(fetcher.fetchHtmlHeadPrefix("https://example.com/png-no-ct").getOrThrow())
            assertTrue(
                looksLikeBinaryPrefix(
                    byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
                )
            )
            assertFalse(looksLikeBinaryPrefix("<html><head></head></html>".toByteArray()))

            val prefix = fetcher.fetchHtmlHeadPrefix("https://example.com/short").getOrThrow()
            assertNotNull(prefix)
            assertEquals("https://blog.example.com/2026/post/index.html", prefix!!.finalUrl)
            assertEquals(
                "https://blog.example.com/2026/img/card.jpg",
                extractPreviewThumbnailFromHtml(prefix.html, prefix.finalUrl),
            )
        }

    @Test
    fun `zero-network short-circuits skip HN self-posts media PDFs YouTube and existing Tier 1`() =
        runTest {
            val calls = AtomicInteger(0)
            val dispatcher = StandardTestDispatcher(testScheduler)
            val repoScope = CoroutineScope(SupervisorJob() + dispatcher)
            try {
                val repo =
                    BoardPreviewRepository(
                        publicWebFetcher =
                            PublicWebFetcher {
                                calls.incrementAndGet()
                                HttpResponse(statusCode = 200, body = "")
                            },
                        scope = repoScope,
                        diskCache = BoardPreviewDiskCache(null),
                        isOffline = { false },
                        dispatchers = RocheDispatchers(default = dispatcher, io = dispatcher),
                        batchDebounceMs = 0L,
                    )

                assertEquals(
                    "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg",
                    youtubeThumbnailUrl("https://youtu.be/dQw4w9WgXcQ"),
                )
                assertEquals(
                    "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg",
                    repo.peekThumbnail("https://www.youtube.com/watch?v=dQw4w9WgXcQ"),
                )

                repo.requestPreview("https://news.ycombinator.com/item?id=12345")
                repo.requestPreview("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
                repo.requestPreview("https://example.com/paper.pdf")
                repo.requestPreview("https://example.com/episode.mp3")
                repo.requestPreview("https://example.com/clip.mp4")
                repo.requestPreview("http://127.0.0.1/local")
                repo.requestPreview(
                    rawUrl = "https://example.com/already-has-thumb",
                    existingThumbnailUrl = "https://cdn.example.com/existing.jpg",
                )
                advanceUntilIdle()
                assertEquals(0, calls.get())
            } finally {
                repoScope.cancel()
            }
        }

    @Test
    fun `fetches relative preview thumbnail persists to disk and serves read-only offline`() =
        runTest {
            val cacheDir = Files.createTempDirectory("board-preview-test").toFile()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val repoScope = CoroutineScope(SupervisorJob() + dispatcher)
            try {
                val clock = AtomicLong(1_000_000L)
                val calls = AtomicInteger(0)
                val transport = HttpTransport { req: HttpRequest ->
                    calls.incrementAndGet()
                    assertEquals("identity", req.headers["Accept-Encoding"])
                    assertTrue(req.htmlHeadPrefixOnly)
                    HttpResponse(
                        statusCode = 200,
                        body =
                            """<html><head><meta property="og:image" content="/assets/preview.jpg"></head></html>""",
                        headers = mapOf("Content-Type" to "text/html"),
                        finalUrl = "https://news.example.org/2026/story",
                    )
                }
                val repo =
                    BoardPreviewRepository(
                        publicWebFetcher = PublicWebFetcher(transport),
                        scope = repoScope,
                        diskCache = BoardPreviewDiskCache(cacheDir),
                        isOffline = { false },
                        dispatchers = RocheDispatchers(default = dispatcher, io = dispatcher),
                        clockMs = clock::get,
                        batchDebounceMs = 10L,
                    )

                repo.requestPreview("https://example.org/redirect-story#comments")
                advanceTimeBy(100L)
                advanceUntilIdle()

                val resolved =
                    withTimeout(1_000L) {
                        repo.observeThumbnail("https://example.org/redirect-story").first {
                            it != null
                        }
                    }
                assertEquals("https://news.example.org/assets/preview.jpg", resolved)
                assertEquals(
                    "https://news.example.org/assets/preview.jpg",
                    repo.peekThumbnail("https://example.org/redirect-story#other"),
                )
                assertEquals(1, calls.get())

                // Trigger debounced disk save (1500ms)
                advanceTimeBy(2_000L)
                advanceUntilIdle()

                // Cold-start second repository offline -> loads from disk without network call.
                val offlineCalls = AtomicInteger(0)
                val offlineRepo =
                    BoardPreviewRepository(
                        publicWebFetcher =
                            PublicWebFetcher {
                                offlineCalls.incrementAndGet()
                                error("offline must never call network")
                            },
                        scope = repoScope,
                        diskCache = BoardPreviewDiskCache(cacheDir),
                        isOffline = { true },
                        dispatchers = RocheDispatchers(default = dispatcher, io = dispatcher),
                        clockMs = { clock.get() + PREVIEW_POSITIVE_FRESH_TTL_MS + 60_000L },
                        batchDebounceMs = 10L,
                    )
                offlineRepo.requestPreview("https://example.org/redirect-story")
                advanceUntilIdle()
                assertEquals(
                    "https://news.example.org/assets/preview.jpg",
                    offlineRepo.currentThumbnail("https://example.org/redirect-story"),
                )
                assertEquals(0, offlineCalls.get())
            } finally {
                repoScope.cancel()
                cacheDir.deleteRecursively()
            }
        }

    @Test
    fun `HTTP 429 triggers 10m host cooldown and 3 transient errors trigger 2m host cooldown`() =
        runTest {
            val clock = AtomicLong(10_000_000L)
            val rateLimitedCalls = AtomicInteger(0)
            val flakyCalls = AtomicInteger(0)
            val dispatcher = StandardTestDispatcher(testScheduler)
            val repoScope = CoroutineScope(SupervisorJob() + dispatcher)
            try {
                val transport = HttpTransport { req ->
                    when {
                        req.url.contains("ratelimited.example.com") -> {
                            rateLimitedCalls.incrementAndGet()
                            HttpResponse(statusCode = 429, body = "slow down")
                        }
                        req.url.contains("flaky.example.com") -> {
                            flakyCalls.incrementAndGet()
                            throw IOException("connection reset")
                        }
                        else -> {
                            HttpResponse(statusCode = 404, body = "")
                        }
                    }
                }
                val repo =
                    BoardPreviewRepository(
                        publicWebFetcher = PublicWebFetcher(transport),
                        scope = repoScope,
                        diskCache = BoardPreviewDiskCache(null),
                        isOffline = { false },
                        dispatchers = RocheDispatchers(default = dispatcher, io = dispatcher),
                        clockMs = clock::get,
                        batchDebounceMs = 0L,
                    )

                // 1. First URL hits 429 -> second URL on same host is skipped while in 10m
                // cooldown.
                repo.requestPreview("https://ratelimited.example.com/a")
                advanceUntilIdle()
                assertEquals(1, rateLimitedCalls.get())

                repo.requestPreview("https://ratelimited.example.com/b")
                advanceUntilIdle()
                assertEquals(1, rateLimitedCalls.get())

                // After 10m cooldown expires, host is retried.
                clock.addAndGet(PREVIEW_HOST_RATE_LIMIT_COOLDOWN_MS + 1_000L)
                repo.requestPreview("https://ratelimited.example.com/c")
                advanceUntilIdle()
                assertEquals(2, rateLimitedCalls.get())

                // 2. Three consecutive transient failures trigger 2m host cooldown.
                repo.requestPreview("https://flaky.example.com/1")
                advanceUntilIdle()
                repo.requestPreview("https://flaky.example.com/2")
                advanceUntilIdle()
                repo.requestPreview("https://flaky.example.com/3")
                advanceUntilIdle()
                assertEquals(3, flakyCalls.get())

                // Fourth URL on same host is skipped during 2m cooldown.
                repo.requestPreview("https://flaky.example.com/4")
                advanceUntilIdle()
                assertEquals(3, flakyCalls.get())

                // After 2m cooldown expires, host can be retried.
                clock.addAndGet(PREVIEW_HOST_TRANSIENT_COOLDOWN_MS + 1_000L)
                repo.requestPreview("https://flaky.example.com/5")
                advanceUntilIdle()
                assertEquals(4, flakyCalls.get())
            } finally {
                repoScope.cancel()
            }
        }

    @Test
    fun `per-URL timeout is treated as transient failure and seedFound warms peekThumbnail`() =
        runTest {
            val clock = AtomicLong(20_000_000L)
            val calls = AtomicInteger(0)
            val dispatcher = StandardTestDispatcher(testScheduler)
            val repoScope = CoroutineScope(SupervisorJob() + dispatcher)
            try {
                val transport = HttpTransport {
                    calls.incrementAndGet()
                    delay(5_000L)
                    HttpResponse(statusCode = 200, body = "")
                }
                val repo =
                    BoardPreviewRepository(
                        publicWebFetcher = PublicWebFetcher(transport),
                        scope = repoScope,
                        diskCache = BoardPreviewDiskCache(null),
                        isOffline = { false },
                        dispatchers = RocheDispatchers(default = dispatcher, io = dispatcher),
                        clockMs = clock::get,
                        batchDebounceMs = 0L,
                        perUrlTimeoutMs = 500L,
                    )

                repo.requestPreview("https://slow.example.com/post")
                advanceTimeBy(1_000L)
                advanceUntilIdle()
                assertEquals(1, calls.get())
                assertNull(repo.peekThumbnail("https://slow.example.com/post"))

                // Seeding from full reader extraction warms cache immediately.
                repo.seedFound(
                    "https://slow.example.com/post",
                    "https://cdn.example.com/reader.jpg",
                )
                advanceUntilIdle()
                assertEquals(
                    "https://cdn.example.com/reader.jpg",
                    repo.peekThumbnail("https://slow.example.com/post#top"),
                )
            } finally {
                repoScope.cancel()
            }
        }

    @Test
    fun `resolveBoardItemTier1Thumbnail prefers linked entry thumbnail and falls back to YouTube`() {
        assertEquals(
            "https://cdn.example.com/entry.jpg",
            resolveBoardItemTier1Thumbnail(
                url = "https://example.com/story",
                linkedEntryThumbnailUrl = "https://cdn.example.com/entry.jpg",
            ),
        )
        assertEquals(
            "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg",
            resolveBoardItemTier1Thumbnail(
                url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                linkedEntryThumbnailUrl = null,
            ),
        )
        // Emoji/non-thumbnail linked URL falls back cleanly to YouTube or null.
        assertEquals(
            "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg",
            resolveBoardItemTier1Thumbnail(
                url = "https://youtu.be/dQw4w9WgXcQ",
                linkedEntryThumbnailUrl = "https://s.w.org/images/core/emoji/15/72x72/1f600.png",
            ),
        )
        assertNull(
            resolveBoardItemTier1Thumbnail(
                url = "https://example.com/story",
                linkedEntryThumbnailUrl = "https://s.w.org/images/core/emoji/15/72x72/1f600.png",
            )
        )
        // Cleartext http:// linked URL falls back cleanly to YouTube or null.
        assertEquals(
            "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg",
            resolveBoardItemTier1Thumbnail(
                url = "https://youtu.be/dQw4w9WgXcQ",
                linkedEntryThumbnailUrl = "http://cdn.example.com/insecure.jpg",
            ),
        )
        assertNull(
            resolveBoardItemTier1Thumbnail(
                url = "https://example.com/story",
                linkedEntryThumbnailUrl = "http://cdn.example.com/insecure.jpg",
            )
        )
    }

    @Test
    fun `routePreviewUrl and fetch support WHATWG query brackets like tags bracket rust`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val repoScope = CoroutineScope(SupervisorJob() + dispatcher)
            try {
                val bracketUrl = "https://example.org/search?tags[]=rust"
                val route = routePreviewUrl(bracketUrl)
                assertTrue(route is PreviewRoute.Fetchable)

                val calls = AtomicInteger(0)
                val repo =
                    BoardPreviewRepository(
                        publicWebFetcher =
                            PublicWebFetcher {
                                calls.incrementAndGet()
                                HttpResponse(
                                    statusCode = 200,
                                    body =
                                        """<html><head><meta property="og:image" content="https://cdn.example.org/rust.png"></head></html>""",
                                    headers = mapOf("Content-Type" to "text/html"),
                                )
                            },
                        scope = repoScope,
                        diskCache = BoardPreviewDiskCache(null),
                        isOffline = { false },
                        dispatchers = RocheDispatchers(default = dispatcher, io = dispatcher),
                        batchDebounceMs = 0L,
                    )

                repo.requestPreview(bracketUrl)
                advanceUntilIdle()
                assertEquals(1, calls.get())
                assertEquals("https://cdn.example.org/rust.png", repo.peekThumbnail(bracketUrl))
            } finally {
                repoScope.cancel()
            }
        }

    @Test
    fun `cold-start seedFound preserves persisted disk cache and never clobbers valid preview`() =
        runTest {
            val cacheDir = Files.createTempDirectory("board-preview-seed-test").toFile()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val repoScope = CoroutineScope(SupervisorJob() + dispatcher)
            try {
                val now = 5_000_000L
                val existingUrl = "https://example.org/existing-story"
                val newUrl = "https://example.org/new-story"
                BoardPreviewDiskCache(cacheDir)
                    .save(
                        mapOf(
                            existingUrl to
                                PersistedBoardPreview(
                                    fetchedAtMs = now,
                                    thumbnailUrl = "https://cdn.example.org/existing.jpg",
                                )
                        ),
                        nowMs = now,
                    )

                val repo =
                    BoardPreviewRepository(
                        publicWebFetcher = PublicWebFetcher { error("no network expected") },
                        scope = repoScope,
                        diskCache = BoardPreviewDiskCache(cacheDir),
                        isOffline = { true },
                        dispatchers = RocheDispatchers(default = dispatcher, io = dispatcher),
                        clockMs = { now + 1_000L },
                        batchDebounceMs = 0L,
                    )

                // Cold-start seedFound loads disk cache first, so existingUrl is preserved on save.
                repo.seedFound(newUrl, "https://cdn.example.org/new.jpg")
                advanceUntilIdle()

                // Invalid http:// thumbnail must NOT clobber the valid HTTPS preview.
                repo.seedFound(newUrl, "http://cdn.example.org/insecure.jpg")
                advanceUntilIdle()
                assertEquals("https://cdn.example.org/new.jpg", repo.peekThumbnail(newUrl))

                val persisted = BoardPreviewDiskCache(cacheDir).load(now + 2_000L)
                assertEquals(
                    "https://cdn.example.org/existing.jpg",
                    persisted[existingUrl]?.thumbnailUrl,
                )
                assertEquals("https://cdn.example.org/new.jpg", persisted[newUrl]?.thumbnailUrl)
            } finally {
                repoScope.cancel()
                cacheDir.deleteRecursively()
            }
        }

    @Test
    fun `classifyPreviewError treats corrupt compression SSRF TLS and 404 as authoritative empty`() =
        runTest {
            assertEquals(
                PreviewErrorKind.AUTHORITATIVE_EMPTY_NO_RESET,
                classifyPreviewError(
                    IOException(
                        "bad gzip",
                        FfiHttpBodyException.InvalidCompressedStream("corrupt gzip"),
                    )
                ),
            )
            assertEquals(
                PreviewErrorKind.AUTHORITATIVE_EMPTY_NO_RESET,
                classifyPreviewError(
                    IOException(
                        "unsupported",
                        FfiHttpBodyException.UnsupportedEncoding("zstd"),
                    )
                ),
            )
            assertEquals(
                PreviewErrorKind.AUTHORITATIVE_EMPTY_NO_RESET,
                classifyPreviewError(
                    UnknownHostException("Blocked private or local IP for upstream host: evil.org")
                ),
            )
            assertEquals(
                PreviewErrorKind.AUTHORITATIVE_EMPTY_NO_RESET,
                classifyPreviewError(IOException("Blocked non-public upstream host: 10.0.0.1")),
            )
            assertEquals(
                PreviewErrorKind.AUTHORITATIVE_EMPTY_NO_RESET,
                classifyPreviewError(SSLPeerUnverifiedException("hostname mismatch")),
            )
            assertEquals(
                PreviewErrorKind.AUTHORITATIVE_EMPTY_HOST_OK,
                classifyPreviewError(HttpStatusException(404)),
            )

            // Verify 3 permanent/SSRF/corrupt-gzip errors on one host NEVER trigger host cooldown.
            val clock = AtomicLong(30_000_000L)
            val calls = AtomicInteger(0)
            val dispatcher = StandardTestDispatcher(testScheduler)
            val repoScope = CoroutineScope(SupervisorJob() + dispatcher)
            try {
                val repo =
                    BoardPreviewRepository(
                        publicWebFetcher =
                            PublicWebFetcher { req ->
                                calls.incrementAndGet()
                                when {
                                    req.url.endsWith("/gzip") -> {
                                        throw IOException(
                                            "corrupt",
                                            FfiHttpBodyException.InvalidCompressedStream("bad"),
                                        )
                                    }
                                    req.url.endsWith("/zstd") -> {
                                        throw IOException(
                                            "unsupported",
                                            FfiHttpBodyException.UnsupportedEncoding("zstd"),
                                        )
                                    }
                                    req.url.endsWith("/ssrf") -> {
                                        throw UnknownHostException(
                                            "Blocked private or local IP for upstream host: mixed.org"
                                        )
                                    }
                                    req.url.endsWith("/404") -> {
                                        HttpResponse(statusCode = 404, body = "")
                                    }
                                    else -> {
                                        HttpResponse(
                                            statusCode = 200,
                                            body =
                                                """<html><head><meta property="og:image" content="https://cdn.mixed.org/ok.jpg"></head></html>""",
                                            headers = mapOf("Content-Type" to "text/html"),
                                        )
                                    }
                                }
                            },
                        scope = repoScope,
                        diskCache = BoardPreviewDiskCache(null),
                        isOffline = { false },
                        dispatchers = RocheDispatchers(default = dispatcher, io = dispatcher),
                        clockMs = clock::get,
                        batchDebounceMs = 0L,
                    )

                repo.requestPreview("https://mixed.org/gzip")
                advanceUntilIdle()
                repo.requestPreview("https://mixed.org/zstd")
                advanceUntilIdle()
                repo.requestPreview("https://mixed.org/ssrf")
                advanceUntilIdle()
                repo.requestPreview("https://mixed.org/404")
                advanceUntilIdle()
                repo.requestPreview("https://mixed.org/ok")
                advanceUntilIdle()

                assertEquals(5, calls.get())
                assertEquals(
                    "https://cdn.mixed.org/ok.jpg",
                    repo.peekThumbnail("https://mixed.org/ok"),
                )
            } finally {
                repoScope.cancel()
            }
        }
}
