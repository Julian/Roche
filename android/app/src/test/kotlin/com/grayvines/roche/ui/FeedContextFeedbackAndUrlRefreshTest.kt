package com.grayvines.roche.ui

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.ManagedTestDatabase
import com.grayvines.roche.data.RocheRepository
import com.grayvines.roche.data.collectInBackground
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.mockRepository
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.toFeedsStamp
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.ui.shell.ActiveModalSheet
import com.grayvines.roche.ui.shell.FeedDraftField
import com.grayvines.roche.ui.shell.FeedDraftSettlement
import com.grayvines.roche.ui.shell.FeedDraftSettlementKind
import com.grayvines.roche.ui.shell.FeedSheetFeedback
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.feedContext
import com.grayvines.roche.ui.shell.normalizeModalForQueryKey
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class FeedContextFeedbackAndUrlRefreshTest {
    @TempDir lateinit var tempDir: File

    private val viewModels = mutableListOf<MainViewModel>()
    private val cleanupActions = mutableListOf<() -> Unit>()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterEach
    fun tearDown() {
        viewModels.forEach { vm ->
            vm.playerController.releaseController()
            runBlocking { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        }
        viewModels.clear()
        cleanupActions.forEach { it() }
        cleanupActions.clear()
        Dispatchers.resetMain()
    }

    @Test
    fun `in-sheet feed mutations route feedback inline without snackbar leakage or Room query restarts`() =
        runTest {
            val (db, settings, repo) =
                createEnv("inline_feedback.preferences_pb") { req ->
                    if (req.url == "https://rss.example.com/feed.xml") {
                        HttpResponse(statusCode = 200, body = VALID_RSS_XML)
                    } else {
                        HttpResponse(statusCode = 404, body = "not found")
                    }
                }
            val dao = db.dao()
            dao.upsertFeed(
                FeedRow(
                    id = "feed-rss",
                    title = "Systems Notes",
                    url = "https://rss.example.com/feed.xml",
                    siteUrl = "https://rss.example.com",
                    feedType = "rss",
                )
            )
            dao.upsertFeed(
                FeedRow(
                    id = "feed-yt",
                    title = "Tech Talks",
                    url =
                        "https://www.youtube.com/feeds/videos.xml?channel_id=UC1234567890123456789012",
                    feedType = "youtube",
                )
            )
            dao.upsertItem(sampleItemRow("item-1", "feed-rss", "Systems Notes"))

            assertEquals(
                ActiveModalSheet.FeedContext("feed-rss"),
                normalizeModalForQueryKey(
                    ActiveModalSheet.FeedContext(
                        feedId = "feed-rss",
                        feedback = FeedSheetFeedback("Saved", isError = false, sequence = 9L),
                        draftSettlement =
                            FeedDraftSettlement(
                                field = FeedDraftField.URL,
                                kind = FeedDraftSettlementKind.FAILED,
                                sequence = 9L,
                            ),
                    )
                ),
            )

            val vm = createViewModel(repo, settings)
            val modalJob = collectInBackground(vm.modalState)
            val shellJob = collectInBackground(vm.shellState)

            vm.dispatch(MainAction.OpenFeedContextSheet("feed-rss"))
            vm.modalState.first { it.contextSheetFeed?.id == "feed-rss" }
            awaitFeedContextModalSettled(dao, repo, "feed-rss")
            val modalLoadsAfterOpen = repo.domainStreams.feedContextModalLoadCount.get()

            // Invalid URL update -> inline error feedback + FAILED draft settlement, ZERO DB
            // restarts.
            vm.dispatch(MainAction.UpdateFeedUrl("feed-rss", "ftp://bad.example.com/rss.xml"))
            val badUrlModal =
                vm.modalState
                    .first {
                        it.activeModal.feedContext
                            ?.feedback
                            ?.message
                            ?.startsWith("Feed URL update failed") == true
                    }
                    .activeModal
                    .feedContext!!
            val badUrlFeedback = requireNotNull(badUrlModal.feedback)
            assertTrue(badUrlFeedback.isError)
            assertEquals(FeedDraftField.URL, badUrlModal.draftSettlement?.field)
            assertEquals(FeedDraftSettlementKind.FAILED, badUrlModal.draftSettlement?.kind)
            assertNull(vm.shellState.value.statusBanner)
            assertEquals(modalLoadsAfterOpen, repo.domainStreams.feedContextModalLoadCount.get())

            // Rename -> replaces error banner with confirmation inline, no snackbar.
            vm.dispatch(MainAction.RenameFeed("feed-rss", "Distributed Notes"))
            val renamedFeedback =
                vm.modalState
                    .first {
                        it.activeModal.feedContext?.feedback?.message ==
                            "Renamed feed to \"Distributed Notes\""
                    }
                    .activeModal
                    .feedContext
                    ?.feedback
            assertNotNull(renamedFeedback)
            assertFalse(renamedFeedback!!.isError)
            assertTrue(renamedFeedback.sequence > badUrlFeedback.sequence)
            assertNull(vm.shellState.value.statusBanner)

            // Fetch full content & Show in Inbox toggles -> inline confirmation.
            vm.dispatch(MainAction.SetFeedFetchFullContent("feed-rss", fetchFullContent = true))
            vm.modalState.first {
                it.activeModal.feedContext?.feedback?.message ==
                    "Always fetching full articles for this feed"
            }
            vm.dispatch(MainAction.SetFeedShowInInbox("feed-rss", showInInbox = false))
            val hiddenFeedback =
                vm.modalState
                    .first { it.activeModal.feedContext?.feedback?.message == "Hidden from Inbox" }
                    .activeModal
                    .feedContext
                    ?.feedback
            assertFalse(hiddenFeedback!!.isError)
            assertNull(vm.shellState.value.statusBanner)

            // Feed Type -> switch to Podcast + Podcast Filters + Auto Download -> inline feedback.
            vm.dispatch(MainAction.SetFeedType("feed-rss", FeedType.PODCAST))
            vm.modalState.first {
                it.activeModal.feedContext?.feedback?.message == "Updated feed type to Podcast"
            }
            vm.dispatch(
                MainAction.UpdatePodcastFeedSettings(
                    feedId = "feed-rss",
                    settings = PodcastFeedSettings(includeFilter = "systems"),
                    statusMessage = "Saved episode filters",
                )
            )
            vm.modalState.first {
                it.activeModal.feedContext?.feedback?.message == "Saved episode filters"
            }
            vm.dispatch(MainAction.SetFeedAutoDownload("feed-rss", enabled = true))
            vm.modalState.first {
                it.activeModal.feedContext?.feedback?.message ==
                    "Auto-downloading new episodes for this podcast"
            }

            // Bulk Tag -> inline confirmation.
            vm.dispatch(MainAction.ApplyTagToFeed("feed-rss", "infra"))
            vm.modalState.first {
                it.activeModal.feedContext?.feedback?.message == "Tagged 1 entry with #infra"
            }

            // RefreshFeed while sheet is open for feed-rss -> inline confirmation.
            vm.dispatch(MainAction.RefreshFeed("feed-rss"))
            vm.modalState.first {
                it.activeModal.feedContext?.feedback?.message?.startsWith("Refreshed") == true &&
                    !it.isContextFeedRefreshing
            }
            assertNull(vm.shellState.value.statusBanner)

            // Wait for every prior mutation and RefreshFeed's Room stamp to settle in
            // feedContextModal before verifying ClearFeedContextFeedback restarts nothing.
            awaitFeedContextModalSettled(dao, repo, "feed-rss")

            // Manual dismiss clears inline feedback without restarting Room queries.
            val loadsBeforeClear = repo.domainStreams.feedContextModalLoadCount.get()
            vm.dispatch(MainAction.ClearFeedContextFeedback)
            vm.modalState.first { it.activeModal.feedContext?.feedback == null }
            assertEquals(loadsBeforeClear, repo.domainStreams.feedContextModalLoadCount.get())

            // Switching to YouTube feed clears previous feedback and routes Shorts toggle inline.
            vm.dispatch(MainAction.OpenFeedContextSheet("feed-yt"))
            val ytOpened = vm.modalState.first { it.contextSheetFeed?.id == "feed-yt" }
            assertNull(ytOpened.activeModal.feedContext?.feedback)
            vm.dispatch(MainAction.SetFeedIncludeShorts("feed-yt", includeShorts = true))
            vm.modalState.first {
                it.activeModal.feedContext?.feedback?.message == "Including YouTube Shorts"
            }
            assertNull(vm.shellState.value.statusBanner)

            // Mutation on feed-rss while feed-yt sheet is open goes to snackbar, NOT feed-yt sheet.
            vm.dispatch(MainAction.RenameFeed("feed-rss", "Outside Rename"))
            vm.shellState.first { it.statusBanner == "Renamed feed to \"Outside Rename\"" }
            assertEquals(
                "Including YouTube Shorts",
                vm.modalState.value.activeModal.feedContext?.feedback?.message,
            )

            // Closing sheet clears feedback cleanly.
            vm.dispatch(MainAction.CloseFeedContextSheet)
            vm.modalState.first { it.activeModal == null }

            modalJob.cancel()
            shellJob.cancel()
        }

    @Test
    fun `ModalUiState tracks isViewingContextFeed across Feeds, Search, Reader and live refreshing without DB restarts`() =
        runTest {
            val refreshStarted = CompletableDeferred<Unit>()
            val releaseRefresh = CompletableDeferred<Unit>()
            val (db, settings, repo) =
                createEnv("viewing_refreshing.preferences_pb") { req ->
                    if (req.url == "https://feed-a.example.com/rss.xml") {
                        refreshStarted.complete(Unit)
                        releaseRefresh.await()
                        throw IOException("timeout")
                    } else {
                        HttpResponse(statusCode = 200, body = VALID_RSS_XML)
                    }
                }
            db.dao().upsertFeed(FeedRow("feed-a", "Feed A", "https://feed-a.example.com/rss.xml"))
            db.dao().upsertFeed(FeedRow("feed-b", "Feed B", "https://feed-b.example.com/rss.xml"))
            db.dao().upsertItem(sampleItemRow("entry-a1", "feed-a", "Feed A"))

            val vm = createViewModel(repo, settings)
            val modalJob = collectInBackground(vm.modalState)

            // Viewing Feeds tab -> isViewingContextFeed == false.
            vm.dispatch(MainAction.SelectTab(AppTab.FEEDS))
            vm.dispatch(MainAction.OpenFeedContextSheet("feed-a"))
            val fromFeeds = vm.modalState.first { it.contextSheetFeed?.id == "feed-a" }
            assertFalse(fromFeeds.isViewingContextFeed)
            assertFalse(fromFeeds.isContextFeedRefreshing)

            // Viewing feed-a -> opening feed-a sheet sets isViewingContextFeed == true.
            vm.dispatch(MainAction.FilterByFeed("feed-a"))
            vm.dispatch(MainAction.OpenFeedContextSheet("feed-a"))
            val viewingA =
                vm.modalState.first {
                    it.contextSheetFeed?.id == "feed-a" && it.isViewingContextFeed
                }
            assertTrue(viewingA.isViewingContextFeed)

            // Opening Reader over ScopedInbox(feed-a) -> isViewingContextFeed == false.
            vm.dispatch(MainAction.OpenReader("entry-a1", exactEdition = true))
            vm.dispatch(MainAction.OpenFeedContextSheet("feed-a"))
            val overReader =
                vm.modalState.first {
                    it.contextSheetFeed?.id == "feed-a" && !it.isViewingContextFeed
                }
            assertFalse(overReader.isViewingContextFeed)
            vm.dispatch(MainAction.CloseReader)

            // Opening feed-b while viewing feed-a -> isViewingContextFeed == false.
            vm.dispatch(MainAction.OpenFeedContextSheet("feed-b"))
            val viewingB = vm.modalState.first { it.contextSheetFeed?.id == "feed-b" }
            assertFalse(viewingB.isViewingContextFeed)

            // Opening Search over feed-a -> isViewingContextFeed == false.
            vm.dispatch(MainAction.OpenSearch)
            vm.dispatch(MainAction.OpenFeedContextSheet("feed-a"))
            val overSearch = vm.modalState.first { it.contextSheetFeed?.id == "feed-a" }
            assertFalse(overSearch.isViewingContextFeed)

            // Wait for OpenReader("entry-a1")'s background setReadState commit and its resulting
            // feedContextModal reload to settle before snapshotting the load count below.
            repo.domainStreams.liveEntryExistenceStamp.first {
                db.dao().getItemStateById("entry-a1")?.readAt != null
            }
            awaitFeedContextModalSettled(db.dao(), repo, "feed-a")

            // Live refreshingFeedIds transition while sheet is open does NOT restart Room queries.
            val loadsBeforeRefresh = repo.domainStreams.feedContextModalLoadCount.get()
            vm.dispatch(MainAction.RefreshFeed("feed-a"))
            refreshStarted.await()
            val busy = vm.modalState.first { it.isContextFeedRefreshing }
            assertTrue(busy.isContextFeedRefreshing)
            assertEquals(loadsBeforeRefresh, repo.domainStreams.feedContextModalLoadCount.get())

            releaseRefresh.complete(Unit)
            val settled =
                vm.modalState.first {
                    !it.isContextFeedRefreshing &&
                        it.activeModal.feedContext?.feedback?.isError == true
                }
            assertTrue(
                settled.activeModal.feedContext?.feedback?.message?.startsWith("Refresh failed") ==
                    true
            )

            modalJob.cancel()
        }

    @Test
    fun `UpdateFeedUrl auto-refreshes active feeds, handles unchanged canonical URLs, and skips refresh for paused or invalid feeds`() =
        runTest {
            val requestedUrls = CopyOnWriteArrayList<String>()
            val pollStarted = CompletableDeferred<Unit>()
            val releasePoll = CompletableDeferred<Unit>()
            val (db, settings, repo) =
                createEnv("url_auto_refresh.preferences_pb") { req ->
                    requestedUrls.add(req.url)
                    when (req.url) {
                        "https://moved.example.com/rss.xml" -> {
                            pollStarted.complete(Unit)
                            releasePoll.await()
                            HttpResponse(statusCode = 200, body = VALID_RSS_XML)
                        }
                        "https://broken.example.com/rss.xml" -> {
                            HttpResponse(statusCode = 500, body = "server error")
                        }
                        else -> {
                            HttpResponse(statusCode = 404, body = "")
                        }
                    }
                }
            val dao = db.dao()
            dao.upsertFeed(
                FeedRow(
                    id = "feed-active",
                    title = "Active Blog",
                    url = "https://old.example.com/rss.xml",
                    isActive = true,
                )
            )
            dao.upsertFeed(
                FeedRow(
                    id = "feed-paused",
                    title = "Paused Blog",
                    url = "https://paused-old.example.com/rss.xml",
                    isActive = false,
                )
            )

            val vm = createViewModel(repo, settings)
            val modalJob = collectInBackground(vm.modalState)

            // 1. Active feed -> valid new URL triggers immediate refresh of NEW URL.
            vm.dispatch(MainAction.OpenFeedContextSheet("feed-active"))
            vm.modalState.first { it.contextSheetFeed?.id == "feed-active" }
            vm.dispatch(
                MainAction.UpdateFeedUrl("feed-active", "https://moved.example.com/rss.xml")
            )
            pollStarted.await()
            val refreshingState =
                vm.modalState.first {
                    it.isContextFeedRefreshing &&
                        it.activeModal.feedContext?.feedback?.message ==
                            "Updated feed URL — refreshing…"
                }
            assertFalse(refreshingState.activeModal.feedContext!!.feedback!!.isError)
            assertEquals(listOf("https://moved.example.com/rss.xml"), requestedUrls.toList())

            releasePoll.complete(Unit)
            val refreshedState =
                vm.modalState.first {
                    !it.isContextFeedRefreshing &&
                        it.activeModal.feedContext
                            ?.feedback
                            ?.message
                            ?.startsWith("Updated feed URL · Refreshed") == true
                }
            assertFalse(refreshedState.activeModal.feedContext!!.feedback!!.isError)
            assertEquals("https://moved.example.com/rss.xml", dao.getFeedById("feed-active")?.url)
            assertTrue(
                repo.inbox.loadLiveEntryIdsForFeed("feed-active").isNotEmpty(),
                "Expected auto-refresh to import items from the new URL",
            )

            // 2. Canonical-equivalent unchanged URL -> 0 network calls + UNCHANGED draft
            // settlement.
            val callsBeforeUnchanged = requestedUrls.size
            vm.dispatch(MainAction.UpdateFeedUrl("feed-active", "MOVED.EXAMPLE.COM/rss.xml"))
            val unchangedModal =
                vm.modalState
                    .first {
                        it.activeModal.feedContext?.feedback?.message == "Feed URL is unchanged"
                    }
                    .activeModal
                    .feedContext!!
            assertFalse(unchangedModal.feedback!!.isError)
            assertEquals(FeedDraftField.URL, unchangedModal.draftSettlement?.field)
            assertEquals(FeedDraftSettlementKind.UNCHANGED, unchangedModal.draftSettlement?.kind)
            assertEquals(callsBeforeUnchanged, requestedUrls.size)

            // 3. Active feed -> reachable DB save but failing HTTP 500 surfaces combined error.
            vm.dispatch(
                MainAction.UpdateFeedUrl("feed-active", "https://broken.example.com/rss.xml")
            )
            val failedRefresh =
                vm.modalState.first {
                    !it.isContextFeedRefreshing &&
                        it.activeModal.feedContext
                            ?.feedback
                            ?.message
                            ?.startsWith("Updated feed URL, but refresh failed") == true
                }
            assertTrue(failedRefresh.activeModal.feedContext!!.feedback!!.isError)
            assertEquals("https://broken.example.com/rss.xml", dao.getFeedById("feed-active")?.url)

            // 4. Paused feed -> updates URL cleanly WITHOUT triggering any network refresh.
            val requestsBeforePaused = requestedUrls.size
            vm.dispatch(MainAction.OpenFeedContextSheet("feed-paused"))
            vm.modalState.first { it.contextSheetFeed?.id == "feed-paused" }
            vm.dispatch(
                MainAction.UpdateFeedUrl("feed-paused", "https://paused-new.example.com/rss.xml")
            )
            val pausedUpdated =
                vm.modalState.first {
                    it.activeModal.feedContext?.feedback?.message == "Updated feed URL"
                }
            assertFalse(pausedUpdated.activeModal.feedContext!!.feedback!!.isError)
            assertFalse(pausedUpdated.isContextFeedRefreshing)
            assertEquals(requestsBeforePaused, requestedUrls.size)
            assertEquals(
                "https://paused-new.example.com/rss.xml",
                dao.getFeedById("feed-paused")?.url,
            )

            // 5. Invalid URL -> fails validation, no network request, FAILED settlement inline.
            vm.dispatch(MainAction.UpdateFeedUrl("feed-paused", "http://127.0.0.1/rss.xml"))
            val invalidModal =
                vm.modalState
                    .first {
                        it.activeModal.feedContext
                            ?.feedback
                            ?.message
                            ?.startsWith("Feed URL update failed") == true
                    }
                    .activeModal
                    .feedContext!!
            assertTrue(invalidModal.feedback!!.isError)
            assertEquals(FeedDraftField.URL, invalidModal.draftSettlement?.field)
            assertEquals(FeedDraftSettlementKind.FAILED, invalidModal.draftSettlement?.kind)
            assertEquals(requestsBeforePaused, requestedUrls.size)
            assertEquals(
                "https://paused-new.example.com/rss.xml",
                dao.getFeedById("feed-paused")?.url,
            )

            modalJob.cancel()
        }

    @Test
    fun `UpdateFeedUrl supersedes in-flight old-URL refresh, routes to snackbar after dismiss, and emits no ghost banner on delete or pause`() =
        runTest {
            val requestedUrls = CopyOnWriteArrayList<String>()
            val oldPollStarted = CompletableDeferred<Unit>()
            val releaseOldPoll = CompletableDeferred<Unit>()
            val dismissPollStarted = CompletableDeferred<Unit>()
            val releaseDismissPoll = CompletableDeferred<Unit>()
            val deletePollStarted = CompletableDeferred<Unit>()
            val releaseDeletePoll = CompletableDeferred<Unit>()
            val pausePollStarted = CompletableDeferred<Unit>()
            val releasePausePoll = CompletableDeferred<Unit>()

            val (db, settings, repo) =
                createEnv("url_refresh_races.preferences_pb") { req ->
                    requestedUrls.add(req.url)
                    when (req.url) {
                        "https://stale-old.example.com/rss.xml" -> {
                            oldPollStarted.complete(Unit)
                            releaseOldPoll.await()
                            HttpResponse(statusCode = 500, body = "stale failure")
                        }
                        "https://fresh-new.example.com/rss.xml" -> {
                            HttpResponse(statusCode = 200, body = VALID_RSS_XML)
                        }
                        "https://dismiss-after-edit.example.com/rss.xml" -> {
                            dismissPollStarted.complete(Unit)
                            releaseDismissPoll.await()
                            HttpResponse(statusCode = 200, body = VALID_RSS_XML)
                        }
                        "https://delete-during-edit.example.com/rss.xml" -> {
                            deletePollStarted.complete(Unit)
                            releaseDeletePoll.await()
                            HttpResponse(statusCode = 200, body = VALID_RSS_XML)
                        }
                        "https://pause-during-edit.example.com/rss.xml" -> {
                            pausePollStarted.complete(Unit)
                            releasePausePoll.await()
                            HttpResponse(statusCode = 200, body = VALID_RSS_XML)
                        }
                        else -> {
                            HttpResponse(statusCode = 404, body = "")
                        }
                    }
                }
            val dao = db.dao()
            dao.upsertFeed(
                FeedRow("feed-race", "Race Blog", "https://stale-old.example.com/rss.xml")
            )
            dao.upsertFeed(
                FeedRow("feed-del", "Delete Blog", "https://del-old.example.com/rss.xml")
            )
            dao.upsertFeed(
                FeedRow("feed-pause", "Pause Blog", "https://pause-old.example.com/rss.xml")
            )

            val vm = createViewModel(repo, settings)
            val modalJob = collectInBackground(vm.modalState)
            val shellJob = collectInBackground(vm.shellState)
            val feedsJob = collectInBackground(vm.feedsState)

            // 1. Slow refresh on old URL is superseded by UpdateFeedUrl -> new URL is fetched &
            // imports items cleanly.
            vm.dispatch(MainAction.OpenFeedContextSheet("feed-race"))
            vm.modalState.first { it.contextSheetFeed?.id == "feed-race" }
            vm.dispatch(MainAction.RefreshFeed("feed-race"))
            oldPollStarted.await()
            assertTrue(vm.modalState.first { it.isContextFeedRefreshing }.isContextFeedRefreshing)

            vm.dispatch(
                MainAction.UpdateFeedUrl("feed-race", "https://fresh-new.example.com/rss.xml")
            )
            val supersededSettled =
                vm.modalState.first {
                    !it.isContextFeedRefreshing &&
                        it.activeModal.feedContext
                            ?.feedback
                            ?.message
                            ?.startsWith("Updated feed URL · Refreshed") == true
                }
            assertFalse(supersededSettled.activeModal.feedContext!!.feedback!!.isError)
            assertTrue("https://fresh-new.example.com/rss.xml" in requestedUrls)
            assertTrue(repo.inbox.loadLiveEntryIdsForFeed("feed-race").isNotEmpty())

            // 2. Dismissing sheet BEFORE UpdateFeedUrl auto-refresh completes routes final
            // feedback to shellState.statusBanner.
            vm.dispatch(
                MainAction.UpdateFeedUrl(
                    "feed-race",
                    "https://dismiss-after-edit.example.com/rss.xml",
                )
            )
            dismissPollStarted.await()
            vm.dispatch(MainAction.CloseFeedContextSheet)
            vm.modalState.first { it.activeModal == null }
            releaseDismissPoll.complete(Unit)
            val postDismissBanner =
                vm.shellState.first {
                    it.statusBanner?.startsWith("Updated feed URL · Refreshed") == true
                }
            assertTrue(postDismissBanner.statusBanner!!.startsWith("Updated feed URL · Refreshed"))
            vm.feedsState.first { it.refreshingFeedIds.isEmpty() }

            // 3. Deleting a feed mid-UpdateFeedUrl auto-refresh cancels the refresh and emits NO
            // ghost "Updated feed URL" banner over "Unsubscribed from …".
            vm.dispatch(MainAction.OpenFeedContextSheet("feed-del"))
            vm.modalState.first { it.contextSheetFeed?.id == "feed-del" }
            vm.dispatch(
                MainAction.UpdateFeedUrl(
                    "feed-del",
                    "https://delete-during-edit.example.com/rss.xml",
                )
            )
            deletePollStarted.await()
            vm.dispatch(MainAction.DeleteFeed("feed-del"))
            val unsubBanner =
                vm.shellState.first { it.statusBanner?.startsWith("Unsubscribed from") == true }
            releaseDeletePoll.complete(Unit)
            vm.feedsState.first { it.refreshingFeedIds.isEmpty() }
            assertEquals(unsubBanner.statusBanner, vm.shellState.value.statusBanner)

            // 4. Pausing a feed mid-UpdateFeedUrl auto-refresh cancels the refresh and emits NO
            // ghost "Updated feed URL" banner over "Paused feed …".
            vm.dispatch(MainAction.OpenFeedContextSheet("feed-pause"))
            vm.modalState.first { it.contextSheetFeed?.id == "feed-pause" }
            vm.dispatch(
                MainAction.UpdateFeedUrl(
                    "feed-pause",
                    "https://pause-during-edit.example.com/rss.xml",
                )
            )
            pausePollStarted.await()
            vm.dispatch(MainAction.ToggleFeedArchive("feed-pause"))
            val pausedBanner =
                vm.shellState.first { it.statusBanner?.startsWith("Paused feed") == true }
            releasePausePoll.complete(Unit)
            vm.feedsState.first { it.refreshingFeedIds.isEmpty() }
            assertEquals(pausedBanner.statusBanner, vm.shellState.value.statusBanner)

            modalJob.cancel()
            shellJob.cancel()
            feedsJob.cancel()
        }

    private fun sampleItemRow(id: String, feedId: String, feedTitle: String): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = feedTitle,
            title = "Post $id",
            url = "https://rss.example.com/$id",
            author = "Ada",
            summary = null,
            contentText = null,
            contentHtml = "<p>Body</p>",
            contentType = "article",
            status = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-06-01T12:00:00Z",
            createdAt = "2026-06-01T12:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
        )

    private suspend fun awaitFeedContextModalSettled(
        dao: RocheDao,
        repo: RocheRepository,
        feedId: String,
    ) {
        val targetStamp = dao.getRepositoryStamp().toFeedsStamp()
        repo.domainStreams.latestFeedContextModalSettledStamp.first {
            it == feedId to targetStamp
        }
    }

    private fun createViewModel(
        repo: RocheRepository,
        settings: SettingsRepository,
    ): MainViewModel =
        MainViewModel(
                repository = repo,
                settingsRepository = settings,
                savedStateHandle = SavedStateHandle(),
            )
            .also { viewModels.add(it) }

    private fun createEnv(
        prefsFileName: String,
        transport: suspend (HttpRequest) -> HttpResponse,
    ): Triple<RocheDatabase, SettingsRepository, RocheRepository> {
        val managedDb = ManagedTestDatabase()
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val settings =
            SettingsRepository(
                PreferenceDataStoreFactory.create(
                    scope = dataStoreScope,
                    produceFile = { File(tempDir, prefsFileName) },
                )
            )
        runBlocking { settings.prewarm() }
        val repo =
            mockRepository(
                database = managedDb.database,
                settings = settings,
                transport = transport,
            )
        cleanupActions.add {
            runBlocking { dataStoreScope.coroutineContext[Job]?.cancelAndJoin() }
            managedDb.close()
        }
        return Triple(managedDb.database, settings, repo)
    }

    private companion object {
        private const val VALID_RSS_XML =
            "<?xml version='1.0' encoding='UTF-8'?>" +
                "<rss version='2.0'><channel>" +
                "<title>Moved Feed</title>" +
                "<link>https://moved.example.com</link>" +
                "<item><title>Fresh Post</title>" +
                "<link>https://moved.example.com/fresh-post</link>" +
                "<guid>fresh-post-1</guid>" +
                "<pubDate>Tue, 02 Jun 2026 12:00:00 GMT</pubDate></item>" +
                "</channel></rss>"
    }
}
