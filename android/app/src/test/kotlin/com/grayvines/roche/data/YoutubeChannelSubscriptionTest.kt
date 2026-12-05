@file:Suppress("StringLiteralDuplication", "MagicNumber")

package com.grayvines.roche.data

import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.canonicalizeUrlMatchKey
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.isBareYoutubeHandle
import com.grayvines.roche.core.isLikelyFeedUrl
import com.grayvines.roche.core.isYoutubeChannelId
import com.grayvines.roche.core.isYoutubeUrl
import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.feeds.discoverFeedFromUrl
import com.grayvines.roche.data.feeds.enrichWantToReadItemOnDevice
import com.grayvines.roche.data.feeds.extractFeedCandidatesFromHtml
import com.grayvines.roche.data.feeds.extractVideoDurationLabel
import com.grayvines.roche.data.feeds.formatPlainDescToHtml
import com.grayvines.roche.data.feeds.normalizeUserSubmittedUrl
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.remote.YOUTUBE_CONSENT_COOKIE
import com.grayvines.roche.data.sync.PeerSyncRequestConfig
import com.grayvines.roche.data.sync.buildPeerSyncRequest
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.model.FeedType
import java.io.File
import kotlinx.coroutines.test.runTest
import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class YoutubeChannelSubscriptionTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `YouTube URL helpers support live URLs, handles, channel IDs, nocookie, and feed detection`() {
        assertEquals(
            "dQw4w9WgXcQ",
            extractYoutubeVideoId("https://www.youtube.com/live/dQw4w9WgXcQ"),
        )
        assertEquals(
            "dQw4w9WgXcQ",
            extractYoutubeVideoId("https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"),
        )
        assertEquals(
            "https://youtube.com/watch?v=dQw4w9WgXcQ",
            canonicalizeUrlMatchKey("https://www.youtube.com/live/dQw4w9WgXcQ?si=track"),
        )
        assertEquals(
            "https://youtube.com/watch?v=dQw4w9WgXcQ",
            canonicalizeUrlMatchKey("https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"),
        )
        assertTrue(isYoutubeUrl("https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"))
        assertTrue(isBareYoutubeHandle("@Veritasium"))
        assertFalse(isBareYoutubeHandle("user@example.com"))
        assertFalse(isBareYoutubeHandle("@"))
        assertTrue(isYoutubeChannelId(CHAN_MAIN))
        assertFalse(isYoutubeChannelId("UCshort"))

        assertTrue(isLikelyFeedUrl("@Veritasium"))
        assertTrue(isLikelyFeedUrl(CHAN_MAIN))
        assertTrue(isLikelyFeedUrl("https://www.youtube.com/@Veritasium"))
        assertTrue(isLikelyFeedUrl("https://www.youtube.com/c/Veritasium"))
        assertTrue(isLikelyFeedUrl("https://www.youtube.com/user/1veritasium"))
        assertTrue(isLikelyFeedUrl("https://www.youtube.com/channel/$CHAN_MAIN"))
        assertFalse(isLikelyFeedUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertFalse(isLikelyFeedUrl("https://www.youtube.com/shorts/dQw4w9WgXcQ"))
        assertFalse(isLikelyFeedUrl("https://www.youtube.com/live/dQw4w9WgXcQ"))

        assertEquals(
            "https://www.youtube.com/@Veritasium",
            normalizeUserSubmittedUrl("@Veritasium"),
        )
        assertEquals(
            "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_MAIN",
            normalizeUserSubmittedUrl(CHAN_MAIN),
        )
    }

    @Test
    fun `channel page discovery ignores featured channelId, uses externalId, sends SOCS cookie, and saves avatar and ident`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_discovery.preferences_pb")
            val seenCookies = mutableMapOf<String, String?>()
            val channelHtml =
                """<html><head><title>Main Channel - YouTube</title>""" +
                    """<meta property="og:image" content="https://yt3.googleusercontent.com/avatar123=s900"/>""" +
                    """<script>var ytInitialData={"featured":{"channelId":"$CHAN_FEATURED"},""" +
                    """"metadata":{"externalId":"$CHAN_MAIN"}};</script></head>""" +
                    """<body><a href="/@otherfeatured">Other</a></body></html>"""
            val transport = HttpTransport { req ->
                seenCookies[req.url] = req.headers["Cookie"]
                when (req.url) {
                    "https://www.youtube.com/@MainChannel" -> HttpResponse(200, channelHtml)
                    "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_MAIN" ->
                        HttpResponse(200, SAMPLE_YT_ATOM_XML)
                    else -> HttpResponse(404, "not found")
                }
            }
            try {
                val repo = mockRepository(env.database, env.settings, transport = transport)
                val sub = repo.discoverAndSubscribeFeed("@MainChannel", feedType = FeedType.YOUTUBE)
                assertTrue(sub.isSuccess)
                assertEquals(
                    YOUTUBE_CONSENT_COOKIE,
                    seenCookies["https://www.youtube.com/@MainChannel"],
                )

                val dao = env.database.dao()
                val feed = dao.getAllFeeds().single()
                assertEquals("youtube", feed.feedType)
                assertEquals(
                    "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_MAIN",
                    feed.url,
                )
                assertEquals("https://www.youtube.com/channel/$CHAN_MAIN", feed.siteUrl)

                val entry = dao.getEntryById(feed.id)!!
                assertEquals("channel", entry.kind)
                assertEquals("https://www.youtube.com/channel/$CHAN_MAIN", entry.url)
                assertEquals("https://yt3.googleusercontent.com/avatar123=s900", entry.thumbnailUrl)
                val idents = dao.getIdentifiersForEntry(feed.id)
                assertTrue(idents.any { it.scheme == "youtube" && it.value == CHAN_MAIN })
            } finally {
                env.close()
            }
        }

    @Test
    fun `watch page discovery allows inline channelId and feed url edit discovers handle`() =
        runTest {
            val watchHtml =
                """<html><body><script>{"channelId":"$CHAN_MAIN"}</script></body></html>"""
            val watchCandidates =
                extractFeedCandidatesFromHtml(
                    watchHtml,
                    "https://www.youtube.com/watch?v=abc123XYZ89",
                )
            assertEquals(
                listOf("https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_MAIN"),
                watchCandidates,
            )

            val env = TestRocheEnv(tempDir, "yt_edit_handle.preferences_pb")
            val transport = HttpTransport { req ->
                when (req.url) {
                    "https://www.youtube.com/@NewHandle" ->
                        HttpResponse(
                            200,
                            """<html><head><link rel="canonical" href="https://www.youtube.com/channel/$CHAN_SECOND"/></head></html>""",
                        )
                    "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_SECOND" ->
                        HttpResponse(200, SAMPLE_YT_ATOM_XML)
                    else -> HttpResponse(404, "not found")
                }
            }
            try {
                val dao = env.database.dao()
                val repo = mockRepository(env.database, env.settings, transport = transport)
                val oldFeedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_MAIN"
                val feedId = deterministicFeedId(oldFeedUrl)
                dao.upsertFeed(FeedRow(feedId, "YT", oldFeedUrl, null, "youtube"))

                val edited = repo.updateFeedUrl(feedId, "@NewHandle")
                assertTrue(edited.isSuccess)
                assertEquals(
                    "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_SECOND" to true,
                    edited.getOrThrow(),
                )
                assertTrue(
                    dao.getIdentifiersForEntry(feedId).any {
                        it.scheme == "youtube" && it.value == CHAN_SECOND
                    }
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun `Shorts are filtered by default, canonicalized when enabled, descriptions formatted, and durations extracted`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_shorts_poll.preferences_pb")
            val watchHtml =
                """<html><head><meta itemprop="duration" content="PT12M34S"/></head><body></body></html>"""
            val fetcher = PublicWebFetcher { req ->
                when (req.url) {
                    "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_MAIN" ->
                        HttpResponse(200, SAMPLE_YT_ATOM_XML)
                    "https://www.youtube.com/watch?v=longVid1234" -> HttpResponse(200, watchHtml)
                    "https://www.youtube.com/watch?v=shortVid999" ->
                        HttpResponse(200, """<html><body>{"lengthSeconds":"58"}</body></html>""")
                    else -> HttpResponse(404, "not found")
                }
            }
            try {
                val dao = env.database.dao()
                val feedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_MAIN"
                val feedId = deterministicFeedId(feedUrl)
                dao.upsertFeed(
                    FeedRow(feedId, "YT", feedUrl, null, "youtube", includeShorts = false)
                )

                assertTrue(
                    LocalFeedPoller.pollFeed(
                            dao = dao,
                            publicWebFetcher = fetcher,
                            feed = dao.getFeedById(feedId)!!,
                            localPeerId = "peer-1",
                            writeLock = env.database.writeLock,
                        )
                        .isSuccess
                )
                val longVid = dao.getItemsForFeed(feedId, feedUrl).single()
                assertEquals("https://www.youtube.com/watch?v=longVid1234", longVid.url)
                assertEquals("12:34", longVid.duration)
                assertTrue(longVid.contentHtml.orEmpty().contains("<p>"))
                assertTrue(longVid.contentHtml.orEmpty().contains("<br"))

                dao.upsertFeed(dao.getFeedById(feedId)!!.copy(includeShorts = true))
                assertTrue(
                    LocalFeedPoller.pollFeed(
                            dao = dao,
                            publicWebFetcher = fetcher,
                            feed = dao.getFeedById(feedId)!!,
                            localPeerId = "peer-1",
                            writeLock = env.database.writeLock,
                        )
                        .isSuccess
                )
                val withShorts = dao.getItemsForFeed(feedId, feedUrl).associateBy { it.url }
                assertEquals(2, withShorts.size)
                val shortItem = withShorts["https://www.youtube.com/watch?v=shortVid999"]
                assertNotNull(shortItem)
                assertEquals("0:58", shortItem!!.duration)
            } finally {
                env.close()
            }
        }

    @Test
    fun `duration parser handles ISO8601, lengthSeconds, approxDurationMs, and plain description formatter`() {
        assertEquals(
            "1:02:03",
            extractVideoDurationLabel(
                Jsoup.parse("""<meta itemprop="duration" content="PT1H2M3S"/>"""),
                "",
            ),
        )
        assertEquals(
            "10:15",
            extractVideoDurationLabel(Jsoup.parse("<html></html>"), """{"lengthSeconds":"615"}"""),
        )
        assertEquals(
            "1:30",
            extractVideoDurationLabel(
                Jsoup.parse("<html></html>"),
                """{"approxDurationMs":"90000"}""",
            ),
        )
        val rawDesc =
            listOf("First line", "Second line", "", "Visit https://example.com/a.")
                .joinToString("\n")
        val htmlDesc = formatPlainDescToHtml(rawDesc)
        assertTrue(htmlDesc.contains("<p>First line<br/>Second line</p>"))
        assertTrue(
            htmlDesc.contains("""<a href="https://example.com/a">https://example.com/a</a>.""")
        )
    }

    @Test
    fun `enrichWantToReadItemOnDevice sends SOCS cookie and persists extracted video duration`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_enrich_duration.preferences_pb")
            var capturedCookie: String? = null
            val fetcher = PublicWebFetcher { req ->
                capturedCookie = req.headers["Cookie"]
                HttpResponse(
                    200,
                    """<html><head><title>Talk Title</title><meta itemprop="duration" content="PT45M10S"/></head></html>""",
                )
            }
            try {
                val dao = env.database.dao()
                val videoUrl = "https://www.youtube.com/watch?v=enrichVid01"
                dao.upsertItem(buildVideoInboxRow("vid-1", videoUrl))
                assertTrue(
                    enrichWantToReadItemOnDevice(
                        dao = dao,
                        publicWebFetcher = fetcher,
                        itemId = "vid-1",
                        url = videoUrl,
                        hasUserTitleOverride = false,
                        writeLock = env.database.writeLock,
                    )
                )
                assertEquals(YOUTUBE_CONSENT_COOKIE, capturedCookie)
                assertEquals("45:10", dao.getEntryContentById("vid-1")?.duration)
                assertEquals("Talk Title", dao.getEntryById("vid-1")?.title)
            } finally {
                env.close()
            }
        }

    @Test
    fun `peer sync serializes and merges include_shorts via HLC LWW`() = runTest {
        val env = TestRocheEnv(tempDir, "yt_sync_shorts.preferences_pb")
        try {
            val dao = env.database.dao()
            val feedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_MAIN"
            val feedId = deterministicFeedId(feedUrl)
            val baseHlc = HlcTimestamp.create(1_780_000_000_000L, 1, "peer-a").encode()
            val newerHlc = HlcTimestamp.create(1_780_000_060_000L, 1, "server").encode()
            val staleHlc = HlcTimestamp.create(1_779_999_000_000L, 1, "server").encode()

            dao.upsertFeed(
                FeedRow(feedId, "Main", feedUrl, null, "youtube", includeShorts = true),
                markDirty = true,
                hlcOverride = baseHlc,
            )
            val outgoing =
                buildPeerSyncRequest(
                    dao,
                    PeerSyncRequestConfig(peerId = "peer-a", deviceName = "A"),
                )
            assertTrue(outgoing.entries.first { it.id == feedId }.feedSource!!.includeShorts)

            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                response = buildIncludeShortsSyncResponse(feedId, feedUrl, false, newerHlc, 1),
            )
            assertFalse(dao.getFeedSourceById(feedId)!!.includeShorts)

            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                response = buildIncludeShortsSyncResponse(feedId, feedUrl, true, staleHlc, 2),
            )
            assertFalse(dao.getFeedSourceById(feedId)!!.includeShorts)
        } finally {
            env.close()
        }
    }

    @Test
    fun `discoverFeedFromUrl rejects unreachable handle instead of treating HTML page as feed`() =
        runTest {
            val failingFetcher = PublicWebFetcher { HttpResponse(503, "unavailable") }
            val result = discoverFeedFromUrl(failingFetcher, "@UnreachableChannel")
            assertTrue(result.isFailure)
        }

    private fun buildVideoInboxRow(id: String, videoUrl: String): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = null,
            feedTitle = "YouTube",
            title = "YouTube — Saved Entry",
            url = videoUrl,
            author = null,
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = "video",
            status = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = null,
            createdAt = "2026-06-01T00:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
            inboxState = "none",
            entryKind = "video",
        )

    private fun buildIncludeShortsSyncResponse(
        feedId: String,
        feedUrl: String,
        includeShorts: Boolean,
        hlc: String,
        syncSeq: Long,
    ): PeerSyncResponseDto =
        PeerSyncResponseDto(
            serverPeerId = "server",
            syncSeq = syncSeq,
            serverHlc = hlc,
            syncTimestamp = "2026-11-20T00:01:00Z",
            entries =
                listOf(
                    SyncEntryRecordDto(
                        id = feedId,
                        kind = "channel",
                        title = "Main",
                        hlc = hlc,
                        feedSource =
                            SyncFeedSourceDto(
                                feedUrl = feedUrl,
                                sourceType = "youtube",
                                feedTitle = "Main",
                                includeShorts = includeShorts,
                                hlc = hlc,
                            ),
                    )
                ),
        )

    companion object {
        private const val CHAN_MAIN = "UC_x5XG1OV2P6uZZ5FSM9Ttw"
        private const val CHAN_FEATURED = "UC1111111111111111111111"
        private const val CHAN_SECOND = "UC2222222222222222222222"

        private val SAMPLE_YT_ATOM_XML =
            listOf(
                    """<?xml version="1.0" encoding="UTF-8"?>""",
                    """<feed xmlns:yt="http://www.youtube.com/xml/schemas/2015" xmlns:media="http://search.yahoo.com/mrss/" xmlns="http://www.w3.org/2005/Atom">""",
                    """<title>Main Channel</title>""",
                    """<entry><yt:videoId>longVid1234</yt:videoId><title>Deep Dive Talk</title>""",
                    """<link rel="alternate" href="https://www.youtube.com/watch?v=longVid1234"/>""",
                    """<author><name>Main Channel</name></author>""",
                    """<published>2026-06-01T12:00:00+00:00</published>""",
                    """<media:group><media:description>Paragraph one line one""",
                    """Paragraph one line two""",
                    "",
                    """Paragraph two here</media:description></media:group></entry>""",
                    """<entry><yt:videoId>shortVid999</yt:videoId><title>Quick Short</title>""",
                    """<link rel="alternate" href="https://www.youtube.com/shorts/shortVid999"/>""",
                    """<author><name>Main Channel</name></author>""",
                    """<published>2026-06-01T11:00:00+00:00</published>""",
                    """<media:group><media:description>Short clip</media:description></media:group>""",
                    """</entry></feed>""",
                )
                .joinToString("\n")
    }
}
