package com.grayvines.roche.data

import com.grayvines.roche.core.hasPdfMagicHeader
import com.grayvines.roche.data.feeds.parseOpmlDocument
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.ProblemDetailsException
import com.grayvines.roche.media.MEDIA_TMP_SUFFIX
import com.grayvines.roche.media.MediaStorageLayout
import com.grayvines.roche.media.PdfDocumentStore
import com.grayvines.roche.media.resolveDirectPublicPdfUrl
import com.grayvines.roche.model.FeedType
import java.io.File
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val STATUS_OK = 200
private const val STATUS_BAD_REQUEST = 400
private const val STATUS_NOT_FOUND = 404
private const val STATUS_PAYLOAD_TOO_LARGE = 413
private const val STATUS_UNAVAILABLE = 503
private const val EXPECTED_SIX_OUTLINES = 6
private const val EDGE_TAILNET_HOST = "roche.tail1234.ts.net"
private const val CONTENT_TYPE_PDF = "pdf"
private const val CONTENT_TYPE_PAPER = "paper"
private const val EDGE_YT_CHANNEL_ID = "UC1234567890123456789012"
private const val EDGE_YT_FEED_URL =
    "https://www.youtube.com/feeds/videos.xml?channel_id=$EDGE_YT_CHANNEL_ID"
private const val EDGE_ARTICLE_ONE_URL = "https://articles.example.com/backoff-one"
private const val EDGE_ARTICLE_TWO_URL = "https://articles.example.com/backoff-two"
private const val QUERY_PDF_URL = "https://docs.example.com/paper.pdf?download=1"
private const val BRACKET_QUERY_PDF_URL = "https://docs.example.com/paper.pdf?download=1&tags=[a|b]"
private const val ARXIV_V2_ABS_URL = "https://arxiv.org/abs/2401.12345v2"
private const val ARXIV_V2_PDF_URL = "https://arxiv.org/pdf/2401.12345v2.pdf"
private const val OPENREVIEW_PDF_URL = "https://openreview.net/pdf?id=abc123"
private const val LANDING_PAPER_URL = "https://papers.example.com/abstract/42"
private const val OPML_PREFIX = """<opml version="2.0"><body>"""
private const val OPML_SUFFIX = "</body></opml>"
private const val EXTRACTED_SNIPPET = "Backoff fallback paragraph"
private const val EXTRACTED_ARTICLE_HTML =
    "<!DOCTYPE html><html><head><title>Edge Article</title></head>" +
        "<body><article><h1>Edge Article</h1>" +
        "<p>Backoff fallback paragraph proving direct on-device hydration.</p>" +
        "</article></body></html>"
private val EDGE_PDF_BYTES =
    listOf("%PDF-1.7", "1 0 obj", "<< /Type /Catalog >>", "endobj", "%%EOF")
        .joinToString("\n")
        .toByteArray()

class LocalOpmlAndPdfEdgeCasesTest {
    @TempDir lateinit var tempDir: File

    private var envOrNull: TestRocheEnv? = null
    private val env: TestRocheEnv
        get() = checkNotNull(envOrNull)

    @BeforeEach
    fun setUp() {
        envOrNull = TestRocheEnv(tempDir, "local_opml_pdf_edge_cases.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        envOrNull?.close()
        envOrNull = null
    }

    @Test
    internal fun `importOpml fills blank title when reactivating an archived feed`() = runTest {
        val dao = env.database.dao()
        val blankUrl = "https://blank-archived.example.com/rss.xml"
        val blankFeedId = "feed-archived-blank"
        dao.upsertFeed(
            FeedRow(
                id = blankFeedId,
                title = "",
                url = blankUrl,
                feedType = FeedType.RSS.wireValue,
                isActive = false,
            ),
            markDirty = false,
        )
        val opml =
            OPML_PREFIX + """<outline title="Filled Show" xmlUrl="$blankUrl" />""" + OPML_SUFFIX

        val imported = env.repository.feeds.importOpml(opml).getOrThrow()

        assertEquals(1, imported)
        val reactivated = checkNotNull(dao.getFeedById(blankFeedId))
        assertTrue(reactivated.isActive && reactivated.isLocalDirty)
        assertEquals("Filled Show", reactivated.title)
    }

    @Test
    internal fun `parseOpmlDocument normalizes default ports root slash youtube variants and excludes youtube-nocookie`() {
        val opml =
            """<?xml version="1.0" encoding="UTF-8"?><opml version="2.0"><body>""" +
                """<outline text="HTTPS 443" xmlUrl="https://ports.example.com:443/rss.xml" />""" +
                """<outline text="HTTP 80" xmlUrl="http://ports.example.com:80/atom.xml" />""" +
                """<outline text="Root Slash" xmlUrl="https://root.example.com" />""" +
                """<outline text="YT Music" xmlUrl="https://music.youtube.com/channel/$EDGE_YT_CHANNEL_ID" />""" +
                """<outline text="YT Query" xmlUrl="https://www.youtube.com/watch?channel_id=$EDGE_YT_CHANNEL_ID" />""" +
                """<outline text="NoCookie" xmlUrl="https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ" />""" +
                OPML_SUFFIX

        val outlines = parseOpmlDocument(opml)

        assertEquals(EXPECTED_SIX_OUTLINES, outlines.size)
        assertEquals(
            listOf(
                FeedType.RSS to "https://ports.example.com/rss.xml",
                FeedType.RSS to "http://ports.example.com/atom.xml",
                FeedType.RSS to "https://root.example.com/",
                FeedType.YOUTUBE to EDGE_YT_FEED_URL,
                FeedType.YOUTUBE to EDGE_YT_FEED_URL,
                FeedType.RSS to "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ",
            ),
            outlines.map { outline -> outline.feedType to outline.xmlUrl },
        )
    }

    @Test
    internal fun `importOpml counts duplicate urls within the same document only once`() = runTest {
        val opml =
            OPML_PREFIX +
                """<outline title="First" xmlUrl="https://dup.example.com:443/rss.xml" />""" +
                """<outline title="Second" xmlUrl="https://dup.example.com/rss.xml" />""" +
                """<outline title="Third" xmlUrl="https://DUP.EXAMPLE.COM/rss.xml" />""" +
                OPML_SUFFIX

        val imported = env.repository.feeds.importOpml(opml).getOrThrow()

        assertEquals(1, imported)
        assertEquals(1, env.database.dao().getAllFeeds().size)
    }

    @Test
    internal fun `importOpml propagates server 400 and 413 client errors without falling back locally`() =
        runTest {
            pairSettings(env)
            val opml =
                OPML_PREFIX +
                    """<outline title="Client Error" xmlUrl="https://client-err.example.com/rss.xml"/>""" +
                    OPML_SUFFIX
            for (statusCode in listOf(STATUS_BAD_REQUEST, STATUS_PAYLOAD_TOO_LARGE)) {
                val transport = HttpTransport {
                    HttpResponse(statusCode = statusCode, body = """{"title":"Client Error"}""")
                }
                val repo = pairedRepository(env, transport, vpnActive = true)

                val result = repo.feeds.importOpml(opml)

                assertTrue(result.isFailure)
                val error =
                    assertInstanceOf(ProblemDetailsException::class.java, result.exceptionOrNull())
                assertEquals(statusCode, error.statusCode)
                assertFalse(repo.sync.isServerInBackoff())
                assertTrue(env.database.dao().getAllFeeds().isEmpty())
            }
        }

    @Test
    internal fun `hydrateItemContentIfNeeded trips server backoff on 503 so subsequent hydration skips server`() =
        runTest {
            pairSettings(env)
            val dao = env.database.dao()
            dao.upsertItem(
                testInboxItem("backoff-art-1", EDGE_ARTICLE_ONE_URL, title = "One"),
                false,
            )
            dao.upsertItem(
                testInboxItem("backoff-art-2", EDGE_ARTICLE_TWO_URL, title = "Two"),
                false,
            )
            val requestedUrls = mutableListOf<String>()
            val transport = HttpTransport { req ->
                requestedUrls += req.url
                if (EDGE_TAILNET_HOST in req.url) {
                    HttpResponse(statusCode = STATUS_UNAVAILABLE, body = "{}")
                } else {
                    HttpResponse(statusCode = STATUS_OK, body = EXTRACTED_ARTICLE_HTML)
                }
            }
            val repo = pairedRepository(env, transport, vpnActive = true)

            val first = checkNotNull(repo.inbox.hydrateItemContentIfNeeded("backoff-art-1"))
            assertTrue(first.contentHtml.orEmpty().contains(EXTRACTED_SNIPPET))
            assertTrue(repo.sync.isServerInBackoff())
            assertEquals(1, requestedUrls.count { url -> EDGE_TAILNET_HOST in url })

            requestedUrls.clear()
            val second = checkNotNull(repo.inbox.hydrateItemContentIfNeeded("backoff-art-2"))
            assertTrue(second.contentHtml.orEmpty().contains(EXTRACTED_SNIPPET))
            assertNoTailnetRequests(requestedUrls)
            assertEquals(listOf(EDGE_ARTICLE_TWO_URL), requestedUrls)
        }

    @Test
    internal fun `cacheEntryOffline trips server backoff on IOException and skips cascading media and subsequent server calls`() =
        runTest {
            pairSettings(env)
            val cacheDir = File(tempDir, "backoff_pdf_cache")
            val dao = env.database.dao()
            dao.upsertItem(
                testInboxItem("backoff-pdf-1", QUERY_PDF_URL, CONTENT_TYPE_PDF, "First")
                    .copy(thumbnailMediaId = "thumb-dead-server"),
                markDirty = false,
            )
            dao.upsertItem(
                testInboxItem("backoff-pdf-2", ARXIV_V2_ABS_URL, CONTENT_TYPE_PAPER, "Second"),
                markDirty = false,
            )
            val requestedUrls = mutableListOf<String>()
            val transport = HttpTransport { req ->
                requestedUrls += req.url
                when {
                    EDGE_TAILNET_HOST in req.url -> throw IOException("Simulated tailnet timeout")
                    req.url == QUERY_PDF_URL || req.url == ARXIV_V2_PDF_URL ->
                        HttpResponse(statusCode = STATUS_OK, body = "", bodyBytes = EDGE_PDF_BYTES)
                    else -> HttpResponse(statusCode = STATUS_NOT_FOUND, body = "")
                }
            }
            val repo = pairedRepository(env, transport, cacheDir = cacheDir, vpnActive = true)

            assertTrue(repo.inbox.cacheEntryOffline("backoff-pdf-1"))
            assertTrue(repo.sync.isServerInBackoff())
            assertEquals(1, requestedUrls.count { url -> EDGE_TAILNET_HOST in url })

            requestedUrls.clear()
            assertTrue(repo.inbox.cacheEntryOffline("backoff-pdf-2"))
            assertNoTailnetRequests(requestedUrls)
            assertEquals(listOf(ARXIV_V2_PDF_URL), requestedUrls)
        }

    @Test
    internal fun `cacheEntryOffline skips thumbnail stream when fetchItemMedia returns 503`() =
        runTest {
            pairSettings(env)
            val cacheDir = File(tempDir, "media_503_cache")
            val dao = env.database.dao()
            val skippedThumbId = "thumb-unreachable"
            dao.upsertItem(
                testInboxItem("media-503-pdf", QUERY_PDF_URL, CONTENT_TYPE_PDF, "Media503")
                    .copy(thumbnailMediaId = skippedThumbId),
                markDirty = false,
            )
            val requestedUrls = mutableListOf<String>()
            val transport = HttpTransport { req ->
                requestedUrls += req.url
                when {
                    EDGE_TAILNET_HOST in req.url && req.url.endsWith("/media") ->
                        HttpResponse(statusCode = STATUS_UNAVAILABLE, body = "{}")
                    EDGE_TAILNET_HOST in req.url ->
                        HttpResponse(statusCode = STATUS_NOT_FOUND, body = "{}")
                    req.url == QUERY_PDF_URL ->
                        HttpResponse(statusCode = STATUS_OK, body = "", bodyBytes = EDGE_PDF_BYTES)
                    else -> HttpResponse(statusCode = STATUS_NOT_FOUND, body = "")
                }
            }
            val repo = pairedRepository(env, transport, cacheDir = cacheDir, vpnActive = true)

            assertTrue(repo.inbox.cacheEntryOffline("media-503-pdf"))
            assertTrue(repo.sync.isServerInBackoff())
            assertTrue(requestedUrls.none { url -> skippedThumbId in url })
        }

    @Test
    internal fun `cacheEntryOffline handles versioned arxiv query pdf and openreview slash-pdf path and leaves no temp files`() =
        runTest {
            assertEquals(
                BRACKET_QUERY_PDF_URL,
                resolveDirectPublicPdfUrl(BRACKET_QUERY_PDF_URL, CONTENT_TYPE_PAPER),
            )
            assertEquals(
                OPENREVIEW_PDF_URL,
                resolveDirectPublicPdfUrl(OPENREVIEW_PDF_URL, CONTENT_TYPE_PAPER),
            )
            val cacheDir = File(tempDir, "direct_pdf_edge_cache")
            val dao = env.database.dao()
            val items =
                listOf(
                    testInboxItem("edge-arxiv-v2", ARXIV_V2_ABS_URL, CONTENT_TYPE_PAPER, "V2"),
                    testInboxItem("edge-query-pdf", QUERY_PDF_URL, CONTENT_TYPE_PAPER, "Query"),
                    testInboxItem("edge-openreview", OPENREVIEW_PDF_URL, CONTENT_TYPE_PAPER, "OR"),
                )
            items.forEach { item -> dao.upsertItem(item, markDirty = false) }
            val allowedUrls = setOf(ARXIV_V2_PDF_URL, QUERY_PDF_URL, OPENREVIEW_PDF_URL)
            val transport = HttpTransport { req ->
                if (req.url in allowedUrls) {
                    HttpResponse(statusCode = STATUS_OK, body = "", bodyBytes = EDGE_PDF_BYTES)
                } else {
                    HttpResponse(statusCode = STATUS_NOT_FOUND, body = "")
                }
            }
            val repo = mockRepository(env.database, env.settings, transport, cacheDir)
            val pdfStore = PdfDocumentStore(cacheDir)
            val layout = MediaStorageLayout(cacheDir)

            for (item in items) {
                assertTrue(repo.inbox.cacheEntryOffline(item.id))
                val cached = checkNotNull(pdfStore.findCachedPdf(item.id))
                assertTrue(hasPdfMagicHeader(cached.file.readBytes()))
                val itemFiles = layout.itemDir(item.id)?.listFiles().orEmpty()
                assertTrue(itemFiles.none { f -> f.name.endsWith(MEDIA_TMP_SUFFIX) })
            }
        }

    @Test
    internal fun `cacheEntryOffline skips non-arxiv paper html landing page without fetching html`() =
        runTest {
            assertNull(resolveDirectPublicPdfUrl(LANDING_PAPER_URL, CONTENT_TYPE_PAPER))
            val cacheDir = File(tempDir, "paper_landing_cache")
            val dao = env.database.dao()
            val landingId = "paper-landing"
            dao.upsertItem(
                testInboxItem(landingId, LANDING_PAPER_URL, CONTENT_TYPE_PAPER, "Landing"),
                markDirty = false,
            )
            val requestedUrls = mutableListOf<String>()
            val transport = HttpTransport { req ->
                requestedUrls += req.url
                HttpResponse(statusCode = STATUS_OK, body = EXTRACTED_ARTICLE_HTML)
            }
            val repo = mockRepository(env.database, env.settings, transport, cacheDir)

            assertFalse(repo.inbox.cacheEntryOffline(landingId))
            assertTrue(requestedUrls.isEmpty())
            assertFalse(dao.getItemStateById(landingId)?.isCachedOffline == true)
        }

    @Test
    internal fun `hydrateItemContentIfNeeded and cacheEntryOffline reject private tailnet and localpdf urls without network calls`() =
        runTest {
            val cacheDir = File(tempDir, "ssrf_reject_cache")
            val dao = env.database.dao()
            val articleItems =
                listOf(
                    testInboxItem("ssrf-art-lo", "http://127.0.0.1/internal", title = "Lo"),
                    testInboxItem("ssrf-art-lan", "http://192.168.1.10/router", title = "Lan"),
                    testInboxItem("ssrf-art-ts", "https://$EDGE_TAILNET_HOST/doc", title = "Ts"),
                    testInboxItem("ssrf-art-pdf", "localpdf://imported-article", title = "Loc"),
                )
            val pdfItems =
                listOf(
                    testInboxItem("ssrf-pdf-lo", "http://127.0.0.1/s.pdf", CONTENT_TYPE_PDF),
                    testInboxItem("ssrf-pdf-lan", "http://10.0.0.5/l.pdf", CONTENT_TYPE_PDF),
                    testInboxItem(
                        "ssrf-pdf-ts",
                        "https://$EDGE_TAILNET_HOST/i.pdf",
                        CONTENT_TYPE_PDF,
                    ),
                    testInboxItem("ssrf-pdf-loc", "localpdf://imported-doc", CONTENT_TYPE_PDF),
                )
            (articleItems + pdfItems).forEach { item -> dao.upsertItem(item, markDirty = false) }
            val requestedUrls = mutableListOf<String>()
            val transport = HttpTransport { req ->
                requestedUrls += req.url
                HttpResponse(statusCode = STATUS_OK, body = "", bodyBytes = EDGE_PDF_BYTES)
            }
            val repo = mockRepository(env.database, env.settings, transport, cacheDir)

            for (item in articleItems) {
                assertNull(checkNotNull(repo.inbox.hydrateItemContentIfNeeded(item.id)).contentHtml)
            }
            for (item in pdfItems) {
                assertFalse(repo.inbox.cacheEntryOffline(item.id))
                assertFalse(dao.getItemStateById(item.id)?.isCachedOffline == true)
            }
            assertTrue(requestedUrls.isEmpty())
        }
}
