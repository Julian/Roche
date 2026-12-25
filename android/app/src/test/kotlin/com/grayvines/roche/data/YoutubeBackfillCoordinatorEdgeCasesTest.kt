package com.grayvines.roche.data

import com.grayvines.roche.core.EXTERNAL_BROWSER_USER_AGENT
import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.YOUTUBE_DESKTOP_USER_AGENT
import com.grayvines.roche.core.buildYoutubePlaylistFeedUrl
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.resolveFeedExternalLabel
import com.grayvines.roche.core.resolveFeedExternalUrl
import com.grayvines.roche.data.feeds.YoutubeBackfillCoordinator
import com.grayvines.roche.data.feeds.YoutubeBackfillCursor
import com.grayvines.roche.data.feeds.YoutubeBackfillPartialFailureException
import com.grayvines.roche.data.feeds.cursorForFeed
import com.grayvines.roche.data.feeds.isRetryableBackfillError
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.updateFeedUrlGraph
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.BotChallengeException
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.YOUTUBE_ACCEPT_LANGUAGE
import com.grayvines.roche.data.remote.YOUTUBE_CONSENT_COOKIE
import com.grayvines.roche.ui.shell.formatYoutubeBackfillBanner
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class YoutubeBackfillCoordinatorEdgeCasesTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `PublicWebFetcher validates credentials before canonicalizing and applies YouTube headers to feedXml and headPrefix`() =
        runTest {
            val captured = mutableListOf<Pair<String, Map<String, String>>>()
            val fetcher = PublicWebFetcher { req ->
                captured.add(req.url to req.headers)
                HttpResponse(
                    statusCode = 200,
                    body = "<html><head><title>OK</title></head></html>",
                    headers = mapOf("Content-Type" to "text/html; charset=utf-8"),
                )
            }

            assertTrue(fetcher.fetchFeedXml("https://user:pass@m.youtube.com/@creator").isFailure)
            assertTrue(fetcher.fetchHtml("https://user:pass@m.youtube.com/@creator").isFailure)
            assertTrue(
                fetcher.fetchHtmlHeadPrefix("https://user:pass@m.youtube.com/@creator").isFailure
            )
            assertTrue(captured.isEmpty(), "Credentialed YouTube URL must never reach transport")

            assertTrue(fetcher.fetchFeedXml("https://m.youtube.com/@creator").isSuccess)
            val atomFeedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$EDGE_CHAN_ID"
            assertTrue(fetcher.fetchFeedXml(atomFeedUrl).isSuccess)
            assertTrue(
                fetcher
                    .fetchHtmlHeadPrefix("https://m.youtube.com/channel/$EDGE_CHAN_ID/videos")
                    .isSuccess
            )
            assertTrue(fetcher.fetchHtmlHeadPrefix("https://blog.example.com/post").isSuccess)

            assertEquals("https://www.youtube.com/@creator", captured[0].first)
            assertEquals(YOUTUBE_DESKTOP_USER_AGENT, captured[0].second["User-Agent"])
            assertEquals(YOUTUBE_ACCEPT_LANGUAGE, captured[0].second["Accept-Language"])
            assertEquals(YOUTUBE_CONSENT_COOKIE, captured[0].second["Cookie"])

            assertEquals(atomFeedUrl, captured[1].first)
            assertEquals(EXTERNAL_BROWSER_USER_AGENT, captured[1].second["User-Agent"])
            assertNull(captured[1].second["Cookie"])

            assertEquals("https://www.youtube.com/channel/$EDGE_CHAN_ID/videos", captured[2].first)
            assertEquals(YOUTUBE_DESKTOP_USER_AGENT, captured[2].second["User-Agent"])
            assertEquals(YOUTUBE_ACCEPT_LANGUAGE, captured[2].second["Accept-Language"])
            assertEquals(YOUTUBE_CONSENT_COOKIE, captured[2].second["Cookie"])

            assertEquals("https://blog.example.com/post", captured[3].first)
            assertEquals(EXTERNAL_BROWSER_USER_AGENT, captured[3].second["User-Agent"])
            assertNull(captured[3].second["Cookie"])
        }

    @Test
    fun `resolveFeedExternalUrl and label derive YouTube channel or playlist URLs and canonicalize mobile links`() {
        val chanFeedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$EDGE_CHAN_ID"
        val plFeedUrl = buildYoutubePlaylistFeedUrl(EDGE_PLAYLIST_ID)

        val resolvedChan = resolveFeedExternalUrl(chanFeedUrl, null)
        assertEquals("https://www.youtube.com/channel/$EDGE_CHAN_ID", resolvedChan)
        assertEquals("Open on YouTube ↗", resolveFeedExternalLabel(resolvedChan))

        val resolvedPlFromXmlSite = resolveFeedExternalUrl(plFeedUrl, plFeedUrl)
        assertEquals(
            "https://www.youtube.com/playlist?list=$EDGE_PLAYLIST_ID",
            resolvedPlFromXmlSite,
        )
        assertEquals("Open Playlist on YouTube ↗", resolveFeedExternalLabel(resolvedPlFromXmlSite))

        val resolvedMobileSite =
            resolveFeedExternalUrl(chanFeedUrl, "https://m.youtube.com/@3blue1brown")
        assertEquals("https://www.youtube.com/@3blue1brown", resolvedMobileSite)
        assertEquals("Open on YouTube ↗", resolveFeedExternalLabel(resolvedMobileSite))

        val resolvedUserXmlSite =
            resolveFeedExternalUrl(
                chanFeedUrl,
                "https://www.youtube.com/feeds/videos.xml?user=legacyname",
            )
        assertEquals("https://www.youtube.com/channel/$EDGE_CHAN_ID", resolvedUserXmlSite)

        val resolvedRss =
            resolveFeedExternalUrl("https://blog.example.com/rss.xml", "https://blog.example.com/")
        assertEquals("https://blog.example.com/", resolvedRss)
        assertEquals("Open Feed / Site URL ↗", resolveFeedExternalLabel(resolvedRss))
    }

    @Test
    fun `channel backfill handles 5KB tokens, DB-anchors timestamps across Atom and restart, and preserves null dates`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_edge_db_anchor.preferences_pb")
            val feedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$EDGE_CHAN_ID"
            val feedId = deterministicFeedId(feedUrl)
            val longToken = "T".repeat(5_000)
            val tickClock = AtomicInteger(0)
            val baseNow = Instant.parse("2026-06-01T12:00:00Z")
            val notifier = CountingMutationNotifier()
            try {
                val dao = env.database.dao()
                dao.upsertFeed(FeedRow(feedId, "Anchor Channel", feedUrl, null, "youtube"))
                dao.upsertItem(
                    buildStoredVideo(
                        id = "atom-anchor",
                        feedId = feedId,
                        feedUrl = feedUrl,
                        videoId = "atomAnchor1",
                        publishedAt = "2025-05-20T10:00:00.000Z",
                    ),
                    markDirty = false,
                )

                val transport = HttpTransport { req ->
                    when {
                        req.url == "https://www.youtube.com/channel/$EDGE_CHAN_ID/videos" ->
                            HttpResponse(
                                200,
                                buildChannelHtml(
                                    videos =
                                        listOf(
                                            VideoStub("atomAnchor1", "Atom Anchor", "1 year ago"),
                                            VideoStub(
                                                "backVid0002",
                                                "Older Same Year",
                                                "1 year ago",
                                            ),
                                            VideoStub("noDateVid03", "Undated Video", null),
                                        ),
                                    continuation = longToken,
                                ),
                            )
                        req.method == "POST" && req.body.orEmpty().contains(longToken) ->
                            HttpResponse(
                                200,
                                buildContJson(
                                    videos =
                                        listOf(
                                            VideoStub(
                                                "backVid0004",
                                                "Page 2 Same Year",
                                                "1 year ago",
                                            )
                                        ),
                                    continuation = null,
                                ),
                            )
                        else -> HttpResponse(404, "not found")
                    }
                }
                val coordinator =
                    YoutubeBackfillCoordinator(
                        database = env.database,
                        publicWebFetcher = PublicWebFetcher(transport),
                        localPeerIdProvider = { "local-test" },
                        mutationNotifier = notifier,
                        clock = { baseNow.plusSeconds(tickClock.getAndIncrement() * 30L) },
                        pageDelayMs = 0L,
                        retryDelaysMs = listOf(0L, 0L),
                    )

                val result = coordinator.backfillYoutubeFeed(feedId, maxPages = 3)
                assertEquals(2, result.pagesFetched)
                assertEquals(3, result.inserted)
                assertEquals(1, result.existing)
                assertFalse(result.cursor.hasMore)
                assertNull(result.cursor.oldestPublishedAt)
                assertEquals(1, notifier.count.get())

                val byUrl = dao.getItemsForFeed(feedId, feedUrl).associateBy { it.url }
                assertEquals(
                    "2025-05-20T10:00:00.000Z",
                    byUrl.getValue("https://www.youtube.com/watch?v=atomAnchor1").publishedAt,
                )
                assertEquals(
                    "2025-05-20T09:59:59.000Z",
                    byUrl.getValue("https://www.youtube.com/watch?v=backVid0002").publishedAt,
                )
                assertNull(
                    byUrl.getValue("https://www.youtube.com/watch?v=noDateVid03").publishedAt
                )
                assertEquals(
                    "2025-05-20T09:59:58.000Z",
                    byUrl.getValue("https://www.youtube.com/watch?v=backVid0004").publishedAt,
                )

                // Simulate app restart (cursor = null) where page 1 is already known and page 2 has
                // a new older video
                val restartTransport = HttpTransport { req ->
                    when {
                        req.url == "https://www.youtube.com/channel/$EDGE_CHAN_ID/videos" ->
                            HttpResponse(
                                200,
                                buildChannelHtml(
                                    videos =
                                        listOf(
                                            VideoStub("atomAnchor1", "Atom Anchor", "1 year ago"),
                                            VideoStub(
                                                "backVid0004",
                                                "Page 2 Same Year",
                                                "1 year ago",
                                            ),
                                        ),
                                    continuation = "RESTART_TOK_2",
                                ),
                            )
                        req.method == "POST" ->
                            HttpResponse(
                                200,
                                buildContJson(
                                    videos =
                                        listOf(
                                            VideoStub("restartOld5", "Restart Page 2", "1 year ago")
                                        ),
                                    continuation = null,
                                ),
                            )
                        else -> HttpResponse(404, "not found")
                    }
                }
                val restartCoord =
                    YoutubeBackfillCoordinator(
                        database = env.database,
                        publicWebFetcher = PublicWebFetcher(restartTransport),
                        localPeerIdProvider = { "local-test" },
                        mutationNotifier = notifier,
                        clock = { baseNow },
                        pageDelayMs = 0L,
                        retryDelaysMs = listOf(0L, 0L),
                    )
                val restartRes =
                    restartCoord.backfillYoutubeFeed(feedId, cursor = null, maxPages = 3)
                assertEquals(1, restartRes.inserted)
                val restartOld =
                    dao.getItemsForFeed(feedId, feedUrl).first {
                        it.url == "https://www.youtube.com/watch?v=restartOld5"
                    }
                assertEquals("2025-05-20T09:59:57.000Z", restartOld.publishedAt)
            } finally {
                env.close()
            }
        }

    @Test
    fun `playlist backfill counts linked existing videos as productive and skips channel timestamp clamping`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_edge_playlist_link.preferences_pb")
            val otherFeedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$EDGE_CHAN_ID"
            val otherFeedId = deterministicFeedId(otherFeedUrl)
            val playlistFeedUrl = buildYoutubePlaylistFeedUrl(EDGE_PLAYLIST_ID)
            val playlistFeedId = deterministicFeedId(playlistFeedUrl)
            val notifier = CountingMutationNotifier()
            try {
                val dao = env.database.dao()
                dao.upsertFeed(FeedRow(otherFeedId, "Channel A", otherFeedUrl, null, "youtube"))
                dao.upsertFeed(
                    FeedRow(playlistFeedId, "Playlist", playlistFeedUrl, null, "youtube")
                )
                dao.upsertItem(
                    buildStoredVideo(
                        id = "shared-vid",
                        feedId = otherFeedId,
                        feedUrl = otherFeedUrl,
                        videoId = "sharedPlV01",
                        publishedAt = "2026-01-10T00:00:00.000Z",
                    ),
                    markDirty = false,
                )

                val transport = HttpTransport { req ->
                    if (req.url == "https://www.youtube.com/playlist?list=$EDGE_PLAYLIST_ID") {
                        HttpResponse(
                            200,
                            buildPlaylistHtml(
                                listOf(
                                    VideoStub("sharedPlV01", "Already In Channel A", "1 year ago"),
                                    VideoStub("plNewVid002", "Playlist New 2", "1 year ago"),
                                    VideoStub("plNewVid003", "Playlist New 3", "1 year ago"),
                                )
                            ),
                        )
                    } else {
                        HttpResponse(404, "not found")
                    }
                }
                val coordinator =
                    YoutubeBackfillCoordinator(
                        database = env.database,
                        publicWebFetcher = PublicWebFetcher(transport),
                        localPeerIdProvider = { "local-test" },
                        mutationNotifier = notifier,
                        clock = { Instant.parse("2026-06-01T12:00:00Z") },
                        pageDelayMs = 0L,
                        retryDelaysMs = listOf(0L, 0L),
                    )

                val result = coordinator.backfillYoutubeFeed(playlistFeedId, maxPages = 3)
                assertEquals(2, result.inserted)
                assertEquals(1, result.linked)
                assertEquals(0, result.existing)
                assertEquals("Loaded 3 older videos", formatYoutubeBackfillBanner(result))
                assertTrue(dao.hasCollectionMembership(playlistFeedId, "shared-vid") > 0)

                val plItems =
                    dao.getItemsForFeed(playlistFeedId, playlistFeedUrl).associateBy { it.url }
                assertEquals(
                    plItems.getValue("https://www.youtube.com/watch?v=plNewVid002").publishedAt,
                    plItems.getValue("https://www.youtube.com/watch?v=plNewVid003").publishedAt,
                    "Playlist videos should not undergo channel monotonic clamping",
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun `mid-batch failure notifies local mutations, preserves partial progress, and retries 503`() =
        runTest {
            assertTrue(isRetryableBackfillError(HttpStatusException(503)))
            assertTrue(isRetryableBackfillError(HttpStatusException(429)))
            assertTrue(isRetryableBackfillError(SocketTimeoutException("timeout")))
            assertTrue(isRetryableBackfillError(IOException("reset")))
            assertFalse(isRetryableBackfillError(HttpStatusException(400)))
            assertFalse(isRetryableBackfillError(BotChallengeException(403, "cf")))
            assertFalse(isRetryableBackfillError(SSLHandshakeException("cert")))

            val env = TestRocheEnv(tempDir, "yt_edge_failures.preferences_pb")
            val feedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$EDGE_CHAN_ID"
            val feedId = deterministicFeedId(feedUrl)
            val notifier = CountingMutationNotifier()
            try {
                val dao = env.database.dao()
                dao.upsertFeed(FeedRow(feedId, "Main", feedUrl, null, "youtube"))

                val partialTransport = HttpTransport { req ->
                    if (req.url == "https://www.youtube.com/channel/$EDGE_CHAN_ID/videos") {
                        HttpResponse(
                            200,
                            buildChannelHtml(
                                listOf(VideoStub("partVid0001", "Part 1", "2 days ago")),
                                continuation = "PART_TOK_2",
                            ),
                        )
                    } else {
                        HttpResponse(400, "bad request")
                    }
                }
                val partialCoord =
                    YoutubeBackfillCoordinator(
                        database = env.database,
                        publicWebFetcher = PublicWebFetcher(partialTransport),
                        localPeerIdProvider = { "local-test" },
                        mutationNotifier = notifier,
                        pageDelayMs = 0L,
                        retryDelaysMs = listOf(0L, 0L),
                    )
                val partialRes = partialCoord.backfillYoutubeFeed(feedId, maxPages = 3)
                assertEquals(1, partialRes.inserted)
                assertEquals("PART_TOK_2", partialRes.cursor.continuation)
                assertTrue(partialRes.cursor.hasMore)
                assertEquals(1, notifier.count.get())

                val caughtPartial =
                    runCatching {
                        partialCoord.backfillYoutubeFeed(feedId, cursor = null, maxPages = 3)
                    }
                        .exceptionOrNull() as? YoutubeBackfillPartialFailureException
                assertNotNull(caughtPartial)
                assertEquals("PART_TOK_2", caughtPartial?.progressedCursor?.continuation)

                val attempts = AtomicInteger(0)
                val retryTransport = HttpTransport { req ->
                    when {
                        req.method != "POST" -> HttpResponse(404, "")
                        attempts.incrementAndGet() == 1 -> HttpResponse(503, "try again")
                        else ->
                            HttpResponse(
                                200,
                                buildContJson(
                                    listOf(VideoStub("retryVid002", "Retried", "5 days ago")),
                                    continuation = null,
                                ),
                            )
                    }
                }
                val retryCoord =
                    YoutubeBackfillCoordinator(
                        database = env.database,
                        publicWebFetcher = PublicWebFetcher(retryTransport),
                        localPeerIdProvider = { "local-test" },
                        mutationNotifier = notifier,
                        pageDelayMs = 0L,
                        retryDelaysMs = listOf(0L, 0L),
                    )
                val retryRes =
                    retryCoord.backfillYoutubeFeed(feedId, cursor = partialRes.cursor, maxPages = 3)
                assertEquals(2, attempts.get())
                assertEquals(1, retryRes.inserted)
                assertFalse(retryRes.cursor.hasMore)
            } finally {
                env.close()
            }
        }

    @Test
    fun `stale cursor fingerprint is ignored and mid-run feed URL edit aborts persistence`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_edge_abort_edit.preferences_pb")
            val feedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$EDGE_CHAN_ID"
            val feedId = deterministicFeedId(feedUrl)
            val notifier = CountingMutationNotifier()
            try {
                val dao = env.database.dao()
                dao.upsertFeed(FeedRow(feedId, "Main", feedUrl, null, "youtube"))

                val staleCursor =
                    YoutubeBackfillCursor(
                        continuation = "STALE",
                        apiKey = "KEY",
                        clientVersion = "2.20260401.00.00",
                        hasMore = false,
                        feedUrl =
                            "https://www.youtube.com/feeds/videos.xml?channel_id=UC_OLD_CHANNEL_00000001",
                        includeShorts = false,
                    )
                assertNull(
                    mapOf(feedId to staleCursor)
                        .cursorForFeed(feedId, feedUrl, includeShorts = false)
                )

                val newChanUrl =
                    "https://www.youtube.com/feeds/videos.xml?channel_id=UC_NEW_CHANNEL_00000002"
                val mutatingTransport = HttpTransport { req ->
                    if (req.url == "https://www.youtube.com/channel/$EDGE_CHAN_ID/videos") {
                        dao.updateFeedUrlGraph(feedId = feedId, newFeedUrl = newChanUrl)
                        HttpResponse(
                            200,
                            buildChannelHtml(
                                listOf(VideoStub("wrongChan01", "Old Channel Leak", "1 day ago")),
                                continuation = null,
                            ),
                        )
                    } else {
                        HttpResponse(404, "")
                    }
                }
                val abortCoord =
                    YoutubeBackfillCoordinator(
                        database = env.database,
                        publicWebFetcher = PublicWebFetcher(mutatingTransport),
                        localPeerIdProvider = { "local-test" },
                        mutationNotifier = notifier,
                        pageDelayMs = 0L,
                        retryDelaysMs = listOf(0L, 0L),
                    )
                val abortedRes = abortCoord.backfillYoutubeFeed(feedId, cursor = null, maxPages = 3)
                assertTrue(abortedRes.aborted)
                assertEquals(0, abortedRes.inserted)
                assertTrue(
                    dao.getItemsForFeed(feedId, newChanUrl).none {
                        it.url == "https://www.youtube.com/watch?v=wrongChan01"
                    }
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun `linking a saved Want-to-Read video counts in linked and clamps missing publishedAt`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_edge_wtr_link.preferences_pb")
            val feedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$EDGE_CHAN_ID"
            val feedId = deterministicFeedId(feedUrl)
            val notifier = CountingMutationNotifier()
            try {
                val dao = env.database.dao()
                val repo =
                    mockRepository(
                        env.database,
                        env.settings,
                        transport = HttpTransport { HttpResponse(404, "") },
                    )
                dao.upsertFeed(FeedRow(feedId, "Main Channel", feedUrl, null, "youtube"))
                dao.upsertItem(
                    buildStoredVideo(
                        id = "newer-chan-vid",
                        feedId = feedId,
                        feedUrl = feedUrl,
                        videoId = "newerChan01",
                        publishedAt = "2025-05-20T10:00:00.000Z",
                    ),
                    markDirty = false,
                )
                // Save a video to Want-to-Read (feedId = null, inboxState = "none", publishedAt =
                // null)
                repo.feeds.addUrlToWantToRead(
                    inputUrl = "https://www.youtube.com/watch?v=wtrSavedV02",
                    titleOverride = "Saved WTR Video",
                )

                val transport = HttpTransport { req ->
                    if (req.url == "https://www.youtube.com/channel/$EDGE_CHAN_ID/videos") {
                        HttpResponse(
                            200,
                            buildChannelHtml(
                                listOf(
                                    VideoStub("newerChan01", "Newer", "1 year ago"),
                                    VideoStub("wtrSavedV02", "Saved WTR Video", "1 year ago"),
                                ),
                                continuation = "NEXT_AFTER_WTR",
                            ),
                        )
                    } else {
                        HttpResponse(404, "")
                    }
                }
                val coordinator =
                    YoutubeBackfillCoordinator(
                        database = env.database,
                        publicWebFetcher = PublicWebFetcher(transport),
                        localPeerIdProvider = { "local-test" },
                        mutationNotifier = notifier,
                        clock = { Instant.parse("2026-06-01T12:00:00Z") },
                        pageDelayMs = 0L,
                        retryDelaysMs = listOf(0L, 0L),
                    )

                val result = coordinator.backfillYoutubeFeed(feedId, maxPages = 1)
                assertFalse(result.aborted)
                assertEquals(0, result.inserted)
                assertEquals(1, result.linked)
                assertEquals(1, result.existing)
                assertEquals("Linked 1 existing video", formatYoutubeBackfillBanner(result))

                val linkedItem =
                    dao.getItemsForFeed(feedId, feedUrl).first {
                        it.url == "https://www.youtube.com/watch?v=wtrSavedV02"
                    }
                assertEquals("2025-05-20T09:59:59.000Z", linkedItem.publishedAt)
            } finally {
                env.close()
            }
        }
}

private const val EDGE_CHAN_ID = "UC_x5XG1OV2P6uZZ5FSM9Ttw"
private const val EDGE_PLAYLIST_ID = "PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab"

private data class VideoStub(val id: String, val title: String, val publishedText: String?)

private class CountingMutationNotifier : LocalMutationNotifier {
    val count = AtomicInteger(0)

    override fun notifyLocalMutation() {
        count.incrementAndGet()
    }
}

private fun buildStoredVideo(
    id: String,
    feedId: String,
    feedUrl: String,
    videoId: String,
    publishedAt: String,
): InboxItemRow =
    InboxItemRow(
        id = id,
        feedId = feedId,
        feedUrl = feedUrl,
        feedTitle = "Anchor Channel",
        title = videoId,
        url = "https://www.youtube.com/watch?v=$videoId",
        author = "Anchor Channel",
        summary = null,
        contentText = null,
        contentHtml = null,
        contentType = "video",
        status = "unread",
        inboxState = "unread",
        isFavorite = false,
        isCachedOffline = false,
        publishedAt = publishedAt,
        createdAt = publishedAt,
        readProgress = 0.0,
        thumbnailMediaId = null,
        duration = "10:00",
        readAt = null,
        entryKind = "video",
    )

private fun renderVideoRendererJson(stub: VideoStub): String {
    val pub = stub.publishedText?.let { ""","publishedTimeText":{"simpleText":"$it"}""" }.orEmpty()
    return """{"richItemRenderer":{"content":{"videoRenderer":{"videoId":"${stub.id}","title":{"simpleText":"${stub.title}"}$pub}}}}"""
}

private fun buildChannelHtml(videos: List<VideoStub>, continuation: String?): String {
    val items = buildList {
        videos.forEach { add(renderVideoRendererJson(it)) }
        if (continuation != null) {
            add(
                """{"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"$continuation"}}}}"""
            )
        }
    }
    return """<html><head><script>ytcfg.set({"INNERTUBE_API_KEY":"EDGE_API_KEY","INNERTUBE_CLIENT_VERSION":"2.20260401.00.00"});var ytInitialData = {"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"selected":true,"content":{"richGridRenderer":{"contents":[${items.joinToString(",")}]}}}}]}}};</script></head></html>"""
}

private fun buildContJson(videos: List<VideoStub>, continuation: String?): String {
    val items = buildList {
        videos.forEach { add(renderVideoRendererJson(it)) }
        if (continuation != null) {
            add(
                """{"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"$continuation"}}}}"""
            )
        }
    }
    return """{"onResponseReceivedActions":[{"appendContinuationItemsAction":{"continuationItems":[${items.joinToString(",")}]}}]}"""
}

private fun buildPlaylistHtml(videos: List<VideoStub>): String {
    val items = videos.map { stub ->
        val pub =
            stub.publishedText
                ?.let {
                    ""","metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"$it"}}]}]}}"""
                }
                .orEmpty()
        """{"lockupViewModel":{"contentId":"${stub.id}","contentType":"LOCKUP_CONTENT_TYPE_VIDEO","metadata":{"lockupMetadataViewModel":{"title":{"content":"${stub.title}"}$pub}}}}"""
    }
    return """<html><head><script>var ytInitialData = {"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"selected":true,"content":{"sectionListRenderer":{"contents":[{"itemSectionRenderer":{"contents":[{"playlistVideoListRenderer":{"contents":[${items.joinToString(",")}]}}]}}]}}}}]}}};</script></head></html>"""
}
