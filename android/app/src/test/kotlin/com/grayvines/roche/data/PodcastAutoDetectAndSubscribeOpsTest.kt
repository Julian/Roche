package com.grayvines.roche.data

import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.feeds.discoverFeedFromUrl
import com.grayvines.roche.data.feeds.normalizeUserSubmittedUrl
import com.grayvines.roche.data.feeds.retargetBatchItemsForFeedType
import com.grayvines.roche.data.feeds.validateEditedFeedUrl
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.updateFeedActiveGraph
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.model.FeedType
import java.io.File
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PodcastAutoDetectAndSubscribeOpsTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `Blubrry podcast RSS, subscribeonandroid, and HTML page auto-detect as PODCAST and cover art beats valid site favicon`() =
        runTest {
            val transport = buildBlubrryTransport()

            // 1. Subscribing via subscribeonandroid.com wrapper unwraps, auto-detects PODCAST,
            //    ingests episodes immediately as audio / podcast_episode with show artwork, and
            //    ignores untrusted "Share link" title override.
            val env = TestRocheEnv(tempDir, "blubrry_wrapper.preferences_pb")
            try {
                val repo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport = transport,
                    )
                val first =
                    repo.feeds
                        .discoverAndSubscribeFeed(
                            inputUrl =
                                "https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/",
                            titleOverride = "Share link",
                        )
                        .getOrThrow()
                assertEquals(FeedSubscribeOutcome.SUBSCRIBED, first.subscribeOutcome)
                assertEquals("Very Short Introductions Podcast", first.title)
                val feedId = requireNotNull(first.feedId)

                val dao = env.database.dao()
                val feed = requireNotNull(dao.getFeedById(feedId))
                assertEquals(BLUBRRY_FEED_URL, feed.url)
                assertEquals("podcast", feed.feedType)
                assertEquals("podcast", dao.getEntryById(feedId)?.kind)
                assertEquals("Very Short Introductions Podcast", feed.title)
                assertEquals(BLUBRRY_ARTWORK_URL, feed.thumbnailUrl)

                val episodes = dao.getItemsForFeed(feedId, feed.url)
                assertEquals(1, episodes.size)
                val ep = episodes.single()
                assertEquals("audio", ep.contentType)
                assertEquals("podcast_episode", ep.entryKind)
                assertEquals("https://media.blubrry.com/vsi/ep1.mp3", ep.audioUrl)
                assertEquals("24:15", ep.duration)
                assertEquals(BLUBRRY_ARTWORK_URL, ep.thumbnailUrl)

                // 2. Active no-op re-sub returns ALREADY_SUBSCRIBED, same feedId, and skips HLC
                //    bump / dirty churn.
                val hlcBefore = dao.getEntryById(feedId)?.hlc
                val dirtyBefore = dao.getEntryById(feedId)?.isLocalDirty
                val second =
                    repo.feeds
                        .discoverAndSubscribeFeed(
                            inputUrl = BLUBRRY_SUBSCRIBE_PAGE,
                            titleOverride = "Subscribe on Android",
                        )
                        .getOrThrow()
                assertEquals(FeedSubscribeOutcome.ALREADY_SUBSCRIBED, second.subscribeOutcome)
                assertEquals(feedId, second.feedId)
                assertEquals("Very Short Introductions Podcast", second.title)
                assertEquals(hlcBefore, dao.getEntryById(feedId)?.hlc)
                assertEquals(dirtyBefore, dao.getEntryById(feedId)?.isLocalDirty)
            } finally {
                env.close()
            }

            // 3. Direct HTML subscribe page discovery where BOTH site favicon AND podcast cover
            //    artwork return valid PNG raster bytes: podcast artwork genuinely beats favicon!
            val htmlEnv = TestRocheEnv(tempDir, "blubrry_html.preferences_pb")
            try {
                val repo =
                    mockRepository(
                        database = htmlEnv.database,
                        settings = htmlEnv.settings,
                        transport = transport,
                    )
                val discovered =
                    repo.feeds
                        .discoverAndSubscribeFeed(inputUrl = BLUBRRY_SUBSCRIBE_PAGE)
                        .getOrThrow()
                assertEquals(FeedSubscribeOutcome.SUBSCRIBED, discovered.subscribeOutcome)
                val feed = requireNotNull(htmlEnv.database.dao().getFeedById(discovered.feedId!!))
                assertEquals("podcast", feed.feedType)
                assertEquals("Very Short Introductions Podcast", feed.title)
                assertEquals(BLUBRRY_ARTWORK_URL, feed.thumbnailUrl)
            } finally {
                htmlEnv.close()
            }
        }

    @Test
    fun `blog RSS with occasional audio enclosure stays RSS and paused manual RSS stays RSS on reactivation`() =
        runTest {
            val env = TestRocheEnv(tempDir, "blog_and_paused_rss.preferences_pb")
            try {
                val dao = env.database.dao()
                val blogUrl = "https://journal.example.com/feed.xml"
                val podcastUrl = "https://shows.example.com/feed.xml"
                val repo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport = { req ->
                            when (req.url) {
                                blogUrl ->
                                    HttpResponse(
                                        statusCode = 200,
                                        body = buildBlogWithOneAudioXml(),
                                    )
                                podcastUrl ->
                                    HttpResponse(statusCode = 200, body = BLUBRRY_PODCAST_XML)
                                else -> HttpResponse(statusCode = 404, body = "")
                            }
                        },
                    )

                // Blog with 10 text articles and 1 occasional audio enclosure stays RSS
                val blogResult =
                    repo.feeds.discoverAndSubscribeFeed(inputUrl = blogUrl).getOrThrow()
                assertEquals(FeedSubscribeOutcome.SUBSCRIBED, blogResult.subscribeOutcome)
                assertEquals("rss", dao.getFeedById(blogResult.feedId!!)?.feedType)

                // Subscribe podcast XML explicitly as RSS, pause it, then re-subscribe with
                // feedType = null (Auto): paused manual RSS MUST stay RSS!
                val manualRss =
                    repo.feeds
                        .discoverAndSubscribeFeed(
                            inputUrl = podcastUrl,
                            titleOverride = "My Text Notes Feed",
                            feedType = FeedType.RSS,
                        )
                        .getOrThrow()
                val manualFeedId = requireNotNull(manualRss.feedId)
                assertEquals("rss", dao.getFeedById(manualFeedId)?.feedType)

                dao.updateFeedActiveGraph(manualFeedId, isActive = false, markDirty = true)
                val reactivated =
                    repo.feeds
                        .discoverAndSubscribeFeed(
                            inputUrl = podcastUrl,
                            titleOverride = null,
                            feedType = null,
                        )
                        .getOrThrow()
                assertEquals(FeedSubscribeOutcome.RESUMED, reactivated.subscribeOutcome)
                assertEquals("rss", dao.getFeedById(manualFeedId)?.feedType)
                assertEquals("My Text Notes Feed", dao.getFeedById(manualFeedId)?.title)
            } finally {
                env.close()
            }
        }

    @Test
    fun `paused podcast reactivation preserves PODCAST type and custom title unless explicitly overridden`() =
        runTest {
            val env = TestRocheEnv(tempDir, "paused_reactivate.preferences_pb")
            try {
                val dao = env.database.dao()
                val feedUrl = "https://shows.example.com/feed.xml"
                val plainRssXml =
                    """<?xml version="1.0" encoding="UTF-8"?>""" +
                        """<rss version="2.0"><channel><title>Official Show Title</title>""" +
                        """<item><title>Note 1</title><link>https://shows.example.com/n1</link></item>""" +
                        """</channel></rss>"""
                val repo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport = { HttpResponse(statusCode = 200, body = plainRssXml) },
                    )

                val initial =
                    repo.feeds
                        .discoverAndSubscribeFeed(
                            inputUrl = feedUrl,
                            titleOverride = "My Custom Podcast Name",
                            feedType = FeedType.PODCAST,
                        )
                        .getOrThrow()
                val feedId = requireNotNull(initial.feedId)
                assertEquals(FeedSubscribeOutcome.SUBSCRIBED, initial.subscribeOutcome)
                assertEquals("podcast", dao.getFeedById(feedId)?.feedType)
                assertEquals("My Custom Podcast Name", dao.getFeedById(feedId)?.title)

                dao.updateFeedActiveGraph(feedId, isActive = false, markDirty = true)
                val resumed =
                    repo.feeds
                        .discoverAndSubscribeFeed(
                            inputUrl = feedUrl,
                            titleOverride = "Share link",
                            feedType = null,
                        )
                        .getOrThrow()
                assertEquals(FeedSubscribeOutcome.RESUMED, resumed.subscribeOutcome)
                assertEquals(feedId, resumed.feedId)
                assertEquals("My Custom Podcast Name", resumed.title)
                val afterResume = requireNotNull(dao.getFeedById(feedId))
                assertTrue(afterResume.isActive)
                assertEquals("podcast", afterResume.feedType)
                assertEquals("My Custom Podcast Name", afterResume.title)

                // Pause again and explicitly re-subscribe as FeedType.RSS: honors explicit override
                dao.updateFeedActiveGraph(feedId, isActive = false, markDirty = true)
                val forcedRss =
                    repo.feeds
                        .discoverAndSubscribeFeed(
                            inputUrl = feedUrl,
                            titleOverride = null,
                            feedType = FeedType.RSS,
                        )
                        .getOrThrow()
                assertEquals(FeedSubscribeOutcome.RESUMED, forcedRss.subscribeOutcome)
                assertEquals("rss", dao.getFeedById(feedId)?.feedType)
                assertEquals("My Custom Podcast Name", dao.getFeedById(feedId)?.title)
            } finally {
                env.close()
            }
        }

    @Test
    fun `pcast offline direct-feed fallback creates PODCAST and discovery timeout fails cleanly`() =
        runTest {
            val env = TestRocheEnv(tempDir, "pcast_offline_and_timeout.preferences_pb")
            try {
                val dao = env.database.dao()
                val offlineRepo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport = { HttpResponse(statusCode = 503, body = "offline") },
                    )

                // Direct pcast:// input offline fallback preserves PODCAST
                val fromPcast =
                    offlineRepo.feeds
                        .discoverAndSubscribeFeed(inputUrl = "pcast://example.com/show.xml")
                        .getOrThrow()
                assertEquals(FeedSubscribeOutcome.SUBSCRIBED, fromPcast.subscribeOutcome)
                val pcastFeed = requireNotNull(dao.getFeedById(fromPcast.feedId!!))
                assertEquals("https://example.com/show.xml", pcastFeed.url)
                assertEquals("podcast", pcastFeed.feedType)

                // Pre-unwrapped HTTPS URL carrying hintedFeedType = PODCAST also falls back to
                // PODCAST
                val fromHint =
                    offlineRepo.feeds
                        .discoverAndSubscribeFeed(
                            inputUrl = "https://example.org/episodes.xml",
                            hintedFeedType = FeedType.PODCAST,
                        )
                        .getOrThrow()
                assertEquals("podcast", dao.getFeedById(fromHint.feedId!!)?.feedType)

                // Discovery timeout fails cleanly when the server stalls
                val stallGate = CompletableDeferred<Unit>()
                val stallingFetcher =
                    PublicWebFetcher(
                        transport = {
                            stallGate.await()
                            HttpResponse(statusCode = 200, body = BLUBRRY_PODCAST_XML)
                        }
                    )
                val timedOut =
                    discoverFeedFromUrl(
                        publicWebFetcher = stallingFetcher,
                        rawInputUrl = "https://slow.example.com/feed.xml",
                        timeoutMs = 50L,
                    )
                assertTrue(timedOut.isFailure)
                assertEquals("Timed out finding feed", timedOut.exceptionOrNull()?.message)
                stallGate.cancel()
            } finally {
                env.close()
            }
        }

    @Test
    fun `retargetBatchItemsForFeedType recomputes videoUrl, podcastMetadata, duration, thumbnailUrl, and contentType`() {
        val rssBatch =
            LocalFeedPoller.parseFeedXml(
                xml = VIDEO_LINK_PODCAST_XML,
                feedUrl = "https://video-show.example.com/feed.xml",
                feedType = "rss",
                allowPodcastAutoDetect = false,
            )
        val rssItem = rssBatch.items.single()
        assertEquals("rss", rssBatch.resolvedFeedType)
        assertNull(rssItem.videoUrl)
        assertNull(rssItem.podcastMetadata?.videoUrl)
        assertNull(rssItem.duration)
        assertNull(rssItem.thumbnailUrl)

        val retargetedPodcast = retargetBatchItemsForFeedType(rssBatch, "podcast")
        val podcastItem = retargetedPodcast.items.single()
        assertEquals("podcast", retargetedPodcast.resolvedFeedType)
        assertEquals("video", podcastItem.contentType)
        assertEquals("https://cdn.example.com/ep1.mp4", podcastItem.videoUrl)
        assertEquals("https://cdn.example.com/ep1.mp4", podcastItem.podcastMetadata?.videoUrl)
        assertEquals("12:30", podcastItem.duration)
        assertEquals(BLUBRRY_ARTWORK_URL, podcastItem.thumbnailUrl)

        // Retargeting podcast batch back to RSS clears podcast-only direct video projection
        val retargetedBackToRss = retargetBatchItemsForFeedType(retargetedPodcast, "rss")
        val backItem = retargetedBackToRss.items.single()
        assertEquals("rss", retargetedBackToRss.resolvedFeedType)
        assertNull(backItem.videoUrl)
        assertNull(backItem.podcastMetadata?.videoUrl)
        assertNull(backItem.duration)
        assertNull(backItem.thumbnailUrl)
    }

    @Test
    fun `poll-time heals Share link and Subscribe on Android titles without mutating manually-set RSS feedType`() =
        runTest {
            val env = TestRocheEnv(tempDir, "poll_heal.preferences_pb")
            try {
                val dao = env.database.dao()
                val fetcher =
                    PublicWebFetcher(
                        transport = {
                            HttpResponse(
                                statusCode = 200,
                                body = BLUBRRY_PODCAST_XML,
                                headers = mapOf("Content-Type" to "application/rss+xml"),
                            )
                        }
                    )

                val feed =
                    FeedRow(
                        id = "feed-poll-heal",
                        title = "Share link",
                        url = BLUBRRY_FEED_URL,
                        feedType = "rss",
                    )
                dao.upsertFeed(feed)

                assertTrue(
                    LocalFeedPoller.pollFeed(
                            dao = dao,
                            publicWebFetcher = fetcher,
                            feed = feed,
                            localPeerId = "android-test",
                            writeLock = env.database.writeLock,
                            nowInstant = Instant.parse("2026-12-30T01:00:00Z"),
                        )
                        .isSuccess
                )

                val healed = requireNotNull(dao.getFeedById(feed.id))
                assertEquals("Very Short Introductions Podcast", healed.title)
                assertEquals("rss", healed.feedType)
                val item = dao.getItemsForFeed(feed.id, feed.url).single()
                assertEquals("article", item.contentType)
                assertEquals("article", item.entryKind)

                dao.upsertFeed(healed.copy(title = "Subscribe on Android"))
                assertTrue(
                    LocalFeedPoller.pollFeed(
                            dao = dao,
                            publicWebFetcher = fetcher,
                            feed = dao.getFeedById(feed.id)!!,
                            localPeerId = "android-test",
                            writeLock = env.database.writeLock,
                            nowInstant = Instant.parse("2026-12-30T02:00:00Z"),
                        )
                        .isSuccess
                )
                assertEquals("Very Short Introductions Podcast", dao.getFeedById(feed.id)?.title)
            } finally {
                env.close()
            }
        }

    @Test
    fun `normalizeUserSubmittedUrl, discoverFeedFromUrl, and validateEditedFeedUrl unwrap schemes and reject bare or SSRF wrappers`() =
        runTest {
            assertEquals(
                BLUBRRY_FEED_URL,
                normalizeUserSubmittedUrl(
                    "https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/"
                ),
            )
            assertEquals(
                BLUBRRY_FEED_URL,
                normalizeUserSubmittedUrl("pcast://oxfordacademic.blubrry.net/feed/podcast/"),
            )
            assertEquals(
                "https://blog.example.com/rss.xml",
                normalizeUserSubmittedUrl("feed:https://blog.example.com/rss.xml"),
            )

            val fetcher =
                PublicWebFetcher(transport = { HttpResponse(statusCode = 404, body = "") })
            for (invalid in
                listOf(
                    "https://subscribeonandroid.com/",
                    "https://subscribeonandroid.com/about",
                    "subscribeonandroid.com/about",
                    "https://subscribeonandroid.com/127.0.0.1/feed.xml",
                    "pcast://127.0.0.1/feed.xml",
                    "pcast://user:pass@example.com/feed.xml",
                )) {
                val discoveryResult = discoverFeedFromUrl(fetcher, invalid)
                assertTrue(discoveryResult.isFailure, "discoverFeedFromUrl must reject $invalid")
                assertNotNull(discoveryResult.exceptionOrNull()?.message)
                assertThrows(IllegalArgumentException::class.java) {
                    validateEditedFeedUrl(invalid, FeedType.PODCAST)
                }
            }
        }

    private fun buildBlubrryTransport(): (HttpRequest) -> HttpResponse = { req ->
        when (req.url) {
            BLUBRRY_SUBSCRIBE_PAGE ->
                HttpResponse(
                    statusCode = 200,
                    body = BLUBRRY_SUBSCRIBE_HTML,
                    headers = mapOf("Content-Type" to "text/html"),
                )
            BLUBRRY_FEED_URL ->
                HttpResponse(
                    statusCode = 200,
                    body = BLUBRRY_PODCAST_XML,
                    headers = mapOf("Content-Type" to "application/rss+xml"),
                )
            BLUBRRY_FAVICON_URL,
            BLUBRRY_ARTWORK_URL ->
                HttpResponse(
                    statusCode = 200,
                    body = "",
                    bodyBytes = VALID_PNG_BYTES,
                    headers = mapOf("Content-Type" to "image/png"),
                )
            else -> HttpResponse(statusCode = 404, body = "")
        }
    }

    private fun buildBlogWithOneAudioXml(): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel>""")
        append("<title>Engineering Journal</title><link>https://journal.example.com/</link>")
        for (i in 1..10) {
            append("<item><title>Post $i</title>")
            append("<link>https://journal.example.com/post-$i</link></item>")
        }
        append("<item><title>Bonus Audio Interview</title>")
        append("<link>https://journal.example.com/interview</link>")
        append(
            """<enclosure url="https://journal.example.com/interview.mp3" type="audio/mpeg" length="5000"/>"""
        )
        append("</item></channel></rss>")
    }

    private companion object {
        private const val BLUBRRY_SUBSCRIBE_PAGE =
            "https://oxfordacademic.blubrry.net/subscribe-to-the-vsi-podcast/"
        private const val BLUBRRY_FEED_URL = "https://oxfordacademic.blubrry.net/feed/podcast/"
        private const val BLUBRRY_FAVICON_URL = "https://oxfordacademic.blubrry.net/favicon.png"
        private const val BLUBRRY_ARTWORK_URL =
            "https://oxfordacademic.blubrry.net/wp-content/uploads/vsi-cover.png"

        private val VALID_PNG_BYTES =
            byteArrayOf(
                0x89.toByte(),
                0x50,
                0x4E,
                0x47,
                0x0D,
                0x0A,
                0x1A,
                0x0A,
                0x00,
                0x00,
                0x00,
                0x0D,
            )

        private const val BLUBRRY_SUBSCRIBE_HTML =
            """<!doctype html><html><head><title>Subscribe to the VSI Podcast</title>""" +
                """<link rel="icon" type="image/png" href="$BLUBRRY_FAVICON_URL"/></head>""" +
                """<body><a href="https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/">""" +
                """Subscribe on Android</a></body></html>"""

        private const val BLUBRRY_PODCAST_XML =
            """<?xml version="1.0" encoding="UTF-8"?>""" +
                """<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">""" +
                """<channel>""" +
                """<title>Very Short Introductions Podcast</title>""" +
                """<link>https://oxfordacademic.blubrry.net/</link>""" +
                """<itunes:category text="Education"/>""" +
                """<itunes:explicit>false</itunes:explicit>""" +
                """<itunes:image href="$BLUBRRY_ARTWORK_URL"/>""" +
                """<item>""" +
                """<title>Episode 1: Logic</title>""" +
                """<link>https://oxfordacademic.blubrry.net/2026/01/logic/</link>""" +
                """<enclosure url="https://media.blubrry.com/vsi/ep1.mp3" type="audio/mpeg" length="12345678"/>""" +
                """<itunes:duration>24:15</itunes:duration>""" +
                """</item>""" +
                """</channel></rss>"""

        private const val VIDEO_LINK_PODCAST_XML =
            """<?xml version="1.0" encoding="UTF-8"?>""" +
                """<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">""" +
                """<channel>""" +
                """<title>Video Lectures</title>""" +
                """<itunes:image href="$BLUBRRY_ARTWORK_URL"/>""" +
                """<item>""" +
                """<title>Lecture 1</title>""" +
                """<link>https://cdn.example.com/ep1.mp4</link>""" +
                """<itunes:duration>12:30</itunes:duration>""" +
                """</item>""" +
                """</channel></rss>"""
    }
}
