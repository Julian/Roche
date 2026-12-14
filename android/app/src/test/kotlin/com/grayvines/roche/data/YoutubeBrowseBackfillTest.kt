package com.grayvines.roche.data

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.core.buildYoutubePlaylistFeedUrl
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.extractHostTitle
import com.grayvines.roche.core.extractYoutubePlaylistId
import com.grayvines.roche.core.inferFeedTypeWireValue
import com.grayvines.roche.core.isLikelyFeedUrl
import com.grayvines.roche.core.isValidYoutubePlaylistId
import com.grayvines.roche.core.isYoutubeChannelOrFeed
import com.grayvines.roche.data.feeds.YoutubeBackfillCursor
import com.grayvines.roche.data.feeds.buildYoutubeBrowseContUrl
import com.grayvines.roche.data.feeds.discoverFeedFromUrl
import com.grayvines.roche.data.feeds.extractYtInitialDataJson
import com.grayvines.roche.data.feeds.normalizeUserSubmittedUrl
import com.grayvines.roche.data.feeds.parseRelativeYoutubeTime
import com.grayvines.roche.data.feeds.parseYoutubeBrowseHtml
import com.grayvines.roche.data.feeds.parseYoutubeContinuationJson
import com.grayvines.roche.data.feeds.validateEditedFeedUrl
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.updateFeedUrlGraph
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.YOUTUBE_CONSENT_COOKIE
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.ui.inbox.canBackfillYoutubeScope
import com.grayvines.roche.ui.inbox.shouldAutoBackfillYoutube
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import java.io.File
import java.time.Instant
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
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class YoutubeBrowseBackfillTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `playlist URL classification and normalization match Rust parity while watch URL stays video`() =
        runTest {
            val playlistUrl = "https://www.youtube.com/playlist?list=$PLAYLIST_ID"
            val feedUrl = "https://www.youtube.com/feeds/videos.xml?playlist_id=$PLAYLIST_ID"
            val watchInList = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=$PLAYLIST_ID"

            assertTrue(isValidYoutubePlaylistId(PLAYLIST_ID))
            assertFalse(isValidYoutubePlaylistId("a"))
            assertFalse(isValidYoutubePlaylistId("PL invalid"))
            assertEquals(PLAYLIST_ID, extractYoutubePlaylistId(playlistUrl))
            assertEquals(PLAYLIST_ID, extractYoutubePlaylistId(feedUrl))
            assertEquals(
                PLAYLIST_ID,
                extractYoutubePlaylistId("youtube.com/playlist?list=$PLAYLIST_ID"),
            )
            assertNull(extractYoutubePlaylistId(watchInList))
            assertEquals(feedUrl, buildYoutubePlaylistFeedUrl(PLAYLIST_ID))

            assertTrue(isYoutubeChannelOrFeed(playlistUrl))
            assertTrue(isLikelyFeedUrl(playlistUrl))
            assertEquals("youtube", inferFeedTypeWireValue(playlistUrl))
            assertFalse(isLikelyFeedUrl(watchInList))
            assertFalse(isYoutubeChannelOrFeed(watchInList))

            assertEquals(feedUrl, normalizeUserSubmittedUrl(playlistUrl))
            assertEquals(watchInList, normalizeUserSubmittedUrl(watchInList))
            assertEquals(feedUrl, validateEditedFeedUrl(playlistUrl, FeedType.YOUTUBE))

            val fetcher = PublicWebFetcher { req ->
                if (req.url == feedUrl) {
                    HttpResponse(200, SAMPLE_PLAYLIST_ATOM)
                } else {
                    HttpResponse(404, "")
                }
            }
            val discovered = discoverFeedFromUrl(fetcher, playlistUrl).getOrThrow()
            assertEquals(feedUrl, discovered.feedUrl)
            assertEquals("Linear Algebra", discovered.siteTitle)
        }

    @Test
    fun `lockupViewModel channel and playlist HTML parsing handles brace balance, durations, dates, and shorts`() {
        val now = Instant.parse("2026-06-01T12:00:00Z")
        val extracted = extractYtInitialDataJson(SAMPLE_CHANNEL_HTML)
        assertNotNull(extracted)
        assertTrue(extracted!!.contains("Brace }; inside title"))

        val channelPage = parseYoutubeBrowseHtml(SAMPLE_CHANNEL_HTML, now = now, isPlaylist = false)
        assertEquals("TEST_API_KEY", channelPage.apiKey)
        assertEquals("2.20260515.01.00", channelPage.clientVersion)
        assertEquals("CONT_TOKEN_PAGE_2", channelPage.continuation)
        assertEquals(2, channelPage.videos.size)

        val longVid = channelPage.videos[0]
        assertEquals("https://www.youtube.com/watch?v=vidLockup01", longVid.url)
        assertEquals("Brace }; inside title", longVid.title)
        assertEquals("13:39", longVid.duration)
        assertEquals("2026-05-18T12:00:00.000Z", longVid.publishedAt)
        assertEquals("https://i.ytimg.com/vi/vidLockup01/maxresdefault.jpg", longVid.thumbnailUrl)
        assertFalse(longVid.isShort)

        val shortVid = channelPage.videos[1]
        assertEquals("https://www.youtube.com/watch?v=shortLock02", shortVid.url)
        assertTrue(shortVid.isShort)

        val playlistPage =
            parseYoutubeBrowseHtml(SAMPLE_PLAYLIST_HTML, now = now, isPlaylist = true)
        assertEquals(1, playlistPage.videos.size)
        val plVid = playlistPage.videos.single()
        assertEquals("3Blue1Brown", plVid.author)
        assertEquals("1:02:05", plVid.duration)
        assertEquals("2026-05-28T12:00:00.000Z", plVid.publishedAt)
        assertEquals("https://i.ytimg.com/vi/plVid000001/hqdefault.jpg", plVid.thumbnailUrl)

        assertEquals("2026-05-18T12:00:00.000Z", parseRelativeYoutubeTime("2w ago", now))
        assertEquals("2026-03-03T12:00:00.000Z", parseRelativeYoutubeTime("3 months ago", now))
        assertEquals("2025-06-01T12:00:00.000Z", parseRelativeYoutubeTime("1 year ago", now))
    }

    @Test
    fun `legacy videoRenderer, continuation JSON, and postYoutubeJson host guard work`() = runTest {
        val now = Instant.parse("2026-06-01T12:00:00Z")
        val legacyPage = parseYoutubeBrowseHtml(SAMPLE_LEGACY_HTML, now = now)
        assertEquals(2, legacyPage.videos.size)
        assertEquals("https://www.youtube.com/watch?v=legacyVid01", legacyPage.videos[0].url)
        assertEquals("8:15", legacyPage.videos[0].duration)
        assertFalse(legacyPage.videos[0].isShort)
        assertTrue(legacyPage.videos[1].isShort)

        val contPage = parseYoutubeContinuationJson(SAMPLE_CONTINUATION_JSON, now = now)
        assertEquals(1, contPage.videos.size)
        assertEquals("https://www.youtube.com/watch?v=olderVid003", contPage.videos.single().url)
        assertEquals("24:10", contPage.videos.single().duration)
        assertNull(contPage.continuation)

        var capturedMethod: String? = null
        var capturedContentType: String? = null
        var capturedCookie: String? = null
        val fetcher = PublicWebFetcher { req ->
            capturedMethod = req.method
            capturedContentType = req.headers["Content-Type"]
            capturedCookie = req.headers["Cookie"]
            HttpResponse(200, """{"ok":true}""")
        }
        val body = fetcher.postYoutubeJson(buildYoutubeBrowseContUrl("KEY1"), """{"a":1}""")
        assertEquals("""{"ok":true}""", body)
        assertEquals("POST", capturedMethod)
        assertEquals("application/json", capturedContentType)
        assertEquals(YOUTUBE_CONSENT_COOKIE, capturedCookie)

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                fetcher.postYoutubeJson("https://evil.example.com/youtubei/v1/browse", "{}")
            }
        }
    }

    @Test
    fun `backfillYoutubeFeed preserves Atom publishedAt and dismissed state, fills duration, and inserts older videos`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_backfill_e2e.preferences_pb")
            val feedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_ID"
            val feedId = deterministicFeedId(feedUrl)
            val transport = buildChannelBackfillTransport()
            try {
                val dao = env.database.dao()
                val repo = mockRepository(env.database, env.settings, transport = transport)
                dao.upsertFeed(
                    FeedRow(feedId, "Main Channel", feedUrl, null, "youtube", includeShorts = false)
                )

                val existingId = "existing-atom-vid"
                dao.upsertItem(
                    buildExistingAtomVideo(existingId, feedId, feedUrl),
                    markDirty = false,
                )
                val hlcBefore = dao.getEntryById(existingId)!!.hlc

                val result =
                    repo.feeds.backfillYoutubeFeed(
                        feedId = feedId,
                        maxPages = 3,
                        skipKnownPages = true,
                    )
                assertEquals(2, result.pagesFetched)
                assertEquals(1, result.inserted)
                assertEquals(1, result.existing)
                assertEquals(1, result.skippedShorts)
                assertFalse(result.cursor.hasMore)

                val existingAfter = dao.getItemById(existingId)!!
                assertEquals("2026-05-19T14:22:33.000Z", existingAfter.publishedAt)
                assertEquals("dismissed", existingAfter.inboxState)
                assertEquals("2026-05-20T09:00:00.000Z", existingAfter.readAt)
                assertEquals("13:39", existingAfter.duration)
                val existingEntry = dao.getEntryById(existingId)!!
                assertTrue(existingEntry.isLocalDirty)
                assertNotEquals(hlcBefore, existingEntry.hlc)

                val allItems = dao.getItemsForFeed(feedId, feedUrl)
                assertEquals(2, allItems.size)
                val older = allItems.first {
                    it.url == "https://www.youtube.com/watch?v=olderVid003"
                }
                assertEquals("unread", older.inboxState)
                assertEquals("24:10", older.duration)
                assertTrue(dao.getEntryById(older.id)!!.isLocalDirty)
                assertTrue(dao.hasCollectionMembership(feedId, older.id) > 0)
                assertTrue(dao.getIdentifiersForEntry(older.id).any { it.scheme == "url" })
            } finally {
                env.close()
            }
        }

    @Test
    fun `MainViewModel BackfillYoutubeFeed updates cursor state and status banner`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val env = TestRocheEnv(tempDir, "yt_backfill_vm.preferences_pb")
        val feedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_ID"
        val feedId = deterministicFeedId(feedUrl)
        val repo =
            mockRepository(env.database, env.settings, transport = buildChannelBackfillTransport())
        env.database.dao().upsertFeed(FeedRow(feedId, "Main Channel", feedUrl, null, "youtube"))
        val viewModel = MainViewModel(repo, env.settings)
        try {
            val inboxJob = launch(UnconfinedTestDispatcher()) { viewModel.inboxState.collect {} }
            val shellJob = launch(UnconfinedTestDispatcher()) { viewModel.shellState.collect {} }
            viewModel.inboxState.first { state -> state.feeds.any { it.id == feedId } }

            viewModel.dispatch(MainAction.BackfillYoutubeFeed(feedId))
            viewModel.shellState.first { it.statusBanner == "Loaded 2 older videos" }
            val loaded =
                viewModel.inboxState.first {
                    it.backfillingFeedId == null && it.feedBackfillCursors[feedId]?.hasMore == false
                }
            assertNull(loaded.backfillingFeedId)
            assertEquals(false, loaded.feedBackfillCursors[feedId]?.hasMore)

            viewModel.dispatch(MainAction.BackfillYoutubeFeed(feedId))
            val exhausted =
                viewModel.shellState.first { it.statusBanner == "All available videos loaded" }
            assertEquals("All available videos loaded", exhausted.statusBanner)
            inboxJob.cancel()
            shellJob.cancel()
        } finally {
            viewModel.playerController.releaseController()
            runBlocking { viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
            env.close()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `shouldAutoBackfillYoutube enforces feed type, threshold, in-flight, hasMore, lastFailed, and autoPaused guards`() {
        val ytUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_ID"
        val ytFeed = FeedItem("f1", "YT", ytUrl, null, FeedType.YOUTUBE, unreadCount = 0)
        val rssFeed =
            FeedItem(
                "f2",
                "Blog",
                "https://example.com/rss.xml",
                null,
                FeedType.RSS,
                unreadCount = 0,
            )
        val exhausted = YoutubeBackfillCursor(null, null, null, hasMore = false)
        val failed = YoutubeBackfillCursor("t", "k", "v", hasMore = true, lastFailed = true)
        val paused = YoutubeBackfillCursor("t", "k", "v", hasMore = true, autoPaused = true)

        assertTrue(shouldAutoBackfillYoutube(ytFeed, 7, 10, null, null))
        assertFalse(shouldAutoBackfillYoutube(ytFeed, 6, 10, null, null))
        assertFalse(shouldAutoBackfillYoutube(rssFeed, 9, 10, null, null))
        assertFalse(shouldAutoBackfillYoutube(ytFeed, 9, 10, "f1", null))
        assertFalse(shouldAutoBackfillYoutube(ytFeed, 9, 10, null, exhausted))
        assertFalse(shouldAutoBackfillYoutube(ytFeed, 9, 10, null, failed))
        assertFalse(shouldAutoBackfillYoutube(ytFeed, 9, 10, null, paused))
    }

    @Test
    fun `shouldAutoBackfillYoutube rejects FINISHED, ARCHIVED, tag, and initial loading scopes`() {
        val ytUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_ID"
        val ytFeed = FeedItem("f1", "YT", ytUrl, null, FeedType.YOUTUBE, unreadCount = 0)

        assertTrue(
            shouldAutoBackfillYoutube(ytFeed, 9, 10, null, null, activeFilter = InboxFilter.ALL)
        )
        assertTrue(
            shouldAutoBackfillYoutube(
                ytFeed,
                9,
                10,
                null,
                null,
                activeFormatFilter = InboxFormatFilter.VIDEOS,
            )
        )
        assertFalse(
            shouldAutoBackfillYoutube(
                ytFeed,
                9,
                10,
                null,
                null,
                activeFilter = InboxFilter.FINISHED,
            )
        )
        assertFalse(
            shouldAutoBackfillYoutube(
                ytFeed,
                9,
                10,
                null,
                null,
                activeFilter = InboxFilter.ARCHIVED,
            )
        )
        assertFalse(
            shouldAutoBackfillYoutube(
                ytFeed,
                9,
                10,
                null,
                null,
                activeFormatFilter = InboxFormatFilter.ARTICLES,
            )
        )
        assertFalse(shouldAutoBackfillYoutube(ytFeed, 9, 10, null, null, selectedTag = "math"))
        assertFalse(shouldAutoBackfillYoutube(ytFeed, 9, 10, null, null, isInitialLoading = true))
        assertFalse(canBackfillYoutubeScope(ytFeed, InboxFilter.FINISHED, null, false))
        assertFalse(canBackfillYoutubeScope(ytFeed, InboxFilter.UNREAD, "ml", false))
    }

    @Test
    fun `silent auto-backfill omits snackbar on success, sets lastFailed on error, and retries manually`() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher())
            val env = TestRocheEnv(tempDir, "yt_backfill_silent.preferences_pb")
            val feedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_ID"
            val feedId = deterministicFeedId(feedUrl)
            var failFirst = true
            val transport = HttpTransport { req ->
                if (failFirst) {
                    HttpResponse(503, "unavailable")
                } else {
                    buildChannelBackfillTransport().execute(req)
                }
            }
            val repo = mockRepository(env.database, env.settings, transport = transport)
            env.database.dao().upsertFeed(FeedRow(feedId, "Main Channel", feedUrl, null, "youtube"))
            val viewModel = MainViewModel(repo, env.settings)
            try {
                val inboxJob =
                    launch(UnconfinedTestDispatcher()) { viewModel.inboxState.collect {} }
                val shellJob =
                    launch(UnconfinedTestDispatcher()) { viewModel.shellState.collect {} }
                viewModel.inboxState.first { state -> state.feeds.any { it.id == feedId } }

                viewModel.dispatch(MainAction.BackfillYoutubeFeed(feedId, silent = true))
                viewModel.inboxState.first { it.feedBackfillCursors[feedId]?.lastFailed == true }
                val failedShell =
                    viewModel.shellState.first {
                        it.statusBanner.orEmpty().startsWith("Could not load older videos")
                    }
                assertTrue(
                    failedShell.statusBanner.orEmpty().startsWith("Could not load older videos")
                )

                failFirst = false
                viewModel.dispatch(MainAction.BackfillYoutubeFeed(feedId, silent = true))
                assertTrue(
                    viewModel.inboxState.value.feedBackfillCursors[feedId]?.lastFailed == true
                )

                viewModel.dispatch(MainAction.BackfillYoutubeFeed(feedId, silent = false))
                val retried =
                    viewModel.inboxState.first { it.feedBackfillCursors[feedId]?.hasMore == false }
                assertFalse(retried.feedBackfillCursors[feedId]?.lastFailed == true)
                val retriedShell =
                    viewModel.shellState.first { it.statusBanner == "Loaded 2 older videos" }
                assertEquals("Loaded 2 older videos", retriedShell.statusBanner)
                inboxJob.cancel()
                shellJob.cancel()
            } finally {
                viewModel.playerController.releaseController()
                runBlocking { viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
                env.close()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `silent auto-backfill loads older videos without showing a status banner`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val env = TestRocheEnv(tempDir, "yt_backfill_silent_ok.preferences_pb")
        val feedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_ID"
        val feedId = deterministicFeedId(feedUrl)
        val repo =
            mockRepository(env.database, env.settings, transport = buildChannelBackfillTransport())
        env.database.dao().upsertFeed(FeedRow(feedId, "Main Channel", feedUrl, null, "youtube"))
        val viewModel = MainViewModel(repo, env.settings)
        try {
            val inboxJob = launch(UnconfinedTestDispatcher()) { viewModel.inboxState.collect {} }
            val shellJob = launch(UnconfinedTestDispatcher()) { viewModel.shellState.collect {} }
            viewModel.inboxState.first { state -> state.feeds.any { it.id == feedId } }

            viewModel.dispatch(MainAction.BackfillYoutubeFeed(feedId, silent = true))
            viewModel.inboxState.first { it.feedBackfillCursors[feedId]?.hasMore == false }
            assertNull(viewModel.shellState.value.statusBanner)
            assertEquals(2, env.database.dao().getItemsForFeed(feedId, feedUrl).size)
            inboxJob.cancel()
            shellJob.cancel()
        } finally {
            viewModel.playerController.releaseController()
            runBlocking { viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
            env.close()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `playlist backfill fetches playlist page and stores per-video channel author`() = runTest {
        val env = TestRocheEnv(tempDir, "yt_playlist_backfill.preferences_pb")
        val feedUrl = buildYoutubePlaylistFeedUrl(PLAYLIST_ID)
        val feedId = deterministicFeedId(feedUrl)
        val transport = HttpTransport { req ->
            if (req.url == "https://www.youtube.com/playlist?list=$PLAYLIST_ID") {
                HttpResponse(200, SAMPLE_PLAYLIST_HTML)
            } else {
                HttpResponse(404, "not found")
            }
        }
        try {
            val dao = env.database.dao()
            val repo = mockRepository(env.database, env.settings, transport = transport)
            dao.upsertFeed(FeedRow(feedId, "Linear Algebra", feedUrl, null, "youtube"))

            val result = repo.feeds.backfillYoutubeFeed(feedId = feedId, maxPages = 3)
            assertEquals(1, result.pagesFetched)
            assertEquals(1, result.inserted)
            assertFalse(result.cursor.hasMore)

            val item = dao.getItemsForFeed(feedId, feedUrl).single()
            assertEquals("https://www.youtube.com/watch?v=plVid000001", item.url)
            assertEquals("3Blue1Brown", item.author)
            assertEquals("1:02:05", item.duration)
        } finally {
            env.close()
        }
    }

    @Test
    fun `lockupViewModel rejects non-video content types and channel or playlist nav URLs`() {
        val now = Instant.parse("2026-06-01T12:00:00Z")
        val page = parseYoutubeBrowseHtml(SAMPLE_NON_VIDEO_LOCKUPS_HTML, now = now)
        assertEquals(
            listOf("https://www.youtube.com/watch?v=realVideo01"),
            page.videos.map { it.url },
        )
    }

    @Test
    fun `desktop richGridRow wrapped videos and playlist sibling continuations are handled accurately`() {
        val now = Instant.parse("2026-06-01T12:00:00Z")
        val rowPage = parseYoutubeBrowseHtml(SAMPLE_RICH_GRID_ROW_HTML, now = now)
        assertEquals(
            listOf(
                "https://www.youtube.com/watch?v=gridRowVid1",
                "https://www.youtube.com/watch?v=gridRowVid2",
            ),
            rowPage.videos.map { it.url },
        )
        assertEquals("ROW_NEXT_TOKEN", rowPage.continuation)

        val playlistPage =
            parseYoutubeBrowseHtml(
                SAMPLE_PLAYLIST_WITH_RECOMMENDED_HTML,
                now = now,
                isPlaylist = true,
                defaultAuthor = "My Playlist",
            )
        assertEquals(
            listOf("https://www.youtube.com/watch?v=plRealVid01"),
            playlistPage.videos.map { it.url },
        )
        assertNull(playlistPage.videos.single().author)
        assertTrue(playlistPage.videos.single().authors.isEmpty())
        assertNull(playlistPage.continuation)
        assertEquals("YouTube Playlist", extractHostTitle(buildYoutubePlaylistFeedUrl(PLAYLIST_ID)))
    }

    @Test
    fun `editing a YouTube channel feed URL to a playlist clears stale youtube channel identifier`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_edit_chan_to_pl.preferences_pb")
            try {
                val dao = env.database.dao()
                val channelUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_ID"
                val playlistUrl = buildYoutubePlaylistFeedUrl(PLAYLIST_ID)
                val feedId = deterministicFeedId(channelUrl)
                dao.upsertFeed(FeedRow(feedId, "My Channel", channelUrl, null, "youtube"))
                assertTrue(
                    dao.getIdentifiersForEntry(feedId).any {
                        it.scheme == "youtube" && it.value == CHAN_ID
                    }
                )

                val changed = dao.updateFeedUrlGraph(feedId = feedId, newFeedUrl = playlistUrl)
                assertTrue(changed)
                val identsAfter = dao.getIdentifiersForEntry(feedId)
                assertFalse(identsAfter.any { it.scheme == "youtube" })
                assertTrue(identsAfter.any { it.scheme == "feed_url" })
            } finally {
                env.close()
            }
        }

    private fun buildExistingAtomVideo(
        existingId: String,
        feedId: String,
        feedUrl: String,
    ): InboxItemRow =
        InboxItemRow(
            id = existingId,
            feedId = feedId,
            feedUrl = feedUrl,
            feedTitle = "Main Channel",
            title = "Brace }; inside title",
            url = "https://www.youtube.com/watch?v=vidLockup01",
            author = "Main Channel",
            summary = "Exact Atom summary",
            contentText = null,
            contentHtml = "<p>Exact Atom summary</p>",
            contentType = "video",
            status = "archived",
            inboxState = "dismissed",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-05-19T14:22:33.000Z",
            createdAt = "2026-05-19T15:00:00.000Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
            readAt = "2026-05-20T09:00:00.000Z",
            entryKind = "video",
        )

    private fun buildChannelBackfillTransport(): HttpTransport = HttpTransport { req ->
        when {
            req.url == "https://www.youtube.com/channel/$CHAN_ID/videos" ->
                HttpResponse(200, SAMPLE_CHANNEL_HTML)
            req.url == "https://www.youtube.com/youtubei/v1/browse?key=TEST_API_KEY" &&
                req.method == "POST" -> HttpResponse(200, SAMPLE_CONTINUATION_JSON)
            else -> HttpResponse(404, "not found")
        }
    }
}

private const val CHAN_ID = "UC_x5XG1OV2P6uZZ5FSM9Ttw"
private const val PLAYLIST_ID = "PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab"

private val SAMPLE_PLAYLIST_ATOM =
    listOf(
            """<?xml version="1.0" encoding="UTF-8"?>""",
            """<feed xmlns="http://www.w3.org/2005/Atom"><title>Linear Algebra</title></feed>""",
        )
        .joinToString("\n")

private val SAMPLE_CHANNEL_HTML =
    listOf(
            """<html><head><script>""",
            """ytcfg.set({"INNERTUBE_API_KEY":"TEST_API_KEY","INNERTUBE_CLIENT_VERSION":"2.20260515.01.00"});""",
            """var ytInitialData = {"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"selected":true,"content":{"richGridRenderer":{"contents":[""",
            """{"richItemRenderer":{"content":{"lockupViewModel":{""",
            """"contentId":"vidLockup01","contentType":"LOCKUP_CONTENT_TYPE_VIDEO",""",
            """"metadata":{"lockupMetadataViewModel":{"title":{"content":"Brace }; inside title"},""",
            """"metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"12K views"}},{"accessibilityLabel":"2 weeks ago","text":{"content":"2w ago"}}]}]}}}},""",
            """"contentImage":{"thumbnailViewModel":{"image":{"sources":[""",
            """{"url":"https://i.ytimg.com/vi/vidLockup01/hqdefault.jpg","width":480},""",
            """{"url":"https://i.ytimg.com/vi/vidLockup01/maxresdefault.jpg","width":1280}""",
            """]},"overlays":[{"thumbnailBottomOverlayViewModel":{"badges":[{"thumbnailBadgeViewModel":{"text":"13:39"}}]}}]}},""",
            """"rendererContext":{"commandContext":{"onTap":{"innertubeCommand":{"commandMetadata":{"webCommandMetadata":{"url":"/watch?v=vidLockup01"}}}}}}""",
            """}}}},""",
            """{"richItemRenderer":{"content":{"lockupViewModel":{""",
            """"contentId":"shortLock02","contentType":"LOCKUP_CONTENT_TYPE_SHORT",""",
            """"metadata":{"lockupMetadataViewModel":{"title":{"content":"Fast Short"}}},""",
            """"rendererContext":{"commandContext":{"onTap":{"innertubeCommand":{"commandMetadata":{"webCommandMetadata":{"url":"/shorts/shortLock02"}}}}}}""",
            """}}}},""",
            """{"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"CONT_TOKEN_PAGE_2"}}}}""",
            """]}}}}]}}};""",
            """</script></head></html>""",
        )
        .joinToString("\n")

private val SAMPLE_PLAYLIST_HTML =
    listOf(
            """<html><head><script>""",
            """var ytInitialData = {"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"selected":true,"content":{"sectionListRenderer":{"contents":[{"itemSectionRenderer":{"contents":[{"playlistVideoListRenderer":{"contents":[""",
            """{"lockupViewModel":{""",
            """"contentId":"plVid000001","contentType":"LOCKUP_CONTENT_TYPE_VIDEO",""",
            """"metadata":{"lockupMetadataViewModel":{"title":{"content":"Essence of Linear Algebra"},""",
            """"image":{"decoratedAvatarViewModel":{"a11yLabel":"Go to channel 3Blue1Brown"}},""",
            """"metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"Streamed 4 days ago"}}]}]}}}},""",
            """"contentImage":{"thumbnailViewModel":{"image":{"sources":[]},""",
            """"overlays":[{"thumbnailBottomOverlayViewModel":{"badges":[{"thumbnailBadgeViewModel":{"text":"1:02:05"}}]}}]}}""",
            """}}""",
            """]}}]}}]}}}}]}}};""",
            """</script></head></html>""",
        )
        .joinToString("\n")

private val SAMPLE_LEGACY_HTML =
    listOf(
            """<html><head><script>""",
            """var ytInitialData = {"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"selected":true,"content":{"richGridRenderer":{"contents":[""",
            """{"richItemRenderer":{"content":{"videoRenderer":{""",
            """"videoId":"legacyVid01","title":{"runs":[{"text":"Legacy Talk"}]},""",
            """"publishedTimeText":{"simpleText":"5 days ago"},"lengthText":{"simpleText":"8:15"},""",
            """"navigationEndpoint":{"commandMetadata":{"webCommandMetadata":{"url":"/watch?v=legacyVid01"}}}""",
            """}}}},""",
            """{"richItemRenderer":{"content":{"videoRenderer":{""",
            """"videoId":"legacyShrt2","title":{"simpleText":"Legacy Short"},""",
            """"navigationEndpoint":{"commandMetadata":{"webCommandMetadata":{"url":"/shorts/legacyShrt2"}}}""",
            """}}}}""",
            """]}}}}]}}};""",
            """</script></head></html>""",
        )
        .joinToString("\n")

private val SAMPLE_CONTINUATION_JSON =
    listOf(
            """{"onResponseReceivedActions":[{"appendContinuationItemsAction":{"continuationItems":[""",
            """{"richItemRenderer":{"content":{"lockupViewModel":{""",
            """"contentId":"olderVid003","contentType":"LOCKUP_CONTENT_TYPE_VIDEO",""",
            """"metadata":{"lockupMetadataViewModel":{"title":{"content":"Older Deep Dive"},""",
            """"metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"3 months ago"}}]}]}}}},""",
            """"contentImage":{"thumbnailViewModel":{"overlays":[{"thumbnailBottomOverlayViewModel":{"badges":[{"thumbnailBadgeViewModel":{"text":"24:10"}}]}}]}}""",
            """}}}}""",
            """]}}]}""",
        )
        .joinToString("\n")

private val SAMPLE_NON_VIDEO_LOCKUPS_HTML =
    listOf(
            """<html><head><script>var ytInitialData = {"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"selected":true,"content":{"richGridRenderer":{"contents":[""",
            """{"richItemRenderer":{"content":{"lockupViewModel":{"contentId":"PLplaylist01","contentType":"LOCKUP_CONTENT_TYPE_PLAYLIST","metadata":{"lockupMetadataViewModel":{"title":{"content":"Playlist Card"}}}}}}},""",
            """{"richItemRenderer":{"content":{"lockupViewModel":{"contentId":"UCchannel001","contentType":"LOCKUP_CONTENT_TYPE_CHANNEL","metadata":{"lockupMetadataViewModel":{"title":{"content":"Channel Card"}}}}}}},""",
            """{"richItemRenderer":{"content":{"lockupViewModel":{"contentId":"RDradio00001","contentType":"LOCKUP_CONTENT_TYPE_RADIO","metadata":{"lockupMetadataViewModel":{"title":{"content":"Mix Radio"}}}}}}},""",
            """{"richItemRenderer":{"content":{"lockupViewModel":{"contentId":"PLpodcast001","contentType":"LOCKUP_CONTENT_TYPE_PODCAST","metadata":{"lockupMetadataViewModel":{"title":{"content":"Podcast Series"}}}}}}},""",
            """{"richItemRenderer":{"content":{"lockupViewModel":{"contentId":"otherType01","contentType":"LOCKUP_CONTENT_TYPE_GAME","metadata":{"lockupMetadataViewModel":{"title":{"content":"Game Card"}}}}}}},""",
            """{"richItemRenderer":{"content":{"lockupViewModel":{"contentId":"navPlCard01","rendererContext":{"commandContext":{"onTap":{"innertubeCommand":{"commandMetadata":{"webCommandMetadata":{"url":"/playlist?list=PL12345"}}}}}}}}}},""",
            """{"richItemRenderer":{"content":{"lockupViewModel":{"contentId":"navChCard01","rendererContext":{"commandContext":{"onTap":{"innertubeCommand":{"commandMetadata":{"webCommandMetadata":{"url":"/channel/UC1234567890123456789012"}}}}}}}}}},""",
            """{"richItemRenderer":{"content":{"lockupViewModel":{"contentId":"navHandle01","rendererContext":{"commandContext":{"onTap":{"innertubeCommand":{"commandMetadata":{"webCommandMetadata":{"url":"/@creator"}}}}}}}}}},""",
            """{"richItemRenderer":{"content":{"lockupViewModel":{"contentId":"realVideo01","contentType":"LOCKUP_CONTENT_TYPE_VIDEO","metadata":{"lockupMetadataViewModel":{"title":{"content":"Real Video"}}},"rendererContext":{"commandContext":{"onTap":{"innertubeCommand":{"commandMetadata":{"webCommandMetadata":{"url":"/watch?v=realVideo01"}}}}}}}}}}""",
            """]}}}}]}}};</script></head></html>""",
        )
        .joinToString("\n")

private val SAMPLE_RICH_GRID_ROW_HTML =
    listOf(
            """<html><head><script>var ytInitialData = {"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"selected":true,"content":{"richGridRenderer":{"contents":[""",
            """{"richGridRow":{"contents":[""",
            """{"richItemRenderer":{"content":{"lockupViewModel":{"contentId":"gridRowVid1","contentType":"LOCKUP_CONTENT_TYPE_VIDEO","metadata":{"lockupMetadataViewModel":{"title":{"content":"Row Video 1"}}}}}}},""",
            """{"richItemRenderer":{"content":{"lockupViewModel":{"contentId":"gridRowVid2","contentType":"LOCKUP_CONTENT_TYPE_VIDEO","metadata":{"lockupMetadataViewModel":{"title":{"content":"Row Video 2"}}}}}}}""",
            """]}},""",
            """{"continuationItemRenderer":{"button":{"buttonRenderer":{"command":{"continuationCommand":{"token":"ROW_NEXT_TOKEN"}}}}}}""",
            """]}}}}]}}};</script></head></html>""",
        )
        .joinToString("\n")

private val SAMPLE_PLAYLIST_WITH_RECOMMENDED_HTML =
    listOf(
            """<html><head><script>var ytInitialData = {"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"selected":true,"content":{"sectionListRenderer":{"contents":[""",
            """{"itemSectionRenderer":{"contents":[{"playlistVideoListRenderer":{"contents":[""",
            """{"playlistVideoRenderer":{"videoId":"plRealVid01","title":{"simpleText":"Real Playlist Video"},"lengthSeconds":185,"isPlayable":true}},""",
            """{"playlistVideoRenderer":{"videoId":"plPrivate02","title":{"simpleText":"[Private video]"},"isPlayable":false}}""",
            """]}}]}},""",
            """{"itemSectionRenderer":{"contents":[{"shelfRenderer":{"content":{"expandedShelfContentsRenderer":{"items":[{"videoRenderer":{"videoId":"recVid00099","title":{"simpleText":"Recommended Stranger"}}}]}}}}]}},""",
            """{"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"RECOMMENDED_SIBLING_TOKEN"}}}}""",
            """]}}}}]}}};</script></head></html>""",
        )
        .joinToString("\n")
