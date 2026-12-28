package com.grayvines.roche.data

import coil3.disk.DiskCache
import com.grayvines.roche.core.TOMBSTONE_ENTITY_FEED
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.feedNaturalKey
import com.grayvines.roche.core.hasPdfMagicHeader
import com.grayvines.roche.data.feeds.buildLocalOpmlXml
import com.grayvines.roche.data.feeds.parseOpmlDocument
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.ProblemDetailsException
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.remote.VpnTransportCheck
import com.grayvines.roche.data.sync.NetworkTierProvider
import com.grayvines.roche.media.MediaStorageLayout
import com.grayvines.roche.media.PdfDocumentStore
import com.grayvines.roche.media.RocheImageModel
import com.grayvines.roche.media.RocheImageSourcePipeline
import com.grayvines.roche.media.ServerMediaUnavailableException
import com.grayvines.roche.model.FeedType
import java.io.File
import java.io.IOException
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toOkioPath
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val HTTP_OK = 200
private const val OPML_HTTP_UNAUTHORIZED = 401
private const val HTTP_NOT_FOUND = 404
private const val OPML_HTTP_SERVICE_UNAVAILABLE = 503
private const val EXPECTED_THREE = 3
private const val EXPECTED_SIX = 6
private const val TAILNET_HOST = "roche.tail1234.ts.net"
private const val TAILNET_SERVER_URL = "https://$TAILNET_HOST"
private const val TEST_BEARER_TOKEN = "test-bearer-token"
private const val TEST_TIMESTAMP = "2026-06-01T12:00:00Z"
private const val ARTICLE_URL_ONE = "https://articles.example.com/deep-dive"
private const val ARTICLE_URL_TWO = "https://articles.example.com/curated-essay"
private const val DIRECT_PDF_URL = "https://docs.example.com/specification.pdf"
private const val ARXIV_ABS_URL = "https://arxiv.org/abs/2401.12345"
private const val ARXIV_PDF_URL = "https://arxiv.org/pdf/2401.12345.pdf"
private const val PAYWALL_PDF_URL = "https://docs.example.com/paywalled.pdf"
private const val YT_CHANNEL_ID = "UC1234567890123456789012"
private const val YT_PLAYLIST_ID = "PLtestPlaylist12345"
private const val SAMPLE_FEED_URL = "https://fresh.example.com/rss.xml"
private const val EXPECTED_PARAGRAPH_SNIPPET = "First clean paragraph"
private const val EXPECTED_AUTHOR = "Ada Lovelace"
private const val SAMPLE_ARTICLE_HTML =
    """<!DOCTYPE html>
<html>
  <head>
    <title>Extracted Headline</title>
    <meta name="description" content="Extracted article summary" />
    <meta name="author" content="Ada Lovelace" />
    <meta property="og:image" content="https://cdn.example.com/hero.jpg" />
  </head>
  <body>
    <nav>Site Navigation Chrome</nav>
    <article>
      <h1>Extracted Headline</h1>
      <script>alert('xss')</script>
      <p>First clean paragraph of extracted reader prose.</p>
      <p>Second clean paragraph verifying on-device hydration output.</p>
    </article>
  </body>
</html>"""
private const val SAMPLE_PAYWALL_HTML =
    "<!DOCTYPE html><html><body><h1>Sign in to view document</h1></body></html>"
private val VALID_PDF_BYTES =
    listOf("%PDF-1.7", "1 0 obj", "<< /Type /Catalog >>", "endobj", "%%EOF")
        .joinToString("\n")
        .toByteArray()
private val FAKE_IMAGE_BYTES = byteArrayOf(1, 2, 3, 4)

class LocalOpmlImportAndHydrationTest {
    @TempDir lateinit var tempDir: File

    private var envOrNull: TestRocheEnv? = null
    private val env: TestRocheEnv
        get() = checkNotNull(envOrNull)

    @BeforeEach
    fun setUp() {
        envOrNull = TestRocheEnv(tempDir, "local_opml_hydration.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        envOrNull?.close()
        envOrNull = null
    }

    @Test
    internal fun `parseOpmlDocument handles comments entities nested folders and fake xmlUrl in text`() {
        val opml =
            """<?xml version="1.0" encoding="UTF-8"?><opml version="2.0"><body>""" +
                """<!-- <outline text="Commented" xmlUrl="https://commented.example.com/rss.xml" /> -->""" +
                """<outlineGroup text="Engineering"><outline text="Nested Folder">""" +
                """<outline title="Q&amp;A &#38; News &#x26; More" xmlUrl="https://feeds.example.com/rss?a=1&amp;b=2" />""" +
                """</outline></outlineGroup>""" +
                """<outline text="Note xmlUrl='https://spoof.example.com/rss.xml'" />""" +
                """<outline text="Mentions xmlUrl='https://spoof.example.com/fake.xml'" xmlUrl="https://real.example.com/atom.xml" />""" +
                """</body></opml>"""

        val outlines = parseOpmlDocument(opml)

        assertEquals(2, outlines.size)
        assertEquals("Q&A & News & More", outlines[0].title)
        assertEquals("https://feeds.example.com/rss?a=1&b=2", outlines[0].xmlUrl)
        assertEquals(FeedType.RSS, outlines[0].feedType)
        assertEquals("https://real.example.com/atom.xml", outlines[1].xmlUrl)
        assertEquals("Mentions xmlUrl='https://spoof.example.com/fake.xml'", outlines[1].title)
    }

    @Test
    internal fun `parseOpmlDocument normalizes arxiv youtube podcasts and rejects non-public urls`() {
        val opml =
            """
                <?xml version="1.0" encoding="UTF-8"?>
                <opml version="2.0">
                  <body>
                    <outline text="Single Abs" xmlUrl="$ARXIV_ABS_URL" />
                    <outline text="Single Pdf" xmlUrl="$ARXIV_PDF_URL" />
                    <outline text="arXiv CS AI" xmlUrl="https://rss.arxiv.org/rss/cs.AI" />
                    <outline text="YT Channel" xmlUrl="https://www.youtube.com/channel/$YT_CHANNEL_ID" />
                    <outline text="YT Playlist" xmlUrl="https://www.youtube.com/playlist?list=$YT_PLAYLIST_ID" />
                    <outline text="Pod A" rocheFeedType="podcast" xmlUrl="https://pod-a.example.com/feed.xml" />
                    <outline text="Pod B" type="podcast" xmlUrl="https://pod-b.example.com/feed.xml" />
                    <outline text="Pod C" feedType="podcast" xmlUrl="https://pod-c.example.com/feed.xml" />
                    <outline text="Loopback" xmlUrl="http://127.0.0.1/rss" />
                    <outline text="LAN" xmlUrl="http://192.168.1.5/rss" />
                    <outline text="FTP" xmlUrl="ftp://example.com/rss" />
                  </body>
                </opml>
            """
                .trimIndent()

        val outlines = parseOpmlDocument(opml)

        assertEquals(EXPECTED_SIX, outlines.size)
        assertEquals(FeedType.ARXIV, outlines[0].feedType)
        assertEquals("https://rss.arxiv.org/rss/cs.AI", outlines[0].xmlUrl)
        assertEquals(FeedType.YOUTUBE, outlines[1].feedType)
        assertEquals(
            "https://www.youtube.com/feeds/videos.xml?channel_id=$YT_CHANNEL_ID",
            outlines[1].xmlUrl,
        )
        assertEquals(FeedType.YOUTUBE, outlines[2].feedType)
        assertEquals(
            "https://www.youtube.com/feeds/videos.xml?playlist_id=$YT_PLAYLIST_ID",
            outlines[2].xmlUrl,
        )
        val podcasts = outlines.drop(EXPECTED_THREE)
        assertTrue(podcasts.all { outline -> outline.feedType == FeedType.PODCAST })
        assertEquals(
            listOf(
                "https://pod-a.example.com/feed.xml",
                "https://pod-b.example.com/feed.xml",
                "https://pod-c.example.com/feed.xml",
            ),
            podcasts.map { outline -> outline.xmlUrl },
        )
    }

    @Test
    internal fun `buildLocalOpmlXml roundtrips rss and podcast feeds through parseOpmlDocument`() {
        val feeds =
            listOf(
                FeedRow(
                    id = "f-rss",
                    title = "Systems & \"Comp\" Weekly",
                    url = "https://blog.example.com/feed?fmt=rss&v=2",
                    siteUrl = "https://blog.example.com",
                    feedType = FeedType.RSS.wireValue,
                ),
                FeedRow(
                    id = "f-pod",
                    title = "Deep Signal's Podcast",
                    url = "https://audio.example.com/episodes.xml",
                    feedType = FeedType.PODCAST.wireValue,
                ),
            )

        val reparsed = parseOpmlDocument(buildLocalOpmlXml(feeds))

        assertEquals(2, reparsed.size)
        assertEquals(FeedType.RSS, reparsed[0].feedType)
        assertEquals("Systems & \"Comp\" Weekly", reparsed[0].title)
        assertEquals("https://blog.example.com/feed?fmt=rss&v=2", reparsed[0].xmlUrl)
        assertEquals(FeedType.PODCAST, reparsed[1].feedType)
        assertEquals("Deep Signal's Podcast", reparsed[1].title)
        assertEquals("https://audio.example.com/episodes.xml", reparsed[1].xmlUrl)
    }

    @Test
    internal fun `importOpml works standalone clearing tombstones skipping active duplicates and reactivating archived feeds`() =
        runTest {
            val dao = env.database.dao()
            val activeUrl = "https://active.example.com/rss.xml"
            val archivedUrl = "https://archived.example.com/show.xml"
            val archivedFeedId = "feed-archived"
            val freshDetId = deterministicFeedId(canonicalizeSyncUrl(SAMPLE_FEED_URL))
            dao.upsertFeed(
                FeedRow(id = "feed-active", title = "Keep Title", url = activeUrl, isActive = true),
                markDirty = false,
            )
            dao.upsertFeed(
                FeedRow(
                    id = archivedFeedId,
                    title = "Old Show",
                    url = archivedUrl,
                    feedType = FeedType.RSS.wireValue,
                    isActive = false,
                ),
                markDirty = false,
            )
            dao.upsertTombstone(
                TombstoneEntity(
                    TOMBSTONE_ENTITY_FEED,
                    feedNaturalKey(SAMPLE_FEED_URL),
                    TEST_TIMESTAMP,
                )
            )
            dao.upsertTombstone(TombstoneEntity(TOMBSTONE_ENTITY_FEED, freshDetId, TEST_TIMESTAMP))
            dao.upsertTombstone(
                TombstoneEntity(TOMBSTONE_ENTITY_FEED, archivedFeedId, TEST_TIMESTAMP)
            )
            val opml =
                """
                    <opml version="2.0"><body>
                      <outline title="Duplicate Ignored" xmlUrl="$activeUrl" />
                      <outline title="Renamed Show" rocheFeedType="podcast" xmlUrl="$archivedUrl" />
                      <outline title="Fresh Feed" xmlUrl="$SAMPLE_FEED_URL" />
                    </body></opml>
                """
                    .trimIndent()

            val imported = env.repository.feeds.importOpml(opml).getOrThrow()

            assertEquals(2, imported)
            assertEquals(EXPECTED_THREE, dao.getAllFeeds().size)
            val fresh = checkNotNull(dao.getFeedById(freshDetId))
            assertTrue(fresh.isActive && fresh.isLocalDirty)
            assertNull(dao.getTombstone(TOMBSTONE_ENTITY_FEED, feedNaturalKey(SAMPLE_FEED_URL)))
            assertNull(dao.getTombstone(TOMBSTONE_ENTITY_FEED, freshDetId))
            assertEquals("Keep Title", dao.getFeedById("feed-active")?.title)
            val reactivated = checkNotNull(dao.getFeedById(archivedFeedId))
            assertTrue(reactivated.isActive && reactivated.isLocalDirty)
            assertEquals("Old Show", reactivated.title)
            assertEquals(FeedType.PODCAST.wireValue, reactivated.feedType)
            assertNull(dao.getTombstone(TOMBSTONE_ENTITY_FEED, archivedFeedId))
        }

    @Test
    internal fun `importOpml falls back locally on server 503 and IOException`() = runTest {
        pairSettings(env)
        var shouldThrowIo = false
        val serverAttempts = mutableListOf<String>()
        val transport = HttpTransport { req ->
            serverAttempts += req.url
            if (shouldThrowIo) {
                throw IOException("Simulated connection refused")
            }
            HttpResponse(
                statusCode = OPML_HTTP_SERVICE_UNAVAILABLE,
                body = """{"title":"Unavailable"}""",
            )
        }
        val repo = pairedRepository(env, transport, vpnActive = true)
        val firstUrl = "https://fallback-503.example.com/rss.xml"
        val secondUrl = "https://fallback-io.example.com/rss.xml"

        val count503 =
            repo.feeds
                .importOpml("""<opml><body><outline title="A" xmlUrl="$firstUrl"/></body></opml>""")
                .getOrThrow()
        repo.sync.resetServerBackoff()
        shouldThrowIo = true
        val countIo =
            repo.feeds
                .importOpml(
                    """<opml><body><outline title="B" xmlUrl="$secondUrl"/></body></opml>"""
                )
                .getOrThrow()

        assertEquals(1, count503)
        assertEquals(1, countIo)
        assertEquals(2, serverAttempts.size)
        val dao = env.database.dao()
        val feedsByUrl = dao.getAllFeeds().associateBy { it.url.lowercase() }
        assertTrue(checkNotNull(feedsByUrl[firstUrl.lowercase()]).isLocalDirty)
        assertTrue(checkNotNull(feedsByUrl[secondUrl.lowercase()]).isLocalDirty)
    }

    @Test
    internal fun `importOpml falls back locally with zero tailnet requests when vpn is inactive`() =
        runTest {
            pairSettings(env)
            val requestedUrls = mutableListOf<String>()
            val transport = HttpTransport { req ->
                requestedUrls += req.url
                HttpResponse(statusCode = HTTP_OK, body = """{"imported":99}""")
            }
            val repo = pairedRepository(env, transport, vpnActive = false)
            val opml =
                """<opml><body><outline title="VPN Off Feed" xmlUrl="$SAMPLE_FEED_URL"/></body></opml>"""

            val imported = repo.feeds.importOpml(opml).getOrThrow()

            assertEquals(1, imported)
            assertTrue(requestedUrls.isEmpty())
            assertNoTailnetRequests(requestedUrls)
            val inserted =
                checkNotNull(
                    env.database.dao().getAllFeeds().firstOrNull {
                        it.url.equals(SAMPLE_FEED_URL, ignoreCase = true)
                    }
                )
            assertTrue(inserted.isLocalDirty)
        }

    @Test
    internal fun `importOpml propagates 401 auth errors without masking them`() = runTest {
        pairSettings(env)
        val transport = HttpTransport {
            HttpResponse(statusCode = OPML_HTTP_UNAUTHORIZED, body = """{"title":"Unauthorized"}""")
        }
        val repo = pairedRepository(env, transport, vpnActive = true)
        val opml =
            """<opml><body><outline title="Auth Fail" xmlUrl="$SAMPLE_FEED_URL"/></body></opml>"""

        val result = repo.feeds.importOpml(opml)

        assertTrue(result.isFailure)
        val error = assertInstanceOf(ProblemDetailsException::class.java, result.exceptionOrNull())
        assertEquals(OPML_HTTP_UNAUTHORIZED, error.statusCode)
        assertTrue(env.database.dao().getAllFeeds().isEmpty())
    }

    @Test
    internal fun `hydrateItemContentIfNeeded extracts article html on device without marking dirty and preserves existing metadata`() =
        runTest {
            val dao = env.database.dao()
            val freshId = "art-fresh"
            val preserveId = "art-preserve"
            dao.upsertItem(
                testInboxItem(id = freshId, url = ARTICLE_URL_ONE, title = ""),
                markDirty = false,
            )
            dao.upsertItem(
                testInboxItem(
                    id = preserveId,
                    url = ARTICLE_URL_TWO,
                    title = "Curated Title",
                    summary = "Curated Summary",
                ),
                markDirty = false,
            )
            val transport = HttpTransport { req ->
                if (req.url == ARTICLE_URL_ONE || req.url == ARTICLE_URL_TWO) {
                    HttpResponse(statusCode = HTTP_OK, body = SAMPLE_ARTICLE_HTML)
                } else {
                    HttpResponse(statusCode = HTTP_NOT_FOUND, body = "")
                }
            }
            val repo = mockRepository(env.database, env.settings, transport)

            val freshContent = checkNotNull(repo.inbox.hydrateItemContentIfNeeded(freshId))
            val preservedContent = checkNotNull(repo.inbox.hydrateItemContentIfNeeded(preserveId))

            assertTrue(freshContent.contentHtml.orEmpty().contains(EXPECTED_PARAGRAPH_SNIPPET))
            assertFalse(freshContent.contentHtml.orEmpty().contains("<script"))
            assertTrue(freshContent.contentText.orEmpty().contains("Second clean paragraph"))
            val freshRow = checkNotNull(dao.getItemById(freshId))
            assertEquals("Extracted Headline", freshRow.title)
            assertEquals("Extracted article summary", freshRow.summary)
            assertEquals(EXPECTED_AUTHOR, freshRow.author)
            assertEquals("https://cdn.example.com/hero.jpg", freshRow.thumbnailUrl)
            assertFalse(checkNotNull(dao.getEntryById(freshId)).isLocalDirty)

            assertTrue(preservedContent.contentHtml.orEmpty().contains(EXPECTED_PARAGRAPH_SNIPPET))
            val preservedRow = checkNotNull(dao.getItemById(preserveId))
            assertEquals("Curated Title", preservedRow.title)
            assertEquals("Curated Summary", preservedRow.summary)
            assertEquals(EXPECTED_AUTHOR, preservedRow.author)
            assertFalse(checkNotNull(dao.getEntryById(preserveId)).isLocalDirty)
        }

    @Test
    internal fun `hydrateItemContentIfNeeded falls back on device when server fails or vpn is inactive`() =
        runTest {
            pairSettings(env)
            val dao = env.database.dao()
            val ioItemId = "hyd-io"
            dao.upsertItem(
                testInboxItem(id = "hyd-503", url = ARTICLE_URL_ONE, title = "A"),
                markDirty = false,
            )
            dao.upsertItem(
                testInboxItem(id = ioItemId, url = ARTICLE_URL_TWO, title = "B"),
                markDirty = false,
            )
            dao.upsertItem(
                testInboxItem(id = "hyd-vpn-off", url = ARTICLE_URL_ONE, title = "C"),
                markDirty = false,
            )
            val requestedUrls = mutableListOf<String>()
            val transport = HttpTransport { req ->
                requestedUrls += req.url
                when {
                    req.url.contains(ioItemId) -> throw IOException("Server socket closed")
                    req.url.contains(TAILNET_HOST) ->
                        HttpResponse(statusCode = OPML_HTTP_SERVICE_UNAVAILABLE, body = "{}")
                    else -> HttpResponse(statusCode = HTTP_OK, body = SAMPLE_ARTICLE_HTML)
                }
            }
            val vpnOnRepo = pairedRepository(env, transport, vpnActive = true)
            val res503 = checkNotNull(vpnOnRepo.inbox.hydrateItemContentIfNeeded("hyd-503"))
            vpnOnRepo.sync.resetServerBackoff()
            val resIo = checkNotNull(vpnOnRepo.inbox.hydrateItemContentIfNeeded(ioItemId))
            assertTrue(res503.contentHtml.orEmpty().contains(EXPECTED_PARAGRAPH_SNIPPET))
            assertTrue(resIo.contentHtml.orEmpty().contains(EXPECTED_PARAGRAPH_SNIPPET))

            requestedUrls.clear()
            val vpnOffRepo = pairedRepository(env, transport, vpnActive = false)
            val resVpnOff = checkNotNull(vpnOffRepo.inbox.hydrateItemContentIfNeeded("hyd-vpn-off"))
            assertTrue(resVpnOff.contentHtml.orEmpty().contains(EXPECTED_PARAGRAPH_SNIPPET))
            assertNoTailnetRequests(requestedUrls)
            assertEquals(listOf(ARTICLE_URL_ONE), requestedUrls)
        }

    @Test
    internal fun `hydrateItemContentIfNeeded skips non-article media types youtube and local pdfs`() =
        runTest {
            val dao = env.database.dao()
            val skippedItems =
                listOf(
                    testInboxItem("skip-vid", "https://media.example.com/watch/1", "video", "V"),
                    testInboxItem("skip-aud", "https://media.example.com/track/1", "audio", "A"),
                    testInboxItem("skip-pod", "https://media.example.com/ep/1", "podcast", "P"),
                    testInboxItem("skip-pdf", "https://docs.example.com/report", "pdf", "D"),
                    testInboxItem(
                        "skip-paper",
                        "https://dl.acm.org/doi/10.1145/12345",
                        "paper",
                        "Paper",
                    ),
                    testInboxItem(
                        id = "skip-yt",
                        url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                        title = "YT",
                    ),
                    testInboxItem(
                        id = "skip-local",
                        url = "localpdf://imported-doc-1",
                        title = "Local",
                    ),
                )
            for (item in skippedItems) {
                dao.upsertItem(item, markDirty = false)
            }
            val requestedUrls = mutableListOf<String>()
            val transport = HttpTransport { req ->
                requestedUrls += req.url
                HttpResponse(statusCode = HTTP_OK, body = SAMPLE_ARTICLE_HTML)
            }
            val repo = mockRepository(env.database, env.settings, transport)

            for (item in skippedItems) {
                val content = checkNotNull(repo.inbox.hydrateItemContentIfNeeded(item.id))
                assertNull(content.contentHtml)
            }

            assertTrue(requestedUrls.isEmpty())
        }

    @Test
    internal fun `cacheEntryOffline caches direct pdf and arxiv paper on device when unpaired server unreachable or vpn inactive`() =
        runTest {
            val cacheDir = File(tempDir, "pdf_fallback_cache")
            val dao = env.database.dao()
            val pdfId = "doc-pdf"
            val serverDownPdfId = "doc-pdf-503"
            val arxivId = "doc-arxiv"
            dao.upsertItem(
                testInboxItem(pdfId, DIRECT_PDF_URL, "pdf", "Spec PDF"),
                markDirty = false,
            )
            dao.upsertItem(
                testInboxItem(serverDownPdfId, DIRECT_PDF_URL, "pdf", "Fallback PDF"),
                markDirty = false,
            )
            dao.upsertItem(
                testInboxItem(arxivId, ARXIV_ABS_URL, "paper", "arXiv"),
                markDirty = false,
            )
            val requestedUrls = mutableListOf<String>()
            val transport = HttpTransport { req ->
                requestedUrls += req.url
                when {
                    req.url.contains(TAILNET_HOST) ->
                        HttpResponse(statusCode = OPML_HTTP_SERVICE_UNAVAILABLE, body = "{}")
                    req.url == DIRECT_PDF_URL || req.url == ARXIV_PDF_URL ->
                        HttpResponse(statusCode = HTTP_OK, body = "", bodyBytes = VALID_PDF_BYTES)
                    else -> HttpResponse(statusCode = HTTP_NOT_FOUND, body = "")
                }
            }
            val unpairedRepo = mockRepository(env.database, env.settings, transport, cacheDir)
            assertTrue(unpairedRepo.inbox.cacheEntryOffline(pdfId))

            pairSettings(env)
            val serverDownRepo =
                pairedRepository(env, transport, cacheDir = cacheDir, vpnActive = true)
            assertTrue(serverDownRepo.inbox.cacheEntryOffline(serverDownPdfId))

            requestedUrls.clear()
            val vpnOffRepo =
                pairedRepository(env, transport, cacheDir = cacheDir, vpnActive = false)
            assertTrue(vpnOffRepo.inbox.cacheEntryOffline(arxivId))

            assertNoTailnetRequests(requestedUrls)
            assertEquals(listOf(ARXIV_PDF_URL), requestedUrls)
            val pdfStore = PdfDocumentStore(cacheDir)
            for (id in listOf(pdfId, serverDownPdfId, arxivId)) {
                assertTrue(dao.getItemStateById(id)?.isCachedOffline == true)
                val cached = checkNotNull(pdfStore.findCachedPdf(id))
                assertTrue(hasPdfMagicHeader(cached.file.readBytes()))
            }
        }

    @Test
    internal fun `cacheEntryOffline rejects non-pdf html payload and cleans up cache files`() =
        runTest {
            val cacheDir = File(tempDir, "pdf_reject_cache")
            val dao = env.database.dao()
            val paywallId = "doc-paywall"
            dao.upsertItem(
                testInboxItem(paywallId, PAYWALL_PDF_URL, "pdf", "Paywalled PDF"),
                markDirty = false,
            )
            val transport = HttpTransport { req ->
                if (req.url == PAYWALL_PDF_URL) {
                    HttpResponse(
                        statusCode = HTTP_OK,
                        body = SAMPLE_PAYWALL_HTML,
                        bodyBytes = SAMPLE_PAYWALL_HTML.toByteArray(),
                    )
                } else {
                    HttpResponse(statusCode = HTTP_NOT_FOUND, body = "")
                }
            }
            val repo = mockRepository(env.database, env.settings, transport, cacheDir)

            val cached = repo.inbox.cacheEntryOffline(paywallId)

            assertFalse(cached)
            assertFalse(dao.getItemStateById(paywallId)?.isCachedOffline == true)
            assertNull(PdfDocumentStore(cacheDir).findCachedPdf(paywallId))
            val itemDir = MediaStorageLayout(cacheDir).itemDir(paywallId)
            assertTrue(itemDir == null || !itemDir.exists())
        }

    @Test
    internal fun `RocheImageSourcePipeline skips server media requests when isServerReachable returns false`() =
        runTest {
            pairSettings(env)
            var reachable = false
            val requestedUrls = mutableListOf<String>()
            val transport = HttpTransport { req ->
                requestedUrls += req.url
                HttpResponse(statusCode = HTTP_OK, body = "", bodyBytes = FAKE_IMAGE_BYTES)
            }
            val serverApi = tailnetServerApi(transport)
            val pipeline =
                RocheImageSourcePipeline(
                    mediaStorageLayout = MediaStorageLayout(null),
                    serverApi = serverApi,
                    settings = env.settings,
                    isServerReachable = { reachable },
                )
            val diskCache =
                DiskCache.Builder()
                    .directory(File(tempDir, "coil_unreachable_cache").toOkioPath())
                    .maxSizeBytes(1024L * 1024L)
                    .build()
            try {
                val memModel = RocheImageModel.ServerMediaImage("media-thumb-mem")
                val diskModel = RocheImageModel.ServerMediaImage("media-thumb-disk")

                val memErr = runCatching {
                    pipeline.fetchServerMedia(memModel, diskCache = null)
                }
                    .exceptionOrNull()
                val diskErr = runCatching {
                    pipeline.fetchServerMedia(diskModel, diskCache = diskCache)
                }
                    .exceptionOrNull()
                assertInstanceOf(ServerMediaUnavailableException::class.java, memErr)
                assertInstanceOf(ServerMediaUnavailableException::class.java, diskErr)
                pipeline.recordOutcome(memModel, false, memErr) { null }
                pipeline.recordOutcome(diskModel, false, diskErr) { diskCache }
                assertTrue(requestedUrls.isEmpty())

                // Reachability returning true must succeed immediately with zero cooldown penalty
                reachable = true
                pipeline.fetchServerMedia(memModel, diskCache = null).source.close()
                pipeline.fetchServerMedia(diskModel, diskCache = diskCache).source.close()
                assertEquals(
                    listOf(
                        "$TAILNET_SERVER_URL/api/v1/media/media-thumb-mem",
                        "$TAILNET_SERVER_URL/api/v1/media/media-thumb-disk",
                    ),
                    requestedUrls,
                )
            } finally {
                diskCache.shutdown()
            }
        }
}

private fun vpnOffNetworkTierProvider(): NetworkTierProvider =
    object : NetworkTierProvider {
        override fun currentNetworkTier(): NetworkTier = NetworkTier.WIFI

        override fun isVpnTransportActive(): Boolean = false
    }

internal fun pairedRepository(
    env: TestRocheEnv,
    transport: HttpTransport,
    cacheDir: File? = null,
    vpnActive: Boolean = true,
): RocheRepository =
    RocheRepository.create(
        database = env.database,
        serverApi =
            RocheServerApi(vpnCheck = VpnTransportCheck { vpnActive }, transport = transport),
        publicWebFetcher = PublicWebFetcher(transport),
        settings = env.settings,
        cacheDir = cacheDir,
        networkTierProvider =
            if (vpnActive) tailnetNetworkTierProvider() else vpnOffNetworkTierProvider(),
    )

internal suspend fun pairSettings(env: TestRocheEnv) {
    env.settings.update { current ->
        current.copy(serverUrl = TAILNET_SERVER_URL, bearerToken = TEST_BEARER_TOKEN)
    }
}

internal fun testInboxItem(
    id: String,
    url: String,
    contentType: String = "article",
    title: String = "",
    summary: String? = null,
): InboxItemRow =
    InboxItemRow(
        id = id,
        feedId = null,
        feedTitle = "Test Feed",
        title = title,
        url = url,
        author = null,
        summary = summary,
        contentText = null,
        contentHtml = null,
        contentType = contentType,
        status = "unread",
        isFavorite = false,
        isCachedOffline = false,
        publishedAt = TEST_TIMESTAMP,
        createdAt = TEST_TIMESTAMP,
        readProgress = 0.0,
        thumbnailMediaId = null,
        duration = null,
    )

internal fun assertNoTailnetRequests(urls: List<String>) {
    assertTrue(urls.none { url -> TAILNET_HOST in url })
}
