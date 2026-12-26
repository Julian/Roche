package com.grayvines.roche.data

import com.grayvines.roche.core.canonicalizeYoutubeWebUrl
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.formatDurationSecondsLabel
import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.feeds.ParsedFeedCandidateItem
import com.grayvines.roche.data.feeds.discoverFeedFromUrl
import com.grayvines.roche.data.feeds.extractVideoDurationFromHtml
import com.grayvines.roche.data.feeds.upsertPolledFeedBatch
import com.grayvines.roche.data.local.DocumentEnrichmentPatch
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.applyDocumentEnrichment
import com.grayvines.roche.data.local.updateFeedUrlGraph
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.YOUTUBE_CONSENT_COOKIE
import com.grayvines.roche.model.FeedType
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class YoutubeReviewFixesTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `non-YouTube Atom feed entries with shorts path are never dropped`() = runTest {
        val env = TestRocheEnv(tempDir, "non_yt_shorts.preferences_pb")
        val feedUrl = "https://blog.example.com/atom.xml"
        val fetcher = PublicWebFetcher { HttpResponse(200, SAMPLE_BLOG_ATOM) }
        try {
            val parsed = LocalFeedPoller.parseFeedXml(SAMPLE_BLOG_ATOM, feedUrl, feedType = "rss")
            assertFalse(parsed.items.single().isShort)

            val dao = env.database.dao()
            val feedId = deterministicFeedId(feedUrl)
            val feedRow = FeedRow(feedId, "Blog", feedUrl, null, "rss", includeShorts = false)
            dao.upsertFeed(feedRow)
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
            assertEquals(1, dao.getItemsForFeed(feedId, feedUrl).size)

            val directCount =
                upsertPolledFeedBatch(
                        dao = dao,
                        feed = feedRow,
                        candidates = listOf(buildNonYoutubeShortCandidate()),
                        nowIso = "2026-06-02T10:00:00Z",
                        markDirty = true,
                        nodeId = "peer-1",
                    )
                    .newCount
            assertEquals(1, directCount)
            assertEquals(2, dao.getItemsForFeed(feedId, feedUrl).size)
        } finally {
            env.close()
        }
    }

    @Test
    fun `applyDocumentEnrichment ticks HLC and sets isLocalDirty when only duration changes`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_duration_dirty.preferences_pb")
            try {
                val dao = env.database.dao()
                dao.upsertItem(
                    InboxItemRow(
                        id = "vid-dirty-1",
                        feedId = null,
                        feedTitle = "Channel",
                        title = "Already Known Title",
                        url = "https://www.youtube.com/watch?v=dirtyVid123",
                        author = "Channel",
                        summary = "Summary",
                        contentText = null,
                        contentHtml = "<p>Summary</p>",
                        contentType = "video",
                        status = "unread",
                        isFavorite = false,
                        isCachedOffline = false,
                        publishedAt = "2026-06-01T00:00:00Z",
                        createdAt = "2026-06-01T00:00:00Z",
                        readProgress = 0.0,
                        thumbnailMediaId = null,
                        duration = null,
                        entryKind = "video",
                    ),
                    markDirty = false,
                )
                val before = dao.getEntryById("vid-dirty-1")!!
                assertFalse(before.isLocalDirty)

                val changed =
                    dao.applyDocumentEnrichment(
                        DocumentEnrichmentPatch(
                            entryId = "vid-dirty-1",
                            duration = "14:20",
                            nodeId = "peer-1",
                        )
                    )
                assertTrue(changed)
                val after = dao.getEntryById("vid-dirty-1")!!
                assertTrue(after.isLocalDirty)
                assertNotEquals(before.hlc, after.hlc)
                assertEquals("14:20", dao.getEntryContentById("vid-dirty-1")?.duration)
            } finally {
                env.close()
            }
        }

    @Test
    fun `YouTube URLs canonicalize to www youtube com before fetch and send SOCS directly`() =
        runTest {
            assertEquals(
                "https://www.youtube.com/@Veritasium",
                canonicalizeYoutubeWebUrl("https://youtube.com/@Veritasium"),
            )
            assertEquals(
                "https://www.youtube.com/@Veritasium",
                canonicalizeYoutubeWebUrl("https://m.youtube.com/@Veritasium"),
            )
            assertEquals(
                "https://www.youtube.com/channel/$CHAN_A",
                canonicalizeYoutubeWebUrl("https://music.youtube.com/channel/$CHAN_A"),
            )
            assertEquals(
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                canonicalizeYoutubeWebUrl("https://youtu.be/dQw4w9WgXcQ?si=track"),
            )

            val seenRequests = mutableListOf<Pair<String, String?>>()
            val fetcher = PublicWebFetcher { req ->
                seenRequests.add(req.url to req.headers["Cookie"])
                when (req.url) {
                    "https://www.youtube.com/@Veritasium" ->
                        HttpResponse(
                            200,
                            """<html><head><link rel="canonical" href="https://www.youtube.com/channel/$CHAN_A"/></head></html>""",
                        )
                    "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_A" ->
                        HttpResponse(
                            200,
                            """<?xml version="1.0"?><feed xmlns="http://www.w3.org/2005/Atom"><title>Veritasium</title></feed>""",
                        )
                    else -> HttpResponse(404, "not found")
                }
            }
            val discovered = discoverFeedFromUrl(fetcher, "https://m.youtube.com/@Veritasium")
            assertTrue(discovered.isSuccess)
            assertEquals(
                "https://www.youtube.com/@Veritasium" to YOUTUBE_CONSENT_COOKIE,
                seenRequests.first(),
            )
        }

    @Test
    fun `formatDurationSecondsLabel formats H MM SS and fast raw HTML duration extraction works`() {
        assertEquals("1:02:03", formatDurationSecondsLabel(3_723L))
        assertEquals("1:00:00", formatDurationSecondsLabel(3_600L))
        assertEquals("10:15", formatDurationSecondsLabel(615L))
        assertEquals("0:58", formatDurationSecondsLabel(58L))
        assertNull(formatDurationSecondsLabel(0L))

        assertEquals(
            "1:02:03",
            extractVideoDurationFromHtml("""<meta itemprop="duration" content="PT1H2M3S"/>"""),
        )
        assertEquals(
            "10:15",
            extractVideoDurationFromHtml("""<script>{"lengthSeconds":"615"}</script>"""),
        )
        assertEquals(
            "1:30",
            extractVideoDurationFromHtml("""<script>{"approxDurationMs":"90000"}</script>"""),
        )
    }

    @Test
    fun `livestream without duration is not re-downloaded on subsequent YouTube feed polls`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_no_refetch.preferences_pb")
            val feedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_A"
            val liveAtom =
                listOf(
                        """<?xml version="1.0" encoding="UTF-8"?>""",
                        """<feed xmlns:yt="http://www.youtube.com/xml/schemas/2015" xmlns="http://www.w3.org/2005/Atom">""",
                        """<title>Live Channel</title>""",
                        """<entry><yt:videoId>liveStream01</yt:videoId><title>Live Q&amp;A</title>""",
                        """<link rel="alternate" href="https://www.youtube.com/watch?v=liveStream01"/>""",
                        """<published>2026-06-01T12:00:00Z</published></entry></feed>""",
                    )
                    .joinToString("\n")
            var watchFetchCount = 0
            val fetcher = PublicWebFetcher { req ->
                when (req.url) {
                    feedUrl -> {
                        HttpResponse(200, liveAtom)
                    }
                    "https://www.youtube.com/watch?v=liveStream01" -> {
                        watchFetchCount++
                        HttpResponse(200, "<html><body>Live stream without duration</body></html>")
                    }
                    else -> {
                        HttpResponse(404, "not found")
                    }
                }
            }
            try {
                val dao = env.database.dao()
                val feedId = deterministicFeedId(feedUrl)
                dao.upsertFeed(FeedRow(feedId, "Live", feedUrl, null, "youtube"))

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
                assertEquals(1, watchFetchCount)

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
                assertEquals(1, watchFetchCount)
            } finally {
                env.close()
            }
        }

    @Test
    fun `discoverAndSubscribeFeed rejects non-YouTube URL for YouTube type and channel edit updates thumbnail`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_type_and_thumb.preferences_pb")
            val transport = HttpTransport { HttpResponse(200, "") }
            try {
                val repo = mockRepository(env.database, env.settings, transport = transport)
                val badSub =
                    repo.feeds.discoverAndSubscribeFeed(
                        inputUrl = "https://blog.example.com/feed.xml",
                        feedType = FeedType.YOUTUBE,
                    )
                assertTrue(badSub.isFailure)

                val dao = env.database.dao()
                val oldUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_A"
                val newUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_B"
                val feedId = deterministicFeedId(oldUrl)
                dao.upsertFeed(
                    FeedRow(
                        id = feedId,
                        title = "Channel A",
                        url = oldUrl,
                        feedType = "youtube",
                        thumbnailUrl = "https://yt3.googleusercontent.com/old-avatar",
                    )
                )
                assertEquals(
                    "https://yt3.googleusercontent.com/old-avatar",
                    dao.getEntryById(feedId)?.thumbnailUrl,
                )

                assertTrue(dao.updateFeedUrlGraph(feedId, newUrl, thumbnailUrl = null))
                assertNull(dao.getEntryById(feedId)?.thumbnailUrl)

                assertTrue(
                    dao.updateFeedUrlGraph(
                        feedId,
                        oldUrl,
                        thumbnailUrl = "https://yt3.googleusercontent.com/new-avatar",
                    )
                )
                assertEquals(
                    "https://yt3.googleusercontent.com/new-avatar",
                    dao.getEntryById(feedId)?.thumbnailUrl,
                )
            } finally {
                env.close()
            }
        }

    private fun buildNonYoutubeShortCandidate(): ParsedFeedCandidateItem =
        ParsedFeedCandidateItem(
            title = "Direct Short Path",
            url = "https://blog.example.com/shorts/another",
            author = null,
            publishedAt = "2026-06-02T10:00:00Z",
            summary = "Note",
            contentHtml = null,
            thumbnailUrl = null,
            contentType = "article",
            isShort = true,
        )

    companion object {
        private const val CHAN_A = "UC_x5XG1OV2P6uZZ5FSM9Ttw"
        private const val CHAN_B = "UC2222222222222222222222"

        private val SAMPLE_BLOG_ATOM =
            listOf(
                    """<?xml version="1.0" encoding="UTF-8"?>""",
                    """<feed xmlns="http://www.w3.org/2005/Atom">""",
                    """<title>Example Blog</title>""",
                    """<entry><title>Quick Note</title>""",
                    """<link rel="alternate" href="https://blog.example.com/shorts/quick-note"/>""",
                    """<published>2026-06-01T10:00:00Z</published>""",
                    """<summary>Short essay</summary></entry></feed>""",
                )
                .joinToString("\n")
    }
}
