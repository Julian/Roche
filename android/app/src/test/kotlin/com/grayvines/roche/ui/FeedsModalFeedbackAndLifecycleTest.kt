package com.grayvines.roche.ui

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.grayvines.roche.MainActivity
import com.grayvines.roche.consumeOpenFeedsTabStatusExtras
import com.grayvines.roche.data.ManagedTestDatabase
import com.grayvines.roche.data.RocheRepository
import com.grayvines.roche.data.collectInBackground
import com.grayvines.roche.data.feeds.AntennaPodImportReport
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.deleteFeedPreservingHistory
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.mockRepository
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.playback.NoOpAudioPlayerBackend
import com.grayvines.roche.playback.PodcastPlayerController
import com.grayvines.roche.ui.inbox.buildEntrySecondaryActions
import com.grayvines.roche.ui.inbox.clearPodcastFilterDrafts
import com.grayvines.roche.ui.inbox.resolveEntryViewFeedLabel
import com.grayvines.roche.ui.settings.AntennaPodImportCoordinator
import com.grayvines.roche.ui.shell.ActiveModalSheet
import com.grayvines.roche.ui.shell.FeedSheetFeedback
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.feedContext
import com.grayvines.roche.ui.shell.feedLinks
import com.grayvines.roche.ui.shell.normalizeModalForQueryKey
import java.io.File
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
class FeedsModalFeedbackAndLifecycleTest {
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
    fun `FeedLinks actions route inline feedback without snackbar leakage and normalize query key`() =
        runTest {
            val (db, settings, repo) =
                createEnv("feed_links_inline.preferences_pb") {
                    HttpResponse(statusCode = 404, body = "not found")
                }
            val dao = db.dao()
            dao.upsertFeed(
                FeedRow(
                    id = "feed-pod",
                    title = "Systems Podcast",
                    url = "https://pod.example.com/feed.xml",
                    feedType = "podcast",
                )
            )
            dao.upsertFeed(
                FeedRow(
                    id = "feed-yt",
                    title = "Systems YouTube",
                    url =
                        "https://www.youtube.com/feeds/videos.xml?channel_id=UC1234567890123456789012",
                    feedType = "youtube",
                )
            )

            assertEquals(
                ActiveModalSheet.FeedLinks(preselectedFeedId = "feed-pod", retryToken = 2),
                normalizeModalForQueryKey(
                    ActiveModalSheet.FeedLinks(
                        preselectedFeedId = "feed-pod",
                        retryToken = 2,
                        feedback = FeedSheetFeedback("Linked", isError = false, sequence = 7L),
                    )
                ),
            )

            val vm = createViewModel(repo, settings)
            val modalJob = collectInBackground(vm.modalState)
            val shellJob = collectInBackground(vm.shellState)

            vm.dispatch(MainAction.OpenFeedLinksSheet(preselectedFeedId = "feed-pod"))
            vm.modalState.first { it.activeModal is ActiveModalSheet.FeedLinks }

            // 1. LinkFeeds -> inline success feedback, no statusBanner
            vm.dispatch(MainAction.LinkFeeds("feed-pod", "feed-yt", staticVideoFeedId = null))
            val linkedFb =
                vm.modalState
                    .first {
                        it.activeModal.feedLinks?.feedback?.message?.startsWith("Linked") == true
                    }
                    .activeModal
                    .feedLinks
                    ?.feedback
            assertNotNull(linkedFb)
            assertFalse(requireNotNull(linkedFb).isError)
            assertFalse(vm.currentTransientState().isFeedLinksBusy)
            assertNull(vm.shellState.value.statusBanner)

            // 2. UpdateFeedLinkStaticVideo -> inline update feedback
            vm.dispatch(
                MainAction.UpdateFeedLinkStaticVideo(
                    feedAId = "feed-pod",
                    feedBId = "feed-yt",
                    staticVideoFeedId = "feed-yt",
                )
            )
            val staticFb =
                vm.modalState
                    .first {
                        it.activeModal.feedLinks?.feedback?.message ==
                            "Marked video feed as static image"
                    }
                    .activeModal
                    .feedLinks
                    ?.feedback
            assertNotNull(staticFb)
            assertFalse(requireNotNull(staticFb).isError)
            assertFalse(vm.currentTransientState().isFeedLinksBusy)

            // 3. UnlinkFeeds -> inline unlink feedback
            vm.dispatch(MainAction.UnlinkFeeds("feed-pod", "feed-yt"))
            val unlinkedFb =
                vm.modalState
                    .first { it.activeModal.feedLinks?.feedback?.message == "Unlinked feeds" }
                    .activeModal
                    .feedLinks
                    ?.feedback
            assertNotNull(unlinkedFb)
            assertFalse(vm.currentTransientState().isFeedLinksBusy)

            // 4. ScanSimulcasts -> inline scan feedback
            vm.dispatch(MainAction.ScanSimulcasts)
            val simulcastFb =
                vm.modalState
                    .first {
                        it.activeModal.feedLinks?.feedback?.message?.contains("simulcast", true) ==
                            true
                    }
                    .activeModal
                    .feedLinks
                    ?.feedback
            assertNotNull(simulcastFb)
            assertFalse(vm.currentTransientState().isFeedLinksBusy)

            // 5. ScanRebroadcasts (unpaired -> error tone inline)
            vm.dispatch(MainAction.ScanRebroadcasts)
            val rebroadcastFb =
                vm.modalState
                    .first { it.activeModal.feedLinks?.feedback?.isError == true }
                    .activeModal
                    .feedLinks
                    ?.feedback
            assertNotNull(rebroadcastFb)
            assertFalse(vm.currentTransientState().isFeedLinksBusy)
            assertNull(vm.shellState.value.statusBanner)

            // ClearFeedLinksFeedback dismisses banner cleanly
            vm.dispatch(MainAction.ClearFeedLinksFeedback)
            vm.modalState.first { it.activeModal.feedLinks?.feedback == null }

            // Closing the sheet falls back to shell statusBanner
            vm.dispatch(MainAction.CloseFeedLinksSheet)
            vm.modalState.first { it.activeModal == null }
            vm.dispatch(MainAction.LinkFeeds("feed-pod", "feed-yt", staticVideoFeedId = null))
            val banner = vm.shellState.first { it.statusBanner?.startsWith("Linked") == true }
            assertNotNull(banner.statusBanner)
            assertFalse(vm.currentTransientState().isFeedLinksBusy)

            modalJob.cancel()
            shellJob.cancel()
        }

    @Test
    fun `AntennaPodImportCoordinator reports sync-lock busy error inline without snackbar`() =
        runTest {
            val (_, _, repo) =
                createEnv("antennapod_busy.preferences_pb") {
                    HttpResponse(statusCode = 404, body = "not found")
                }
            val fakePreview =
                AntennaPodImportReport(
                    feedsCreated = 2,
                    feedsMatched = 0,
                    episodesCreated = 5,
                    queueItemsRestored = 1,
                )
            var modal: ActiveModalSheet? =
                ActiveModalSheet.AntennaPodImport(
                    stagedFilePath = File(tempDir, "backup.db").absolutePath,
                    displayName = "backup.db",
                    isLoadingPreview = false,
                    previewReport = fakePreview,
                )
            val statusMessages = mutableListOf<String>()
            val coordinator =
                AntennaPodImportCoordinator(
                    feedsRepository = repo.feeds,
                    currentActiveModal = { modal },
                    updateActiveModal = { transform -> modal = transform(modal) },
                    tryAcquireSyncLock = { false },
                    releaseSyncLock = {},
                    onShowStatusMessage = { statusMessages.add(it) },
                )

            coordinator.confirm()

            val updated = modal as ActiveModalSheet.AntennaPodImport
            assertEquals("Another sync or import is already running", updated.errorMessage)
            assertEquals(1L, updated.errorSequence)
            assertEquals(fakePreview, updated.previewReport)
            assertFalse(updated.isImporting)
            assertTrue(statusMessages.isEmpty())

            // Repeated busy tap increments errorSequence for TalkBack re-announcement
            coordinator.confirm()
            val retapped = modal as ActiveModalSheet.AntennaPodImport
            assertEquals(2L, retapped.errorSequence)
        }

    @Test
    fun `resetting feed playback speed to global default updates live player and routes errors inline`() =
        runTest {
            val (db, settings, repo) =
                createEnv("speed_reset_live.preferences_pb") {
                    HttpResponse(statusCode = 404, body = "not found")
                }
            val dao = db.dao()
            settings.update { it.copy(defaultPlaybackSpeed = 1.25f) }
            dao.upsertFeed(
                FeedRow(
                    id = "pod-live",
                    title = "Live Pod",
                    url = "https://pod.example.com/rss.xml",
                    feedType = "podcast",
                    customPlaybackSpeed = 1.75f,
                )
            )
            dao.upsertItem(
                sampleItemRow(
                    id = "ep-live",
                    feedId = "pod-live",
                    feedTitle = "Live Pod",
                    contentType = "audio",
                    audioUrl = "https://cdn.example.com/ep1.mp3",
                )
            )

            val vm = createViewModel(repo, settings)
            val modalJob = collectInBackground(vm.modalState)

            vm.dispatch(MainAction.PlayAudioEntry("ep-live"))
            vm.playerController.state.first { it.currentEntryId == "ep-live" }
            assertEquals(1.75f, vm.playerController.state.value.playbackSpeed)

            // Reset to "Global default" (null) -> live playback immediately switches to 1.25f
            vm.dispatch(MainAction.SetFeedPlaybackSpeed("pod-live", null))
            vm.playerController.state.first { it.playbackSpeed == 1.25f }
            assertNull(repo.feeds.loadFeedPlaybackTarget("pod-live")?.customPlaybackSpeed)

            // Missing feed error surfaces inline inside FeedContextBottomSheet for both speed &
            // auto-download
            vm.dispatch(MainAction.OpenFeedContextSheet("missing-pod"))
            vm.modalState.first { it.activeModal.feedContext?.feedId == "missing-pod" }

            vm.dispatch(MainAction.SetFeedPlaybackSpeed("missing-pod", 1.5f))
            val speedErr =
                vm.modalState
                    .first {
                        it.activeModal.feedContext
                            ?.feedback
                            ?.message
                            ?.startsWith("Feed update failed") == true
                    }
                    .activeModal
                    .feedContext
                    ?.feedback
            assertTrue(requireNotNull(speedErr).isError)
            val speedErrSeq = speedErr.sequence

            vm.dispatch(MainAction.SetFeedAutoDownload("missing-pod", true))
            val autoDlErr =
                vm.modalState
                    .first {
                        val fb = it.activeModal.feedContext?.feedback
                        fb != null &&
                            fb.sequence > speedErrSeq &&
                            fb.message.startsWith("Feed update failed")
                    }
                    .activeModal
                    .feedContext
                    ?.feedback
            assertTrue(requireNotNull(autoDlErr).isError)

            modalJob.cancel()
        }

    @Test
    fun `OPML import notifies user instead of silently dropping when sync lock is busy`() =
        runTest {
            val (_, settings, repo) =
                createEnv("opml_busy.preferences_pb") {
                    HttpResponse(statusCode = 404, body = "not found")
                }
            val vm = createViewModel(repo, settings)
            val shellJob = collectInBackground(vm.shellState)

            assertTrue(vm.tryAcquireSyncLock())
            try {
                vm.dispatch(
                    MainAction.ImportOpml(
                        """<opml version="2.0"><body><outline xmlUrl="https://a.example.com/rss.xml"/></body></opml>"""
                    )
                )
                val shell =
                    vm.shellState.first {
                        it.statusBanner?.contains("Another sync or import is already running") ==
                            true
                    }
                assertEquals(
                    "Another sync or import is already running — try again once sync finishes",
                    shell.statusBanner,
                )
            } finally {
                vm.updateTransient { it.copy(isSyncing = false) }
            }

            shellJob.cancel()
        }

    @Test
    fun `remote feed deletion pops ScopedInbox and closes feed modal without false cold-start pop`() =
        runTest {
            val (db, settings, repo) =
                createEnv("remote_delete_scope.preferences_pb") {
                    HttpResponse(statusCode = 404, body = "not found")
                }
            val dao = db.dao()
            dao.upsertFeed(
                FeedRow(
                    id = "feed-remote",
                    title = "Remote Feed",
                    url = "https://remote.example.com/feed.xml",
                    feedType = "rss",
                )
            )
            val vm = createViewModel(repo, settings)
            val shellJob = collectInBackground(vm.shellState)
            val modalJob = collectInBackground(vm.modalState)

            // Cold-start safety: opening a feedId not yet in Room must NOT auto-pop.
            vm.dispatch(MainAction.FilterByFeed("not-hydrated-yet"))
            vm.shellState.first { it.selectedFeedId == "not-hydrated-yet" }
            assertEquals("not-hydrated-yet", vm.shellState.value.selectedFeedId)

            // Navigate to an existing feed and open its context sheet
            vm.dispatch(MainAction.FilterByFeed("feed-remote"))
            vm.shellState.first { it.selectedFeedId == "feed-remote" }
            vm.dispatch(MainAction.OpenFeedContextSheet("feed-remote"))
            vm.modalState.first { it.activeModal.feedContext?.feedId == "feed-remote" }

            // Simulate remote peer-sync removal directly in Room
            dao.deleteFeedPreservingHistory("feed-remote")

            val afterPop =
                vm.shellState.first {
                    it.selectedFeedId == null &&
                        it.statusBanner == "Feed was removed on another device"
                }
            assertNull(afterPop.selectedFeedId)
            assertNull(vm.modalState.first { it.activeModal == null }.activeModal)

            // Local delete should NOT trigger the remote-deletion banner
            dao.upsertFeed(
                FeedRow(
                    id = "feed-local-del",
                    title = "Local Feed",
                    url = "https://localdel.example.com/feed.xml",
                    feedType = "rss",
                )
            )
            vm.dispatch(MainAction.FilterByFeed("feed-local-del"))
            vm.shellState.first { it.selectedFeedId == "feed-local-del" }
            vm.dispatch(MainAction.DeleteFeed("feed-local-del"))
            val afterLocalDelete =
                vm.shellState.first {
                    it.selectedFeedId == null &&
                        it.statusBanner == """Unsubscribed from "Local Feed""""
                }
            assertEquals("""Unsubscribed from "Local Feed"""", afterLocalDelete.statusBanner)

            // Remote deletion while FeedContext is open from Feeds tab (not ScopedInbox) closes
            // ghost modal
            dao.upsertFeed(
                FeedRow(
                    id = "feed-ghost-modal",
                    title = "Ghost Modal Feed",
                    url = "https://ghost.example.com/feed.xml",
                    feedType = "rss",
                )
            )
            vm.dispatch(MainAction.OpenFeedContextSheet("feed-ghost-modal"))
            vm.modalState.first { it.contextSheetFeed?.id == "feed-ghost-modal" }
            dao.deleteFeedPreservingHistory("feed-ghost-modal")
            vm.modalState.first { it.activeModal == null }
            assertEquals("Feed was removed on another device", vm.shellState.value.statusBanner)

            // Remote deletion while Search is pushed over ScopedInbox(feedId) still cleans
            // ScopedInbox
            dao.upsertFeed(
                FeedRow(
                    id = "feed-stacked",
                    title = "Stacked Feed",
                    url = "https://stacked.example.com/feed.xml",
                    feedType = "rss",
                )
            )
            vm.dispatch(MainAction.FilterByFeed("feed-stacked"))
            vm.shellState.first { it.selectedFeedId == "feed-stacked" }
            vm.dispatch(MainAction.OpenSearch)
            dao.deleteFeedPreservingHistory("feed-stacked")
            vm.shellState.first { it.selectedFeedId == null }
            assertNull(vm.shellState.value.selectedFeedId)

            modalJob.cancel()
            shellJob.cancel()
        }

    @Test
    fun `EntryContextSheet hides redundant view-feed action inside ScopedInbox and aligns copy`() =
        runTest {
            assertEquals("View Systems Podcast", resolveEntryViewFeedLabel("Systems Podcast"))
            assertEquals("View Feed Items", resolveEntryViewFeedLabel("   "))

            val entry =
                InboxEntry(
                    id = "e-1",
                    feedId = "feed-pod",
                    feedTitle = "Systems Podcast",
                    title = "Episode 1",
                    url = "https://pod.example.com/ep1",
                    author = "Host",
                    summary = "Summary",
                    contentText = null,
                    contentHtml = "<p>Notes</p>",
                    contentType = ContentType.AUDIO,
                    status = ItemStatus.UNREAD,
                    isFavorite = false,
                    isCachedOffline = false,
                    publishedAt = "2026-06-01T12:00:00Z",
                    createdAt = "2026-06-01T12:00:00Z",
                    readProgress = 0.0,
                    thumbnailMediaId = null,
                    duration = "10:00",
                    tags = emptyList(),
                    entryKind = EntryKind.PODCAST_EPISODE,
                )
            val outsideActions =
                buildEntrySecondaryActions(
                    entry = entry,
                    isLocalPdf = false,
                    hasFeedSettings = true,
                    isViewingFeed = false,
                    foundInLinks = emptyList(),
                    onAction = {},
                    onDismissAndAction = {},
                    onShare = {},
                    onOpenExternalUrl = {},
                )
            assertTrue(outsideActions.any { it.label == "View Systems Podcast" })

            val insideActions =
                buildEntrySecondaryActions(
                    entry = entry,
                    isLocalPdf = false,
                    hasFeedSettings = true,
                    isViewingFeed = true,
                    foundInLinks = emptyList(),
                    onAction = {},
                    onDismissAndAction = {},
                    onShare = {},
                    onOpenExternalUrl = {},
                )
            assertFalse(insideActions.any { it.label == "View Systems Podcast" })
            assertTrue(insideActions.any { it.label == "Feed Settings…" })

            // Verify MainViewModel plumbs viewingFeedId into ModalUiState
            val (db, settings, repo) =
                createEnv("entry_context_scope.preferences_pb") {
                    HttpResponse(statusCode = 404, body = "not found")
                }
            val dao = db.dao()
            dao.upsertFeed(
                FeedRow(
                    id = "feed-pod",
                    title = "Systems Podcast",
                    url = "https://pod.example.com/feed.xml",
                    feedType = "podcast",
                )
            )
            dao.upsertItem(sampleItemRow("e-1", "feed-pod", "Systems Podcast"))

            val vm = createViewModel(repo, settings)
            val modalJob = collectInBackground(vm.modalState)

            vm.dispatch(MainAction.OpenContextSheet("e-1"))
            val unscopedModal = vm.modalState.first { it.contextSheetEntry?.id == "e-1" }
            assertNull(unscopedModal.viewingFeedId)

            vm.dispatch(MainAction.CloseContextSheet)
            vm.dispatch(MainAction.FilterByFeed("feed-pod"))
            vm.dispatch(MainAction.OpenContextSheet("e-1"))
            val scopedModal =
                vm.modalState.first {
                    it.contextSheetEntry?.id == "e-1" && it.viewingFeedId == "feed-pod"
                }
            assertEquals("feed-pod", scopedModal.viewingFeedId)

            modalJob.cancel()
        }

    @Test
    fun `clearing unsaved podcast filter draft does not persist DB write when no filters saved`() {
        var resetCount = 0
        var persistCount = 0

        clearPodcastFilterDrafts(
            hasPersistedFilters = false,
            onResetDrafts = { resetCount += 1 },
            onPersistClear = { persistCount += 1 },
        )
        assertEquals(1, resetCount)
        assertEquals(0, persistCount)

        clearPodcastFilterDrafts(
            hasPersistedFilters = true,
            onResetDrafts = { resetCount += 1 },
            onPersistClear = { persistCount += 1 },
        )
        assertEquals(2, resetCount)
        assertEquals(1, persistCount)
    }

    @Test
    fun `structured chapters are never overwritten by show-notes chapters and consumeOpenFeedsTabStatusExtras is one-shot`() =
        runTest {
            val controller =
                PodcastPlayerController(
                    scope = backgroundScope,
                    backend = NoOpAudioPlayerBackend(),
                )
            val entryWithStructured =
                InboxEntry(
                    id = "ep-struct",
                    feedId = "pod-1",
                    feedTitle = "Pod",
                    title = "Ep Structured",
                    url = "https://pod.example.com/ep1",
                    author = "Host",
                    summary = "00:00 Note Intro\n01:00 Note Body",
                    contentText = null,
                    contentHtml = "<p>00:00 Note Intro</p><p>01:00 Note Body</p>",
                    contentType = ContentType.AUDIO,
                    status = ItemStatus.UNREAD,
                    isFavorite = false,
                    isCachedOffline = false,
                    publishedAt = "2026-06-01T12:00:00Z",
                    createdAt = "2026-06-01T12:00:00Z",
                    readProgress = 0.0,
                    thumbnailMediaId = null,
                    duration = "10:00",
                    tags = emptyList(),
                    entryKind = EntryKind.PODCAST_EPISODE,
                    metadataJson =
                        """{"chapters":[{"title":"JSON Intro","start_ms":0},{"title":"JSON Deep Dive","start_ms":120000}]}""",
                )
            controller.playEntry(
                entry = entryWithStructured,
                sourceUriOrPath = "https://cdn.example.com/ep1.mp3",
                speed = 1.0f,
                skipSilenceEnabled = false,
            )
            assertEquals(
                listOf("JSON Intro", "JSON Deep Dive"),
                controller.state.value.chapters.map { it.title },
            )

            // Attempting to refresh chapters from show notes MUST NOT overwrite structured chapters
            controller.refreshChaptersFromNotes(
                "ep-struct",
                "<p>00:00 Note Intro</p><p>01:00 Note Body</p>",
            )
            assertEquals(
                listOf("JSON Intro", "JSON Deep Dive"),
                controller.state.value.chapters.map { it.title },
            )

            // Switching to an episode without structured chapters allows notes chapters again
            val entryNotesOnly =
                entryWithStructured.copy(
                    id = "ep-notes-only",
                    metadataJson = "{}",
                    summary = null,
                    contentHtml = null,
                )
            controller.playEntry(
                entry = entryNotesOnly,
                sourceUriOrPath = "https://cdn.example.com/ep2.mp3",
                speed = 1.0f,
                skipSilenceEnabled = false,
            )
            controller.refreshChaptersFromNotes(
                "ep-notes-only",
                "<p>00:00 Note Intro</p><p>01:00 Note Body</p>",
            )
            assertEquals(
                listOf("Note Intro", "Note Body"),
                controller.state.value.chapters.map { it.title },
            )
            controller.releaseController()

            // One-shot consumeOpenFeedsTabStatusExtras consumes exactly once
            val extras =
                mutableMapOf(
                    MainActivity.EXTRA_OPEN_FEEDS_STATUS_MESSAGE to "Imported 3 feeds from OPML"
                )
            assertEquals(
                "Imported 3 feeds from OPML",
                consumeOpenFeedsTabStatusExtras(extras::get, extras::remove),
            )
            assertNull(consumeOpenFeedsTabStatusExtras(extras::get, extras::remove))
        }

    private fun sampleItemRow(
        id: String,
        feedId: String,
        feedTitle: String,
        contentType: String = "article",
        audioUrl: String? = null,
    ): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = feedTitle,
            title = "Item $id",
            url = "https://pod.example.com/$id",
            author = "Host",
            summary = "Summary",
            contentText = null,
            contentHtml = "<p>Notes</p>",
            contentType = contentType,
            status = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-06-01T12:00:00Z",
            createdAt = "2026-06-01T12:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = "10:00",
            audioUrl = audioUrl,
        )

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
}
