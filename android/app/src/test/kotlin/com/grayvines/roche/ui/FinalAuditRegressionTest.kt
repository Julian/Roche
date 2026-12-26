package com.grayvines.roche.ui

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import com.grayvines.roche.core.deterministicItemId
import com.grayvines.roche.data.ManagedTestDatabase
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.local.AudioQueuePlacement
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.upsertFeeds
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.mockRepository
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.media.MediaStorageLayout
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.ui.boards.BoardsFeatureModel
import com.grayvines.roche.ui.shell.ActiveModalSheet
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.STATUS_DISMISSING
import com.grayvines.roche.ui.shell.STATUS_RESTORING
import com.grayvines.roche.ui.shell.UndoActionKind
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val AUDIT_NOW_ISO = "2026-12-24T12:00:00Z"
private const val AUDIT_OLDER_ISO = "2026-12-23T12:00:00Z"

@OptIn(ExperimentalCoroutinesApi::class)
class FinalAuditRegressionTest {
    @TempDir lateinit var tempDir: File

    private val createdViewModels = mutableListOf<MainViewModel>()
    private var envOrNull: TestRocheEnv? = null

    private val env: TestRocheEnv
        get() =
            envOrNull
                ?: TestRocheEnv(tempDir, "final_audit_test.preferences_pb").also { envOrNull = it }

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterEach
    fun tearDown() {
        createdViewModels.forEach { vm ->
            vm.playerController.releaseController()
            runBlocking { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        }
        createdViewModels.clear()
        envOrNull?.close()
        envOrNull = null
        Dispatchers.resetMain()
    }

    private fun createViewModel(): MainViewModel =
        MainViewModel(repository = env.repository, settingsRepository = env.settings)
            .also(createdViewModels::add)

    private suspend fun holdBackgroundWriteLock(
        scope: CoroutineScope
    ): Pair<CompletableDeferred<Unit>, Job> {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder =
            scope.launch(Dispatchers.Default) {
                env.database.writeLock.withBackgroundLock {
                    entered.complete(Unit)
                    release.await()
                }
            }
        entered.await()
        return release to holder
    }

    @Test
    fun `DestinationStateFlow preserves live modal state across brief unsubscribe inside grace window`() =
        runTest(timeout = 15.seconds) {
            val dao = env.database.dao()
            seedAuditFeed(dao, "f-grace")
            dao.upsertItem(auditArticleRow("e-grace", "f-grace", "Grace Window Story"))

            val vm = createViewModel()
            vm.dispatch(MainAction.OpenContextSheet("e-grace"))

            val firstSub = backgroundScope.launch { vm.modalState.collect {} }
            val loaded = vm.modalState.first { "e-grace" in it.entryById }
            assertEquals("Grace Window Story", loaded.entryById["e-grace"]?.title)

            // Simulate <5s background/foreground (drop subscriptionCount to 0 within stopTimeout).
            firstSub.cancelAndJoin()
            val afterReenter = vm.modalState.value
            assertEquals(ActiveModalSheet.EntryContext("e-grace"), afterReenter.activeModal)
            assertEquals("Grace Window Story", afterReenter.entryById["e-grace"]?.title)
        }

    @Test
    fun `BoardsFeatureModel direct execute DismissBoardItem does not deadlock and clears stale undo on noop`() =
        runTest(timeout = 15.seconds) {
            val dao = env.database.dao()
            seedAuditBoard(dao, "board-direct", "story-direct")
            val undoEvents = mutableListOf<com.grayvines.roche.ui.shell.UndoActionEvent>()
            var clearedUndo = false
            val feature =
                BoardsFeatureModel(
                    scope = backgroundScope,
                    boardRepository = env.repository.boards,
                    catalog = env.repository.catalog,
                    latestBoards = { env.repository.domainStreams.latestBoards },
                    domainStreams = env.repository.domainStreams,
                    onShowUndoAction = undoEvents::add,
                    onClearStaleBoardUndo = { _, _ -> clearedUndo = true },
                )

            feature.execute(
                MainAction.DismissBoardItem("board-direct", "story-direct", "Direct Story")
            )
            assertNotNull(dao.getBoardItemState("board-direct", "story-direct")?.dismissedAt)
            assertTrue(feature.state.value.optimisticDismissByKey.isEmpty())

            // Re-dismissing an already dismissed story is a no-op and clears the bogus undo event.
            feature.execute(
                MainAction.DismissBoardItem("board-direct", "story-direct", "Direct Story")
            )
            assertTrue(clearedUndo)
            assertTrue(feature.state.value.optimisticDismissByKey.isEmpty())

            feature.execute(MainAction.UndismissBoardItem("board-direct", "story-direct"))
            assertNull(dao.getBoardItemState("board-direct", "story-direct")?.dismissedAt)
            assertTrue(feature.state.value.optimisticDismissByKey.isEmpty())
        }

    @Test
    fun `SkipToNextQueuedAudio opens fullscreen immediately and rapid double-skip advances without ping-pong`() =
        runTest(timeout = 15.seconds) {
            val dao = env.database.dao()
            seedAuditPodcastFeed(dao, "pod-skip")
            dao.upsertItem(auditPodcastRow("ep-1", "pod-skip", "Episode 1"))
            dao.upsertItem(auditPodcastRow("ep-2", "pod-skip", "Episode 2"))
            dao.upsertItem(auditPodcastRow("ep-3", "pod-skip", "Episode 3"))
            env.repository.audioQueue.enqueue("ep-1", AudioQueuePlacement.END)
            env.repository.audioQueue.enqueue("ep-2", AudioQueuePlacement.END)
            env.repository.audioQueue.enqueue("ep-3", AudioQueuePlacement.END)

            val vm = createViewModel()
            val shellJob = backgroundScope.launch { vm.shellState.collect {} }
            val (releaseLock, holder) = holdBackgroundWriteLock(backgroundScope)
            try {
                vm.shellState.first { !it.isInitialLoading }

                // Skip from idle -> must start ep-1 & open fullscreen BEFORE writeLock releases.
                vm.dispatch(MainAction.SkipToNextQueuedAudio)
                vm.playerState.first { it.currentEntryId == "ep-1" }
                vm.shellState.first { it.isPlayerFullscreenOpen }

                // Rapid double-skip while writeLock is STILL held: ep-1 -> ep-2 -> ep-3 (no bounce
                // to ep-1!).
                vm.dispatch(MainAction.SkipToNextQueuedAudio)
                vm.playerState.first { it.currentEntryId == "ep-2" }
                vm.dispatch(MainAction.SkipToNextQueuedAudio)
                vm.playerState.first { it.currentEntryId == "ep-3" }

                releaseLock.complete(Unit)
                holder.join()

                assertEquals("ep-3", vm.playerState.value.currentEntryId)
            } finally {
                releaseLock.complete(Unit)
                holder.cancel()
                shellJob.cancel()
            }
        }

    @Test
    fun `ToggleArchive dismisses in-progress started entry on Frame 1 and late Undo preserves newer Undo`() =
        runTest(timeout = 15.seconds) {
            val dao = env.database.dao()
            seedAuditFeed(dao, "f-inprog")
            dao.upsertItem(
                auditArticleRow("ip-1", "f-inprog", "Started Story 1").copy(readProgress = 0.4)
            )
            dao.upsertItem(auditArticleRow("ip-2", "f-inprog", "Story 2", AUDIT_OLDER_ISO))
            env.repository.catalog.logExistingEntry("ip-1", ConsumptionStatus.STARTED, null)

            val vm = createViewModel()
            val collectors =
                listOf(
                    backgroundScope.launch { vm.shellState.collect {} },
                    backgroundScope.launch { vm.homeState.collect {} },
                    backgroundScope.launch { vm.queueState.collect {} },
                    backgroundScope.launch { vm.inboxState.collect {} },
                )
            var releaseLock: CompletableDeferred<Unit>? = null
            var holder: Job? = null
            try {
                vm.homeState.first {
                    !it.isInitialLoading &&
                        it.inProgressItems.any { item -> item.entryId == "ip-1" }
                }
                vm.queueState.first {
                    !it.isInitialLoading &&
                        it.inProgressItems.any { item -> item.entryId == "ip-1" }
                }
                val ip1 = vm.homeState.value.entryById.getValue("ip-1")
                val ip2 = vm.homeState.value.entryById.getValue("ip-2")

                val lockHandle = holdBackgroundWriteLock(backgroundScope)
                releaseLock = lockHandle.first
                holder = lockHandle.second
                vm.dispatch(MainAction.ToggleArchive(ip1))
                // Frame 1: ip-1 must vanish from Home & Queue inProgressItems (no
                // StartedCatalogItem zombie).
                vm.homeState.first { it.inProgressItems.none { item -> item.entryId == "ip-1" } }
                vm.queueState.first { it.inProgressItems.none { item -> item.entryId == "ip-1" } }

                // Tap Undo for ip-1, then immediately dismiss ip-2 -> late Undo must NOT clobber
                // ip-2's Undo!
                vm.dispatch(MainAction.UndoLastArchive)
                vm.dispatch(MainAction.ToggleArchive(ip2))
                val ip2Undo =
                    vm.transientState.value.undoEvent?.kind as? UndoActionKind.RestoreEntryArchive
                assertEquals("ip-2", ip2Undo?.itemId)
                vm.shellState.first {
                    (it.undoEvent?.kind as? UndoActionKind.RestoreEntryArchive)?.itemId == "ip-2"
                }

                releaseLock.complete(Unit)
                holder.join()
                vm.transientState.first { it.optimisticArchives.isEmpty() }

                val remainingUndo =
                    vm.transientState.value.undoEvent?.kind as? UndoActionKind.RestoreEntryArchive
                assertEquals("ip-2", remainingUndo?.itemId)
                vm.shellState.first {
                    (it.undoEvent?.kind as? UndoActionKind.RestoreEntryArchive)?.itemId == "ip-2"
                }
            } finally {
                releaseLock?.complete(Unit)
                holder?.cancel()
                collectors.forEach { it.cancel() }
            }
        }

    @Test
    fun `batch dismiss shows immediate feedback clears on empty match and deep-search star stays settled`() =
        runTest(timeout = 15.seconds) {
            val dao = env.database.dao()
            seedAuditFeed(dao, "f-batch")
            dao.upsertItem(auditArticleRow("b-1", "f-batch", "Unique Deep Search Alpha"))

            val vm = createViewModel()
            val collectors =
                listOf(
                    backgroundScope.launch { vm.shellState.collect {} },
                    backgroundScope.launch { vm.inboxState.collect {} },
                    backgroundScope.launch { vm.searchState.collect {} },
                )
            var releaseBatch: CompletableDeferred<Unit>? = null
            var batchHolder: Job? = null
            var releaseUndo: CompletableDeferred<Unit>? = null
            var undoHolder: Job? = null
            try {
                vm.inboxState.first { !it.isInitialLoading && it.visibleEntries.size == 1 }
                vm.dispatch(MainAction.OpenSearch)
                vm.dispatch(MainAction.UpdateSearchQuery("Alpha"))
                vm.awaitBackgroundUiWorkForTest()
                vm.searchState.first { it.searchResults.any { e -> e.id == "b-1" } }

                // Deep-search ToggleStar must stay starred after optimisticFavorites settles.
                vm.dispatch(MainAction.ToggleStar("b-1"))
                vm.transientState.first { it.optimisticFavorites.isEmpty() }
                vm.searchState.first { state ->
                    state.searchResults.firstOrNull { it.id == "b-1" }?.isFavorite == true
                }

                // Close search so batch dismiss runs on Inbox; verify immediate "Dismissing…" &
                // "Restoring…".
                vm.dispatch(MainAction.CloseSearch)
                val batchLock = holdBackgroundWriteLock(backgroundScope)
                releaseBatch = batchLock.first
                batchHolder = batchLock.second
                vm.dispatch(MainAction.ArchiveVisibleEntries())
                assertEquals(STATUS_DISMISSING, vm.transientState.value.statusBanner)
                vm.shellState.first { it.statusBanner == STATUS_DISMISSING }
                releaseBatch.complete(Unit)
                batchHolder.join()
                vm.shellState.first { it.undoEvent?.kind is UndoActionKind.RestoreBatchArchive }

                val undoLock = holdBackgroundWriteLock(backgroundScope)
                releaseUndo = undoLock.first
                undoHolder = undoLock.second
                vm.dispatch(MainAction.UndoLastArchive)
                assertEquals(STATUS_RESTORING, vm.transientState.value.statusBanner)
                vm.shellState.first { it.statusBanner == STATUS_RESTORING }
                releaseUndo.complete(Unit)
                undoHolder.join()
                vm.shellState.first { it.statusBanner == "Restored 1 entry" }

                // Empty batch dismiss (olderThanDays = 365) clears "Dismissing…" cleanly.
                vm.dispatch(MainAction.ArchiveVisibleEntries(olderThanDays = 365))
                vm.shellState.first { it.statusBanner == null }
                assertNull(vm.transientState.value.statusBanner)
            } finally {
                releaseBatch?.complete(Unit)
                batchHolder?.cancel()
                releaseUndo?.complete(Unit)
                undoHolder?.cancel()
                collectors.forEach { it.cancel() }
            }
        }

    @Test
    fun `re-sharing local PDF under withItemFileWrite is never wiped by earlier deferred delete eviction`() =
        runTest(timeout = 15.seconds) {
            ManagedTestDatabase().use { managedDb ->
                val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val bgDispatcher = PausableBgDispatcher()
                val bgScope = CoroutineScope(SupervisorJob() + bgDispatcher)
                val cacheDir = File(tempDir, "shared_pdf_race_cache").apply { mkdirs() }
                val settings =
                    SettingsRepository(
                        PreferenceDataStoreFactory.create(
                            scope = dataStoreScope,
                            produceFile = { File(tempDir, "shared_pdf_race.preferences_pb") },
                        )
                    )
                val repo =
                    mockRepository(
                        database = managedDb.database,
                        settings = settings,
                        cacheDir = cacheDir,
                        backgroundScope = bgScope,
                        transport = { HttpResponse(statusCode = 404, body = "") },
                    )
                val pdfBytesV1 =
                    listOf("%PDF-1.7", "1 0 obj", "<<>>", "endobj", "%%EOF")
                        .joinToString(separator = "\n")
                        .toByteArray()
                val pdfBytesV2 =
                    listOf("%PDF-1.7", "2 0 obj", "<< /V 2 >>", "endobj", "%%EOF")
                        .joinToString(separator = "\n")
                        .toByteArray()
                val localPdfUrl = "localpdf://11111111-2222-3333-4444-555555555555/paper.pdf"
                val expectedId = deterministicItemId(null, localPdfUrl)
                try {
                    withContext(Dispatchers.Default) {
                        repo.feeds.addUrlToWantToRead(
                            inputUrl = localPdfUrl,
                            titleOverride = "Paper",
                            forcedContentType = ContentType.PDF,
                            pdfInputStream = ByteArrayInputStream(pdfBytesV1),
                            awaitPdfCacheCopy = true,
                        )
                        // deleteItem captures the eviction epoch inside inWriteTx and queues
                        // evictFilesIfEpochUnchanged on bgScope (paused until resumeAll()).
                        assertTrue(repo.inbox.deleteItem(expectedId).isSuccess)
                        // Re-share writes the new PDF under withItemFileWrite (bumping item epoch)
                        // BEFORE the queued deferred eviction executes.
                        repo.feeds.addUrlToWantToRead(
                            inputUrl = localPdfUrl,
                            titleOverride = "Paper",
                            forcedContentType = ContentType.PDF,
                            pdfInputStream = ByteArrayInputStream(pdfBytesV2),
                            awaitPdfCacheCopy = true,
                            allowOverwriteExistingPdf = true,
                        )
                        // Even if DB isCachedOffline were still false mid-save, the epoch bump
                        // must prevent the earlier deferred eviction from deleting the new PDF.
                        managedDb.database.dao().updateItemCachedOffline(expectedId, false)
                        bgDispatcher.resumeAll()
                        bgScope.coroutineContext[Job]?.children?.forEach { it.join() }
                    }

                    val pdfFile = MediaStorageLayout(cacheDir).sharedPdfFile(expectedId)
                    assertNotNull(pdfFile)
                    assertTrue(pdfFile!!.exists())
                    assertTrue(pdfFile.readBytes().contentEquals(pdfBytesV2))
                } finally {
                    bgDispatcher.resumeAll()
                    bgScope.coroutineContext[Job]?.cancelAndJoin()
                    dataStoreScope.coroutineContext[Job]?.cancelAndJoin()
                }
            }
        }
}

private class PausableBgDispatcher : CoroutineDispatcher() {
    @Volatile private var paused = true
    private val pending = ConcurrentLinkedQueue<Pair<CoroutineContext, Runnable>>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        if (paused) {
            pending.add(context to block)
            if (!paused) {
                drainPending()
            }
        } else {
            Dispatchers.Default.dispatch(context, block)
        }
    }

    fun resumeAll() {
        paused = false
        drainPending()
    }

    private fun drainPending() {
        while (true) {
            val item = pending.poll() ?: break
            Dispatchers.Default.dispatch(item.first, item.second)
        }
    }
}

private suspend fun seedAuditFeed(dao: RocheDao, feedId: String) {
    dao.upsertFeeds(
        listOf(
            FeedRow(
                id = feedId,
                title = "Feed $feedId",
                url = "https://$feedId.example.com/rss",
                siteUrl = "https://$feedId.example.com",
                feedType = "rss",
            )
        )
    )
}

private suspend fun seedAuditPodcastFeed(dao: RocheDao, feedId: String) {
    dao.upsertFeeds(
        listOf(
            FeedRow(
                id = feedId,
                title = "Podcast $feedId",
                url = "https://$feedId.example.com/feed.xml",
                siteUrl = "https://$feedId.example.com",
                feedType = "podcast",
            )
        )
    )
}

private fun auditArticleRow(
    id: String,
    feedId: String,
    title: String,
    publishedAt: String = AUDIT_NOW_ISO,
): InboxItemRow =
    InboxItemRow(
        id = id,
        feedId = feedId,
        feedTitle = "Feed $feedId",
        title = title,
        url = "https://$feedId.example.com/$id",
        author = "Author",
        summary = "Summary $title",
        contentText = "Body $title",
        contentHtml = "<p>Body $title</p>",
        contentType = "article",
        status = "unread",
        isFavorite = false,
        isCachedOffline = false,
        publishedAt = publishedAt,
        createdAt = publishedAt,
        readProgress = 0.0,
        thumbnailMediaId = null,
        duration = null,
    )

private fun auditPodcastRow(id: String, feedId: String, title: String): InboxItemRow =
    InboxItemRow(
        id = id,
        feedId = feedId,
        feedTitle = "Podcast $feedId",
        title = title,
        url = "https://$feedId.example.com/$id",
        author = "Host",
        summary = "Notes",
        contentText = null,
        contentHtml = "<p>Notes</p>",
        contentType = "audio",
        status = "unread",
        isFavorite = false,
        isCachedOffline = false,
        publishedAt = AUDIT_NOW_ISO,
        createdAt = AUDIT_NOW_ISO,
        readProgress = 0.0,
        thumbnailMediaId = null,
        duration = "12:00",
        audioUrl = "https://$feedId.example.com/$id.mp3",
        entryKind = "podcast_episode",
    )

private suspend fun seedAuditBoard(dao: RocheDao, boardId: String, externalId: String) {
    dao.upsertBoard(
        BoardEntity(
            id = boardId,
            adapterType = BoardAdapterType.HACKER_NEWS.wireValue,
            sourceKey = "top",
            sourceUrl = "https://news.ycombinator.com/",
            title = "Hacker News",
            orderMode = BoardOrderMode.RANKED.wireValue,
            createdAt = AUDIT_NOW_ISO,
            updatedAt = AUDIT_NOW_ISO,
        )
    )
    dao.replaceBoardItemsInTx(
        boardId,
        listOf(
            BoardItemEntity(
                boardId = boardId,
                externalId = externalId,
                title = "Direct Story",
                url = "https://board.example.com/$externalId",
                discussionUrl = "https://news.ycombinator.com/item?id=$externalId",
                author = "carol",
                score = 88,
                commentCount = 9,
                rank = 1,
                fetchedAt = AUDIT_NOW_ISO,
            )
        ),
        AUDIT_NOW_ISO,
    )
}
