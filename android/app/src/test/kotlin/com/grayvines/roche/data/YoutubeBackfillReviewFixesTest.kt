package com.grayvines.roche.data

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.core.EXTERNAL_BROWSER_USER_AGENT
import com.grayvines.roche.core.YOUTUBE_DESKTOP_USER_AGENT
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.extractHostTitle
import com.grayvines.roche.data.feeds.ParsedFeedCandidateItem
import com.grayvines.roche.data.feeds.anchorAndNormalizeChannelVideosInTx
import com.grayvines.roche.data.feeds.buildYoutubeBrowseContUrl
import com.grayvines.roche.data.feeds.buildYoutubeBrowsePostBody
import com.grayvines.roche.data.feeds.isValidYoutubeApiKey
import com.grayvines.roche.data.feeds.isValidYoutubeClientVersion
import com.grayvines.roche.data.feeds.isValidYoutubeContToken
import com.grayvines.roche.data.feeds.parseYoutubeBrowseHtml
import com.grayvines.roche.data.feeds.parseYoutubeContinuationJson
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.YOUTUBE_ACCEPT_LANGUAGE
import com.grayvines.roche.data.remote.YOUTUBE_CONSENT_COOKIE
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import java.io.File
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class YoutubeBackfillReviewFixesTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `parser skips non-JSON ytInitialData match, empty cfg strings, and caps relative time overflow`() {
        val now = Instant.parse("2026-06-01T12:00:00Z")
        val html =
            listOf(
                    """<script>""",
                    """var ytInitialData = JSON.parse("stub");""",
                    """var ytInitialData = {"contents":{"singleColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"selected":true,"content":{"richGridRenderer":{"contents":[""",
                    """{"richItemRenderer":{"content":{"lockupViewModel":{""",
                    """"contentId":"reelShort01","contentType":"LOCKUP_CONTENT_TYPE_VIDEO",""",
                    """"metadata":{"lockupMetadataViewModel":{"title":{"content":"Reel Endpoint Short"},""",
                    """"metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"Premieres Jun 2"}}]}]}}}},""",
                    """"rendererContext":{"commandContext":{"onTap":{"innertubeCommand":{"reelWatchEndpoint":{"videoId":"reelShort01"}}}}}""",
                    """}}}},""",
                    """{"richItemRenderer":{"content":{"lockupViewModel":{""",
                    """"contentId":"badgeShrt02","contentType":"LOCKUP_CONTENT_TYPE_VIDEO",""",
                    """"metadata":{"lockupMetadataViewModel":{"title":{"content":"Badge Style Short"},""",
                    """"metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"LIVE"}}]}]}}}},""",
                    """"contentImage":{"thumbnailViewModel":{"overlays":[{"thumbnailBottomOverlayViewModel":{"badges":[{"thumbnailBadgeViewModel":{"text":"0:45","badgeStyle":"THUMBNAIL_OVERLAY_BADGE_STYLE_SHORTS"}}]}}]}},""",
                    """"rendererContext":{"commandContext":{"onTap":{"innertubeCommand":{"commandMetadata":{"webCommandMetadata":{"url":"/watch?v=badgeShrt02"}}}}}}""",
                    """}}}}""",
                    """]}}}}]}}};""",
                    """ytcfg.set({"INNERTUBE_API_KEY":"","INNERTUBE_CLIENT_VERSION":"   "});""",
                    """ytcfg.set({"INNERTUBE_API_KEY":"bad key!","INNERTUBE_CLIENT_VERSION":"bad/ver"});""",
                    """ytcfg.set({"INNERTUBE_API_KEY":"GOOD_KEY_123","INNERTUBE_CLIENT_VERSION":"2.20260601.00.00"});""",
                    """</script>""",
                )
                .joinToString("\n")

        val page = parseYoutubeBrowseHtml(html, now = now, isPlaylist = true)
        assertEquals("GOOD_KEY_123", page.apiKey)
        assertEquals("2.20260601.00.00", page.clientVersion)
        assertEquals(2, page.videos.size)
        assertTrue(page.videos[0].isShort)
        assertNull(page.videos[0].author)
        assertTrue(page.videos[1].isShort)
        assertNull(page.videos[1].author)
    }

    @Test
    fun `continuation parser skips reload header slot and reads onResponseReceivedEndpoints`() {
        val now = Instant.parse("2026-06-01T12:00:00Z")
        val rawJson =
            listOf(
                    """{"onResponseReceivedActions":[{"reloadContinuationItemsCommand":{"slot":"RELOAD_CONTINUATION_SLOT_HEADER","continuationItems":[""",
                    """{"videoRenderer":{"videoId":"headerSkip1","title":{"simpleText":"Header"}}},""",
                    """{"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"HEADER_BAD_TOKEN"}}}}""",
                    """]}}],"onResponseReceivedEndpoints":[{"appendContinuationItemsAction":{"continuationItems":[""",
                    """{"videoRenderer":{"videoId":"endpointV01","title":{"simpleText":"From Endpoint"},"lengthSeconds":125}},""",
                    """{"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"ENDPOINT_NEXT"}}}}""",
                    """]}}]}""",
                )
                .joinToString("\n")

        val page = parseYoutubeContinuationJson(rawJson, now = now)
        assertEquals(
            listOf("https://www.youtube.com/watch?v=endpointV01"),
            page.videos.map { it.url },
        )
        assertEquals("2:05", page.videos.single().duration)
        assertEquals("ENDPOINT_NEXT", page.continuation)
    }

    @Test
    fun `strict validation guards apiKey, clientVersion, continuation length, and postYoutubeJson port and path`() =
        runTest {
            assertTrue(isValidYoutubeApiKey("AIzaSyA-123_456"))
            assertFalse(isValidYoutubeApiKey("bad key"))
            assertFalse(isValidYoutubeApiKey("a".repeat(257)))

            assertTrue(isValidYoutubeClientVersion("2.20260601.00.00"))
            assertFalse(isValidYoutubeClientVersion("2.0/bad"))
            assertFalse(isValidYoutubeClientVersion("1".repeat(65)))

            assertTrue(isValidYoutubeContToken("a".repeat(5_000)))
            assertTrue(isValidYoutubeContToken("a".repeat(MAX_CONT_TOKEN_LEN)))
            assertFalse(isValidYoutubeContToken("a".repeat(MAX_CONT_TOKEN_LEN + 1)))

            assertThrows(IllegalArgumentException::class.java) {
                buildYoutubeBrowseContUrl("bad&key=1")
            }
            assertThrows(IllegalArgumentException::class.java) {
                buildYoutubeBrowsePostBody("a".repeat(MAX_CONT_TOKEN_LEN + 1))
            }

            val fetcher = PublicWebFetcher { HttpResponse(200, """{"ok":true}""") }
            assertEquals(
                """{"ok":true}""",
                fetcher.postYoutubeJson(
                    "https://www.youtube.com:443/youtubei/v1/browse?key=OK_KEY",
                    "{}",
                ),
            )
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking {
                    fetcher.postYoutubeJson(
                        "https://www.youtube.com:8443/youtubei/v1/browse?key=OK_KEY",
                        "{}",
                    )
                }
            }
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking {
                    fetcher.postYoutubeJson(
                        "https://www.youtube.com/youtubei/v1/other?key=OK_KEY",
                        "{}",
                    )
                }
            }
        }

    @Test
    fun `addUrlToWantToRead preserves YouTube playlist URL instead of rewriting to feed XML`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_save_playlist_url.preferences_pb")
            try {
                val repo =
                    mockRepository(
                        env.database,
                        env.settings,
                        transport = HttpTransport { HttpResponse(404, "") },
                    )
                val playlistUrl = "https://www.youtube.com/playlist?list=$REVIEW_PLAYLIST_ID"
                val result = repo.feeds.addUrlToWantToRead(inputUrl = playlistUrl)
                assertEquals(SavedResourceKind.ITEM, result.kind)
                assertEquals("YouTube Playlist — Saved Entry", result.title)
                assertEquals("YouTube Playlist", extractHostTitle(playlistUrl))

                val saved = env.database.dao().loadAllPreviewItemsForTest().single()
                assertEquals(playlistUrl, saved.url)
            } finally {
                env.close()
            }
        }

    @Test
    fun `manual 0-insert backfill sets autoPaused and deleted feed discards stale in-flight cursor`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(testDispatcher)
            val env =
                TestRocheEnv(
                    tempDir,
                    "yt_backfill_autopause_stale.preferences_pb",
                    dispatchers = testDispatchers(testDispatcher),
                )
            val feedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$REVIEW_CHAN_ID"
            val feedId = deterministicFeedId(feedUrl)
            val enteredBlockedRequest = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val blockNextCall = AtomicBoolean(false)
            val contIndex = AtomicInteger(1)
            val transport = HttpTransport { req ->
                if (blockNextCall.get()) {
                    enteredBlockedRequest.complete(Unit)
                    gate.await()
                }
                when {
                    req.url == "https://www.youtube.com/channel/$REVIEW_CHAN_ID/videos" ->
                        HttpResponse(200, KNOWN_ONLY_PAGE_HTML)
                    req.method == "POST" ->
                        HttpResponse(
                            200,
                            buildKnownOnlyContJson("LOOP_TOKEN_${contIndex.incrementAndGet()}"),
                        )
                    else -> HttpResponse(404, "not found")
                }
            }
            val dao = env.database.dao()
            dao.upsertFeed(FeedRow(feedId, "Main Channel", feedUrl, null, "youtube"))
            dao.upsertItem(buildKnownVideoRow(feedId, feedUrl))
            val viewModel =
                MainViewModel(
                    mockRepository(
                        env.database,
                        env.settings,
                        transport,
                        dispatchers = testDispatchers(testDispatcher),
                    ),
                    env.settings,
                )
            try {
                val job = launch(testDispatcher) { viewModel.inboxState.collect {} }
                viewModel.inboxState.first { state -> state.feeds.any { it.id == feedId } }

                viewModel.dispatch(MainAction.BackfillYoutubeFeed(feedId, silent = false))
                val paused =
                    viewModel.inboxState.first {
                        it.feedBackfillCursors[feedId]?.autoPaused == true
                    }
                assertTrue(paused.feedBackfillCursors[feedId]?.hasMore == true)

                blockNextCall.set(true)
                viewModel.dispatch(MainAction.BackfillYoutubeFeed(feedId, silent = false))
                enteredBlockedRequest.await()
                viewModel.inboxState.first { it.backfillingFeedId == feedId }

                viewModel.dispatch(MainAction.DeleteFeed(feedId))
                viewModel.inboxState.first { state ->
                    state.feeds.none { it.id == feedId } &&
                        state.feedBackfillCursors[feedId] == null
                }

                gate.complete(Unit)
                viewModel.inboxState.first { it.backfillingFeedId == null }
                assertNull(viewModel.inboxState.value.feedBackfillCursors[feedId])
                job.cancel()
            } finally {
                gate.complete(Unit)
                viewModel.playerController.releaseController()
                runBlocking { viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
                env.close()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `PublicWebFetcher sends desktop User-Agent and Accept-Language for YouTube HTML and browse POST`() =
        runTest {
            val captured = mutableMapOf<String, Map<String, String>>()
            val fetcher = PublicWebFetcher { req ->
                captured[req.url] = req.headers
                HttpResponse(200, "<html></html>")
            }

            val channelUrl = "https://www.youtube.com/channel/$REVIEW_CHAN_ID/videos"
            val browseUrl = "https://www.youtube.com/youtubei/v1/browse?key=AIzaKey"
            val blogUrl = "https://example.com/post"
            assertEquals("<html></html>", fetcher.fetchHtml(channelUrl).getOrThrow())
            assertEquals("<html></html>", fetcher.postYoutubeJson(browseUrl, "{}"))
            assertEquals("<html></html>", fetcher.fetchHtml(blogUrl).getOrThrow())

            val ytHeaders = captured.getValue(channelUrl)
            assertEquals(YOUTUBE_DESKTOP_USER_AGENT, ytHeaders["User-Agent"])
            assertFalse(ytHeaders["User-Agent"].orEmpty().contains("Mobile", ignoreCase = true))
            assertFalse(ytHeaders["User-Agent"].orEmpty().contains("Android", ignoreCase = true))
            assertEquals(YOUTUBE_ACCEPT_LANGUAGE, ytHeaders["Accept-Language"])
            assertEquals(YOUTUBE_CONSENT_COOKIE, ytHeaders["Cookie"])

            val postHeaders = captured.getValue(browseUrl)
            assertEquals(YOUTUBE_DESKTOP_USER_AGENT, postHeaders["User-Agent"])
            assertEquals(YOUTUBE_ACCEPT_LANGUAGE, postHeaders["Accept-Language"])
            assertEquals(YOUTUBE_CONSENT_COOKIE, postHeaders["Cookie"])

            val blogHeaders = captured.getValue(blogUrl)
            assertEquals(EXTERNAL_BROWSER_USER_AGENT, blogHeaders["User-Agent"])
            assertNull(blogHeaders["Cookie"])
        }

    @Test
    fun `hex-escaped mobile ytInitialData parses and channel timestamps stay strictly decreasing`() =
        runTest {
            val now = Instant.parse("2026-06-01T12:00:00Z")
            val mobilePage = parseYoutubeBrowseHtml(MOBILE_HEX_ESCAPED_HTML, now = now)
            assertEquals("3Blue1Brown", mobilePage.channelTitle)
            assertEquals(
                listOf("https://www.youtube.com/watch?v=aircAruvnKk"),
                mobilePage.videos.map { it.url },
            )

            val mkItem = { id: String, iso: String? ->
                ParsedFeedCandidateItem(
                    title = id,
                    url = "https://www.youtube.com/watch?v=$id",
                    author = "Chan",
                    publishedAt = iso,
                    summary = "",
                    contentHtml = null,
                    thumbnailUrl = null,
                    contentType = "video",
                )
            }
            val feed =
                FeedRow(
                    id =
                        deterministicFeedId(
                            "https://www.youtube.com/feeds/videos.xml?channel_id=$REVIEW_CHAN_ID"
                        ),
                    title = "Chan",
                    url = "https://www.youtube.com/feeds/videos.xml?channel_id=$REVIEW_CHAN_ID",
                    siteUrl = null,
                    feedType = "youtube",
                )
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val (page1, oldest1) =
                    anchorAndNormalizeChannelVideosInTx(
                        dao = dao,
                        feed = feed,
                        videos =
                            listOf(
                                mkItem("vid00000001", "2025-06-01T12:00:00.000Z"),
                                mkItem("vid00000002", "2025-06-01T12:00:00.000Z"),
                            ),
                        initialOldest = null,
                    )
                val (page2, oldest2) =
                    anchorAndNormalizeChannelVideosInTx(
                        dao = dao,
                        feed = feed,
                        videos =
                            listOf(
                                mkItem("vid00000003", "2025-06-01T12:00:15.000Z"),
                                mkItem("vid00000004", "2024-06-01T12:00:15.000Z"),
                            ),
                        initialOldest = oldest1,
                    )
                assertEquals("2025-06-01T12:00:00.000Z", page1[0].publishedAt)
                assertEquals("2025-06-01T11:59:59.000Z", page1[1].publishedAt)
                assertEquals("2025-06-01T11:59:58.000Z", page2[0].publishedAt)
                assertEquals("2024-06-01T12:00:15.000Z", page2[1].publishedAt)
                assertEquals(Instant.parse("2024-06-01T12:00:15Z"), oldest2)
            }
        }
}

private const val MAX_CONT_TOKEN_LEN = 32_768
private const val REVIEW_CHAN_ID = "UC_x5XG1OV2P6uZZ5FSM9Ttw"
private const val REVIEW_PLAYLIST_ID = "PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab"
private val MOBILE_HEX_ESCAPED_HTML =
    listOf(
            """<html><body><script>""",
            """var ytInitialData = '\x7b\x22metadata\x22:\x7b\x22channelMetadataRenderer\x22:""",
            """\x7b\x22title\x22:\x223Blue1Brown\x22\x7d\x7d,\x22contents\x22:\x7b""",
            """\x22singleColumnBrowseResultsRenderer\x22:\x7b\x22tabs\x22:[\x7b\x22tabRenderer\x22:""",
            """\x7b\x22selected\x22:true,\x22content\x22:\x7b\x22richGridRenderer\x22:""",
            """\x7b\x22contents\x22:[\x7b\x22richItemRenderer\x22:\x7b\x22content\x22:""",
            """\x7b\x22videoRenderer\x22:\x7b\x22videoId\x22:\x22aircAruvnKk\x22,""",
            """\x22title\x22:\x7b\x22simpleText\x22:\x22Essence\x22\x7d\x7d\x7d\x7d\x7d]""",
            """\x7d\x7d\x7d\x7d]\x7d\x7d\x7d';""",
            """</script></body></html>""",
        )
        .joinToString("")

private fun buildKnownVideoRow(feedId: String, feedUrl: String): InboxItemRow =
    InboxItemRow(
        id = "known-1",
        feedId = feedId,
        feedUrl = feedUrl,
        feedTitle = "Main Channel",
        title = "Already Known",
        url = "https://www.youtube.com/watch?v=knownVid001",
        author = "Main Channel",
        summary = null,
        contentText = null,
        contentHtml = null,
        contentType = "video",
        status = "unread",
        inboxState = "unread",
        isFavorite = false,
        isCachedOffline = false,
        publishedAt = "2026-05-01T00:00:00.000Z",
        createdAt = "2026-05-01T00:00:00.000Z",
        readProgress = 0.0,
        thumbnailMediaId = null,
        duration = "5:00",
        readAt = null,
        entryKind = "video",
    )

private val KNOWN_ONLY_PAGE_HTML =
    listOf(
            """<html><head><script>""",
            """ytcfg.set({"INNERTUBE_API_KEY":"KEY_LOOP","INNERTUBE_CLIENT_VERSION":"2.20260601.00.00"});""",
            """var ytInitialData = {"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"selected":true,"content":{"richGridRenderer":{"contents":[""",
            """{"richItemRenderer":{"content":{"lockupViewModel":{"contentId":"knownVid001","contentType":"LOCKUP_CONTENT_TYPE_VIDEO","metadata":{"lockupMetadataViewModel":{"title":{"content":"Already Known"}}}}}}},""",
            """{"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"LOOP_TOKEN_1"}}}}""",
            """]}}}}]}}};""",
            """</script></head></html>""",
        )
        .joinToString("\n")

private fun buildKnownOnlyContJson(nextToken: String): String =
    listOf(
            """{"onResponseReceivedActions":[{"appendContinuationItemsAction":{"continuationItems":[""",
            """{"richItemRenderer":{"content":{"lockupViewModel":{"contentId":"knownVid001","contentType":"LOCKUP_CONTENT_TYPE_VIDEO","metadata":{"lockupMetadataViewModel":{"title":{"content":"Already Known"}}}}}}},""",
            """{"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"$nextToken"}}}}""",
            """]}}]}""",
        )
        .joinToString("\n")
