package com.grayvines.roche.ui

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.ManagedTestDatabase
import com.grayvines.roche.data.TestRocheEnv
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
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.shell.ActiveModalSheet
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import java.io.File
import kotlinx.coroutines.CompletableDeferred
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
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val EDGE_NOW_ISO = "2026-12-22T12:00:00Z"
private const val EDGE_OLDER_ISO = "2026-12-21T12:00:00Z"

@OptIn(ExperimentalCoroutinesApi::class)
class OptimisticEdgeCasesAndCacheSafetyTest {
    @TempDir lateinit var tempDir: File

    private val createdViewModels = mutableListOf<MainViewModel>()
    private var envOrNull: TestRocheEnv? = null

    private val env: TestRocheEnv
        get() =
            envOrNull
                ?: TestRocheEnv(tempDir, "opt_edge_cases_test.preferences_pb").also {
                    envOrNull = it
                }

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
    fun `deferred audio eviction skips re-cached files and custom-list delete preserves cached files`() =
        runTest {
            ManagedTestDatabase().use { managedDb ->
                val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val cacheDir = File(tempDir, "evict_race_cache").apply { mkdirs() }
                val settings =
                    SettingsRepository(
                        PreferenceDataStoreFactory.create(
                            scope = dataStoreScope,
                            produceFile = { File(tempDir, "evict_race.preferences_pb") },
                        )
                    )
                val repo =
                    mockRepository(
                        database = managedDb.database,
                        settings = settings,
                        cacheDir = cacheDir,
                        backgroundScope = bgScope,
                        transport = { HttpResponse(statusCode = 200, body = "fresh-audio-data") },
                    )
                val dao = managedDb.database.dao()
                seedPodcastFeed(dao, "pod-race")
                dao.upsertItem(
                    buildPodcastRow("ep-race", "pod-race", "Race Episode", cached = true)
                )
                dao.upsertItem(
                    buildArticleRow("art-keep", "pod-race", "Kept In Custom List", cached = true)
                )
                val layout = MediaStorageLayout(cacheDir)
                val raceFile =
                    checkNotNull(layout.audioEnclosureFile("ep-race", createParent = true))
                raceFile.writeBytes("old-audio".toByteArray())
                val keptFile = checkNotNull(layout.itemMediaFile("art-keep", "copy.html", true))
                keptFile.writeText("<p>Kept</p>")
                val customListId = repo.catalog.createCustomList("Favorites Shelf")
                repo.catalog.addCollectionEntry(customListId, "art-keep")

                try {
                    withContext(Dispatchers.Default) {
                        repo.inbox.setArchiveStateWithSnapshot("ep-race", archived = true)
                        repo.inbox.restoreStatus("ep-race", ItemStatus.UNREAD)
                        assertTrue(repo.inbox.cacheEntryOffline("ep-race"))
                        assertTrue(repo.inbox.deleteItem("art-keep").isSuccess)
                    }
                    // Drain background deferred evictions and verify neither live file was wiped.
                    bgScope.coroutineContext[Job]?.children?.forEach { it.join() }

                    assertTrue(raceFile.exists())
                    assertEquals(true, dao.getItemStateById("ep-race")?.isCachedOffline)
                    assertTrue(keptFile.exists())
                    assertNotNull(dao.getEntryContentById("art-keep"))
                } finally {
                    bgScope.coroutineContext[Job]?.cancelAndJoin()
                    dataStoreScope.coroutineContext[Job]?.cancelAndJoin()
                }
            }
        }

    @Test
    fun `post-settle undo custom-list delete and missing-entry actions settle without leaks`() =
        runTest {
            val dao = env.database.dao()
            seedArticleFeed(dao, "f-settle")
            dao.upsertItem(buildArticleRow("s-1", "f-settle", "Story 1"))
            dao.upsertItem(buildArticleRow("s-2", "f-settle", "Story 2", EDGE_OLDER_ISO))
            val customListId = env.repository.catalog.createCustomList("Reading Shelf")
            env.repository.catalog.addCollectionEntry(customListId, "s-2")

            val vm = createViewModel()
            val collectors =
                listOf(
                    backgroundScope.launch { vm.shellState.collect {} },
                    backgroundScope.launch { vm.inboxState.collect {} },
                )
            try {
                val initial =
                    vm.inboxState.first {
                        !it.isInitialLoading &&
                            it.visibleEntries.size == 2 &&
                            it.inboxUnreadCount == 2
                    }
                val entry1 = initial.visibleEntries.first { it.id == "s-1" }

                // 1. Dismiss -> settle -> Undo while writeLock held must increment unread count on
                // Frame 1.
                vm.dispatch(MainAction.ToggleArchive(entry1))
                vm.transientState.first { it.optimisticArchives.isEmpty() }
                vm.shellState.first { it.inboxUnreadCount == 1 }

                val (releaseUndo, undoHolder) = holdBackgroundWriteLock(backgroundScope)
                vm.dispatch(MainAction.UndoLastArchive)
                val frame1Undone = vm.shellState.first { it.inboxUnreadCount == 2 }
                assertEquals(2, frame1Undone.inboxUnreadCount)
                releaseUndo.complete(Unit)
                undoHolder.join()
                vm.transientState.first { it.optimisticArchives.isEmpty() }
                assertEquals(2, vm.shellState.value.inboxUnreadCount)

                // 2. Delete custom-list item (keepReadable=true) must settle without leaking
                // overlay.
                vm.dispatch(MainAction.DeleteEntry("s-2"))
                vm.transientState.first { it.optimisticArchives.isEmpty() }
                vm.shellState.first { it.inboxUnreadCount == 1 }
                assertNotNull(dao.getEntryById("s-2"))

                // 3. No-op MarkFeedEntryFinished / UnfinishFeedEntry on missing ID must not leak or
                // inflate count.
                vm.dispatch(MainAction.MarkFeedEntryFinished("missing-entry-id"))
                vm.transientState.first { it.optimisticArchives.isEmpty() }
                vm.dispatch(MainAction.UnfinishFeedEntry("missing-entry-id"))
                vm.transientState.first { it.optimisticArchives.isEmpty() }
                assertEquals(1, vm.shellState.value.inboxUnreadCount)
            } finally {
                collectors.forEach { it.cancel() }
            }
        }

    @Test
    fun `delayed mutation completion never closes a newly opened Entry B or Feed B context sheet`() =
        runTest {
            val dao = env.database.dao()
            seedArticleFeed(dao, "f-a")
            seedArticleFeed(dao, "f-b")
            dao.upsertItem(buildArticleRow("e-a", "f-a", "Entry A"))
            dao.upsertItem(buildArticleRow("e-b", "f-b", "Entry B", EDGE_OLDER_ISO))

            val vm = createViewModel()
            val collectors =
                listOf(
                    backgroundScope.launch { vm.shellState.collect {} },
                    backgroundScope.launch { vm.inboxState.collect {} },
                )
            try {
                vm.inboxState.first { !it.isInitialLoading && it.visibleEntries.size == 2 }

                // Entry A context sheet -> ToggleWantToRead -> immediately open Entry B while lock
                // held.
                vm.dispatch(MainAction.OpenContextSheet("e-a"))
                vm.shellState.first {
                    (it.activeModal as? ActiveModalSheet.EntryContext)?.entryId == "e-a"
                }
                val (releaseEntry, entryHolder) = holdBackgroundWriteLock(backgroundScope)
                vm.dispatch(MainAction.ToggleWantToRead("e-a"))
                assertNull(vm.transientState.value.activeModal)
                vm.shellState.first { it.activeModal == null }
                vm.dispatch(MainAction.OpenContextSheet("e-b"))
                vm.shellState.first {
                    (it.activeModal as? ActiveModalSheet.EntryContext)?.entryId == "e-b"
                }
                releaseEntry.complete(Unit)
                entryHolder.join()
                vm.shellState.first { it.statusBanner?.startsWith("Added to") == true }
                assertEquals(
                    ActiveModalSheet.EntryContext("e-b"),
                    vm.shellState.value.activeModal,
                )

                // Feed A context sheet -> ToggleFeedArchive -> immediately open Feed B while lock
                // held.
                vm.dispatch(MainAction.OpenFeedContextSheet("f-a"))
                vm.shellState.first {
                    (it.activeModal as? ActiveModalSheet.FeedContext)?.feedId == "f-a"
                }
                val (releaseFeed, feedHolder) = holdBackgroundWriteLock(backgroundScope)
                vm.dispatch(MainAction.ToggleFeedArchive("f-a"))
                assertNull(vm.transientState.value.activeModal)
                vm.shellState.first { it.activeModal == null }
                vm.dispatch(MainAction.OpenFeedContextSheet("f-b"))
                vm.shellState.first {
                    (it.activeModal as? ActiveModalSheet.FeedContext)?.feedId == "f-b"
                }
                releaseFeed.complete(Unit)
                feedHolder.join()
                vm.shellState.first { it.statusBanner?.startsWith("Paused feed") == true }
                assertEquals(
                    ActiveModalSheet.FeedContext("f-b"),
                    vm.shellState.value.activeModal,
                )
            } finally {
                collectors.forEach { it.cancel() }
            }
        }

    @Test
    fun `Home Queue Offline and Search stay consistent across optimistic triage and settlement`() =
        runTest {
            val dao = env.database.dao()
            seedArticleFeed(dao, "f-multi")
            dao.upsertItem(
                buildArticleRow("m-1", "f-multi", "Quantum Mechanics Primer", cached = true)
            )
            dao.upsertItem(
                buildArticleRow("m-2", "f-multi", "Started Deep Dive", EDGE_OLDER_ISO)
                    .copy(readProgress = 0.4)
            )
            env.repository.catalog.logExistingEntry("m-2", ConsumptionStatus.STARTED, null)

            val vm = createViewModel()
            val collectors =
                listOf(
                    backgroundScope.launch { vm.shellState.collect {} },
                    backgroundScope.launch { vm.homeState.collect {} },
                    backgroundScope.launch { vm.queueState.collect {} },
                    backgroundScope.launch { vm.offlineState.collect {} },
                    backgroundScope.launch { vm.searchState.collect {} },
                )
            try {
                vm.homeState.first { !it.isInitialLoading && it.inboxUnreadCount == 2 }
                vm.queueState.first {
                    !it.isInitialLoading && it.inProgressItems.any { item -> item.entryId == "m-2" }
                }
                vm.offlineState.first {
                    !it.isInitialLoading && it.offlineEntries.any { e -> e.id == "m-1" }
                }
                vm.dispatch(MainAction.OpenSearch)
                vm.dispatch(MainAction.UpdateSearchQuery("Quantum"))
                vm.awaitBackgroundUiWorkForTest()
                vm.searchState.first { state -> state.searchResults.any { it.id == "m-1" } }
                val m1 = vm.homeState.value.entryById.getValue("m-1")

                val observedHomeCounts = mutableListOf<Int>()
                val countWatch = backgroundScope.launch {
                    vm.homeState.collect { it.inboxUnreadCount?.let(observedHomeCounts::add) }
                }
                try {
                    val (releaseLock, holder) = holdBackgroundWriteLock(backgroundScope)
                    vm.dispatch(MainAction.ToggleArchive(m1))
                    vm.homeState.first { it.inboxUnreadCount == 1 }
                    releaseLock.complete(Unit)
                    holder.join()
                    vm.transientState.first { it.optimisticArchives.isEmpty() }
                    assertFalse(
                        observedHomeCounts.any { it == 0 },
                        "Home unread count double-decremented: $observedHomeCounts",
                    )

                    val (releaseFin, finHolder) = holdBackgroundWriteLock(backgroundScope)
                    vm.dispatch(MainAction.MarkFeedEntryFinished("m-2"))
                    vm.homeState.first { state ->
                        state.inProgressItems.none { it.entryId == "m-2" }
                    }
                    vm.queueState.first { state ->
                        state.inProgressItems.none { it.entryId == "m-2" }
                    }
                    releaseFin.complete(Unit)
                    finHolder.join()
                    vm.transientState.first { it.optimisticArchives.isEmpty() }

                    // Search result must remain dismissed after settlement (no snap-back).
                    val settledM1 = vm.searchState.value.searchResults.first { it.id == "m-1" }
                    assertTrue(settledM1.isDismissed)

                    // Offline vault removes deleted cached entry immediately while lock held.
                    val (releaseDel, delHolder) = holdBackgroundWriteLock(backgroundScope)
                    vm.dispatch(MainAction.DeleteEntry("m-1"))
                    vm.offlineState.first { state ->
                        state.offlineEntries.none { it.id == "m-1" }
                    }
                    releaseDel.complete(Unit)
                    delHolder.join()
                    vm.transientState.first { it.optimisticArchives.isEmpty() }
                } finally {
                    countWatch.cancel()
                }
                assertFalse(observedHomeCounts.any { it < 0 })
            } finally {
                collectors.forEach { it.cancel() }
            }
        }

    @Test
    fun `Board rapid dismiss-undo-dismiss settles cleanly and PlayAudioEntry opens fullscreen while writeLock held`() =
        runTest {
            val dao = env.database.dao()
            seedPodcastFeed(dao, "pod-play")
            dao.upsertItem(buildPodcastRow("ep-play", "pod-play", "Instant Play Episode"))
            seedBoardStory(dao, "board-rapid", "story-rapid")

            val vm = createViewModel()
            val collectors =
                listOf(
                    backgroundScope.launch { vm.shellState.collect {} },
                    backgroundScope.launch { vm.boardsState.collect {} },
                    backgroundScope.launch { vm.inboxState.collect {} },
                )
            try {
                vm.inboxState.first { !it.isInitialLoading && it.visibleEntries.size == 1 }
                val loadedBoards =
                    vm.boardsState.first {
                        !it.isInitialLoading && it.boardItemsByBoardId["board-rapid"]?.size == 1
                    }
                val story = loadedBoards.boardItemsByBoardId.getValue("board-rapid").first()

                val (releaseLock, holder) = holdBackgroundWriteLock(backgroundScope)

                // Rapid Board Dismiss -> Undo -> Dismiss while writeLock is held.
                vm.dispatch(
                    MainAction.DismissBoardItem("board-rapid", story.externalId, story.title)
                )
                vm.dispatch(MainAction.UndoLastArchive)
                vm.dispatch(
                    MainAction.DismissBoardItem("board-rapid", story.externalId, story.title)
                )

                // PlayAudioEntry must start playback & open fullscreen BEFORE writeLock is
                // released!
                vm.dispatch(MainAction.PlayAudioEntry("ep-play", openFullscreen = true))
                val activePlayer = vm.playerState.first { it.currentEntryId == "ep-play" }
                val fullscreenShell = vm.shellState.first { it.isPlayerFullscreenOpen }
                assertEquals("ep-play", activePlayer.currentEntryId)
                assertTrue(fullscreenShell.isPlayerFullscreenOpen)

                releaseLock.complete(Unit)
                holder.join()

                vm.boardsFeature.state.first { it.optimisticDismissByKey.isEmpty() }
                assertNotNull(dao.getBoardItemState("board-rapid", story.externalId)?.dismissedAt)
                val queuedInbox = vm.inboxState.first { "ep-play" in it.audioQueueEntryIds }
                assertTrue("ep-play" in queuedInbox.audioQueueEntryIds)
            } finally {
                collectors.forEach { it.cancel() }
            }
        }
}

private suspend fun seedArticleFeed(dao: RocheDao, feedId: String) {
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

private suspend fun seedPodcastFeed(dao: RocheDao, feedId: String) {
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

private fun buildArticleRow(
    id: String,
    feedId: String,
    title: String,
    publishedAt: String = EDGE_NOW_ISO,
    cached: Boolean = false,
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
        isCachedOffline = cached,
        publishedAt = publishedAt,
        createdAt = publishedAt,
        readProgress = 0.0,
        thumbnailMediaId = null,
        duration = null,
    )

private fun buildPodcastRow(
    id: String,
    feedId: String,
    title: String,
    cached: Boolean = false,
): InboxItemRow =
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
        isCachedOffline = cached,
        publishedAt = EDGE_NOW_ISO,
        createdAt = EDGE_NOW_ISO,
        readProgress = 0.0,
        thumbnailMediaId = null,
        duration = "12:00",
        audioUrl = "https://$feedId.example.com/$id.mp3",
        entryKind = "podcast_episode",
    )

private suspend fun seedBoardStory(dao: RocheDao, boardId: String, externalId: String) {
    dao.upsertBoard(
        BoardEntity(
            id = boardId,
            adapterType = BoardAdapterType.HACKER_NEWS.wireValue,
            sourceKey = "top",
            sourceUrl = "https://news.ycombinator.com/",
            title = "Hacker News",
            orderMode = BoardOrderMode.RANKED.wireValue,
            createdAt = EDGE_NOW_ISO,
            updatedAt = EDGE_NOW_ISO,
        )
    )
    dao.replaceBoardItemsInTx(
        boardId,
        listOf(
            BoardItemEntity(
                boardId = boardId,
                externalId = externalId,
                title = "Rapid Board Story",
                url = "https://board.example.com/$externalId",
                discussionUrl = "https://news.ycombinator.com/item?id=$externalId",
                author = "bob",
                score = 99,
                commentCount = 12,
                rank = 1,
                fetchedAt = EDGE_NOW_ISO,
            )
        ),
        EDGE_NOW_ISO,
    )
}
