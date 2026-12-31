package com.grayvines.roche.ui

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.InboxWindowQuery
import com.grayvines.roche.data.ManagedTestDatabase
import com.grayvines.roche.data.RocheRepository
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
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.ui.shell.ActiveModalSheet
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.UndoActionKind
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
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

private const val TEST_NOW_ISO = "2026-12-20T12:00:00Z"
private const val TEST_OLDER_ISO = "2026-12-19T12:00:00Z"
private const val PAGE_1_SYNC_BODY =
    """{"server_peer_id":"server","sync_seq":1,"server_hlc":"001795100000001-0000-server","sync_timestamp":"2026-12-20T12:00:00Z","has_more":true,"active_peers":[],"entries":[]}"""
private const val PAGE_2_SYNC_BODY =
    """{"server_peer_id":"server","sync_seq":2,"server_hlc":"001795100000002-0000-server","sync_timestamp":"2026-12-20T12:00:01Z","has_more":false,"active_peers":[],"entries":[]}"""

@OptIn(ExperimentalCoroutinesApi::class)
class UiResponsivenessAndOptimisticTriageTest {
    @TempDir lateinit var tempDir: File

    private val createdViewModels = mutableListOf<MainViewModel>()
    private var envOrNull: TestRocheEnv? = null

    private val env: TestRocheEnv
        get() =
            envOrNull
                ?: TestRocheEnv(tempDir, "ui_responsiveness_test.preferences_pb").also {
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
        val lockEntered = CompletableDeferred<Unit>()
        val releaseLock = CompletableDeferred<Unit>()
        val holder =
            scope.launch(Dispatchers.Default) {
                env.database.writeLock.withBackgroundLock {
                    lockEntered.complete(Unit)
                    releaseLock.await()
                }
            }
        lockEntered.await()
        return releaseLock to holder
    }

    @Test
    fun `ToggleArchive updates Inbox unread count closes modal and reader and shows undo while writeLock is held`() =
        runTest {
            seedTwoUnreadFeedItems()
            val vm = createViewModel()
            val collectors =
                listOf(
                    backgroundScope.launch { vm.inboxState.collect {} },
                    backgroundScope.launch { vm.shellState.collect {} },
                    backgroundScope.launch { vm.readerState.collect {} },
                )
            try {
                val initial =
                    vm.inboxState.first {
                        !it.isInitialLoading &&
                            it.visibleEntries.size == 2 &&
                            it.inboxUnreadCount == 2
                    }
                vm.shellState.first { !it.isInitialLoading && it.inboxUnreadCount == 2 }
                val entry1 = initial.visibleEntries.first { it.id == "resp-1" }

                vm.dispatch(MainAction.OpenReader(entry1.id))
                vm.dispatch(MainAction.OpenContextSheet(entry1.id))
                vm.shellState.first { it.activeModal is ActiveModalSheet.EntryContext }
                vm.readerState.first { it.selectedReaderEntryId == entry1.id }

                val (releaseLock, holder) = holdBackgroundWriteLock(backgroundScope)
                vm.dispatch(MainAction.ToggleArchive(entry1))

                val optimisticInbox =
                    vm.inboxState.first { state ->
                        state.visibleEntries.map { it.id } == listOf("resp-2") &&
                            state.inboxUnreadCount == 1
                    }
                val optimisticShell =
                    vm.shellState.first { state ->
                        state.inboxUnreadCount == 1 &&
                            state.activeModal == null &&
                            state.undoEvent?.kind is UndoActionKind.RestoreEntryArchive
                    }
                assertEquals(listOf("resp-2"), optimisticInbox.visibleEntries.map { it.id })
                assertNull(vm.readerState.value.selectedReaderEntryId)
                assertEquals(
                    entry1.id,
                    (optimisticShell.undoEvent?.kind as UndoActionKind.RestoreEntryArchive).itemId,
                )

                releaseLock.complete(Unit)
                holder.join()

                vm.transientState.first { it.optimisticArchives.isEmpty() }
                assertEquals("archived", env.database.dao().getItemById(entry1.id)?.status)
                assertEquals(1, vm.shellState.value.inboxUnreadCount)
                assertEquals(listOf("resp-2"), vm.inboxState.value.visibleEntries.map { it.id })
            } finally {
                collectors.forEach { it.cancel() }
            }
        }

    @Test
    fun `rapid ToggleArchive then UndoLastArchive while writeLock is held restores entry cleanly`() =
        runTest {
            seedTwoUnreadFeedItems()
            val vm = createViewModel()
            val collectors =
                listOf(
                    backgroundScope.launch { vm.inboxState.collect {} },
                    backgroundScope.launch { vm.shellState.collect {} },
                )
            try {
                val initial =
                    vm.inboxState.first {
                        !it.isInitialLoading &&
                            it.visibleEntries.size == 2 &&
                            it.inboxUnreadCount == 2
                    }
                vm.shellState.first { !it.isInitialLoading && it.inboxUnreadCount == 2 }
                val entry1 = initial.visibleEntries.first { it.id == "resp-1" }

                val (releaseLock, holder) = holdBackgroundWriteLock(backgroundScope)
                vm.dispatch(MainAction.ToggleArchive(entry1))
                vm.inboxState.first {
                    it.visibleEntries.map { e -> e.id } == listOf("resp-2") &&
                        it.inboxUnreadCount == 1
                }

                vm.dispatch(MainAction.UndoLastArchive)
                val restoredOptimistic =
                    vm.inboxState.first {
                        it.visibleEntries.map { e -> e.id } == listOf("resp-1", "resp-2") &&
                            it.inboxUnreadCount == 2
                    }
                assertEquals(
                    listOf("resp-1", "resp-2"),
                    restoredOptimistic.visibleEntries.map { it.id },
                )
                assertNull(vm.transientState.value.undoEvent)
                vm.shellState.first { it.undoEvent == null }

                releaseLock.complete(Unit)
                holder.join()

                vm.transientState.first { it.optimisticArchives.isEmpty() }
                assertEquals("unread", env.database.dao().getItemById(entry1.id)?.status)
                assertEquals(2, vm.shellState.value.inboxUnreadCount)
                assertEquals(
                    listOf("resp-1", "resp-2"),
                    vm.inboxState.value.visibleEntries.map { it.id },
                )
            } finally {
                collectors.forEach { it.cancel() }
            }
        }

    @Test
    fun `DeleteEntry and DismissBoardItem update UI immediately while writeLock is held`() =
        runTest {
            seedTwoUnreadFeedItems()
            seedBoardWithStory()
            val vm = createViewModel()
            val collectors =
                listOf(
                    backgroundScope.launch { vm.inboxState.collect {} },
                    backgroundScope.launch { vm.boardsState.collect {} },
                    backgroundScope.launch { vm.shellState.collect {} },
                )
            try {
                vm.inboxState.first { !it.isInitialLoading && it.visibleEntries.size == 2 }
                val loadedBoards =
                    vm.boardsState.first {
                        !it.isInitialLoading && it.boardItemsByBoardId["board-resp"]?.size == 1
                    }
                val story = loadedBoards.boardItemsByBoardId.getValue("board-resp").first()
                vm.dispatch(MainAction.OpenBoardReader("board-resp", story.externalId, story))
                vm.dispatch(
                    MainAction.OpenBoardStoryContextSheet("board-resp", story.externalId, story)
                )

                val (releaseLock, holder) = holdBackgroundWriteLock(backgroundScope)
                vm.dispatch(MainAction.DeleteEntry("resp-1"))
                vm.dispatch(
                    MainAction.DismissBoardItem(
                        boardId = "board-resp",
                        externalId = story.externalId,
                        title = story.title,
                        closeReaderIfOpen = true,
                        itemUrl = story.url,
                    )
                )

                val optInbox =
                    vm.inboxState.first { it.visibleEntries.map { e -> e.id } == listOf("resp-2") }
                val optBoards =
                    vm.boardsState.first { state ->
                        val item =
                            state.boardItemsByBoardId["board-resp"]?.firstOrNull {
                                it.externalId == story.externalId
                            }
                        item?.isDismissed == true && state.readerState == null
                    }
                assertNull(vm.boardsFeature.state.value.selectedReaderExternalId)
                assertEquals(listOf("resp-2"), optInbox.visibleEntries.map { it.id })
                assertEquals(0, optBoards.boards.first { it.id == "board-resp" }.visibleItemCount)
                assertNull(vm.transientState.value.activeModal)
                vm.shellState.first {
                    it.activeModal == null &&
                        it.undoEvent?.kind is UndoActionKind.RestoreBoardDismiss
                }

                releaseLock.complete(Unit)
                holder.join()

                vm.transientState.first { it.optimisticArchives.isEmpty() }
                assertNull(env.database.dao().getItemById("resp-1"))
                assertNotNull(
                    env.database
                        .dao()
                        .getBoardItemState("board-resp", story.externalId)
                        ?.dismissedAt
                )
            } finally {
                collectors.forEach { it.cancel() }
            }
        }

    @Test
    fun `DomainStreams flushes local mutations immediately while multi-page pull throttle is active`() =
        runTest {
            val page2Entered = CompletableDeferred<Unit>()
            val releasePage2 = CompletableDeferred<Unit>()
            ManagedTestDatabase().use { managedDb ->
                val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val repo =
                    createPausedMultiPageRepo(
                        managedDb = managedDb,
                        dataStoreScope = dataStoreScope,
                        page2Entered = page2Entered,
                        releasePage2 = releasePage2,
                    )
                seedFeedAndItem(managedDb.database.dao(), "throttle-1", "Throttle Item")

                val observedIds = MutableStateFlow<List<String>>(emptyList())
                val inboxCollector = backgroundScope.launch {
                    repo.domainStreams
                        .inboxStamped(flowOf(InboxWindowQuery(filter = InboxFilter.UNREAD)))
                        .collect { emission ->
                            observedIds.value = emission.data.visibleEntries.map { it.id }
                        }
                }
                try {
                    observedIds.first { it == listOf("throttle-1") }
                    val syncJob = async(Dispatchers.Default) { repo.sync.syncWithServer() }
                    page2Entered.await()
                    assertTrue(repo.sync.isMultiPagePullActive.value)

                    repo.inbox.setArchiveStateWithSnapshot("throttle-1", archived = true)
                    observedIds.first { it.isEmpty() }
                    assertTrue(repo.sync.isMultiPagePullActive.value)

                    releasePage2.complete(Unit)
                    assertTrue(syncJob.await().isSuccess)
                } finally {
                    inboxCollector.cancel()
                    dataStoreScope.coroutineContext[Job]?.cancelAndJoin()
                }
            }
        }

    @Test
    fun `setFeedAutoDownload with backgroundScope returns immediately without awaiting audio download`() =
        runTest {
            val downloadStarted = CompletableDeferred<Unit>()
            val releaseDownload = CompletableDeferred<Unit>()
            ManagedTestDatabase().use { managedDb ->
                val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val settings = createTestSettings(dataStoreScope, "autodl_async.preferences_pb")
                val repo =
                    mockRepository(
                        database = managedDb.database,
                        settings = settings,
                        cacheDir = File(tempDir, "cache").apply { mkdirs() },
                        backgroundScope = bgScope,
                        transport = { req ->
                            if (req.url.endsWith(".mp3")) {
                                downloadStarted.complete(Unit)
                                releaseDownload.await()
                            }
                            HttpResponse(statusCode = 200, body = "audio-bytes")
                        },
                    )
                val dao = managedDb.database.dao()
                seedAutoDownloadPodcast(dao)

                try {
                    withContext(Dispatchers.Default) {
                        repo.feeds.setFeedAutoDownload("pod-feed-1", enabled = true)
                    }
                    assertEquals(true, dao.getFeedById("pod-feed-1")?.autoDownloadEpisodes)
                    assertFalse(releaseDownload.isCompleted)
                    downloadStarted.await()
                } finally {
                    releaseDownload.complete(Unit)
                    bgScope.coroutineContext[Job]?.cancelAndJoin()
                    dataStoreScope.coroutineContext[Job]?.cancelAndJoin()
                }
            }
        }

    private suspend fun createPausedMultiPageRepo(
        managedDb: ManagedTestDatabase,
        dataStoreScope: CoroutineScope,
        page2Entered: CompletableDeferred<Unit>,
        releasePage2: CompletableDeferred<Unit>,
    ): RocheRepository {
        val settings = createTestSettings(dataStoreScope, "throttle_flush.preferences_pb")
        settings.update {
            it.copy(
                serverUrl = "https://roche.tail123.ts.net",
                bearerToken = "tok",
                peerId = "android-peer",
                lastPeerSyncCursor = "0",
            )
        }
        var calls = 0
        return mockRepository(
            database = managedDb.database,
            settings = settings,
            transport = {
                calls++
                if (calls == 1) {
                    HttpResponse(statusCode = 200, body = PAGE_1_SYNC_BODY)
                } else {
                    page2Entered.complete(Unit)
                    releasePage2.await()
                    HttpResponse(statusCode = 200, body = PAGE_2_SYNC_BODY)
                }
            },
        )
    }

    private fun createTestSettings(scope: CoroutineScope, fileName: String): SettingsRepository =
        SettingsRepository(
            PreferenceDataStoreFactory.create(
                scope = scope,
                produceFile = { File(tempDir, fileName) },
            )
        )

    private suspend fun seedTwoUnreadFeedItems() {
        val dao = env.database.dao()
        dao.upsertFeeds(
            listOf(
                FeedRow(
                    id = "f-resp",
                    title = "Responsive Feed",
                    url = "https://resp.example.com/rss",
                    siteUrl = "https://resp.example.com",
                    feedType = "rss",
                )
            )
        )
        dao.upsertItem(buildUnreadRow("resp-1", "f-resp", "First Story", TEST_NOW_ISO))
        dao.upsertItem(buildUnreadRow("resp-2", "f-resp", "Second Story", TEST_OLDER_ISO))
    }

    private suspend fun seedFeedAndItem(dao: RocheDao, itemId: String, title: String) {
        dao.upsertFeeds(
            listOf(
                FeedRow(
                    id = "f-throttle",
                    title = "Throttle Feed",
                    url = "https://throttle.example.com/rss",
                    siteUrl = "https://throttle.example.com",
                    feedType = "rss",
                )
            )
        )
        dao.upsertItem(buildUnreadRow(itemId, "f-throttle", title, TEST_NOW_ISO))
    }

    private suspend fun seedAutoDownloadPodcast(dao: RocheDao) {
        dao.upsertFeeds(
            listOf(
                FeedRow(
                    id = "pod-feed-1",
                    title = "Podcast Feed",
                    url = "https://podcast.example.com/feed.xml",
                    siteUrl = "https://podcast.example.com",
                    feedType = "podcast",
                )
            )
        )
        dao.upsertItem(
            InboxItemRow(
                id = "pod-ep-1",
                feedId = "pod-feed-1",
                feedTitle = "Podcast Feed",
                title = "Episode 1",
                url = "https://podcast.example.com/ep1",
                author = "Host",
                summary = "Summary",
                contentText = null,
                contentHtml = "<p>Notes</p>",
                contentType = "audio",
                status = "unread",
                isFavorite = false,
                isCachedOffline = false,
                publishedAt = TEST_NOW_ISO,
                createdAt = TEST_NOW_ISO,
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = "10:00",
                audioUrl = "https://podcast.example.com/ep1.mp3",
                entryKind = "podcast_episode",
            )
        )
    }

    private suspend fun seedBoardWithStory() {
        val dao = env.database.dao()
        dao.upsertBoard(
            BoardEntity(
                id = "board-resp",
                adapterType = BoardAdapterType.HACKER_NEWS.wireValue,
                sourceKey = "top",
                sourceUrl = "https://news.ycombinator.com/",
                title = "Hacker News",
                orderMode = BoardOrderMode.RANKED.wireValue,
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
            )
        )
        dao.replaceBoardItemsInTx(
            "board-resp",
            listOf(
                BoardItemEntity(
                    boardId = "board-resp",
                    externalId = "hn-101",
                    title = "Fast Android UI",
                    url = "https://fast.example.com/android",
                    discussionUrl = "https://news.ycombinator.com/item?id=101",
                    author = "alice",
                    score = 150,
                    commentCount = 42,
                    rank = 1,
                    fetchedAt = TEST_NOW_ISO,
                )
            ),
            TEST_NOW_ISO,
        )
    }
}

private fun buildUnreadRow(
    id: String,
    feedId: String,
    title: String,
    publishedAt: String,
): InboxItemRow =
    InboxItemRow(
        id = id,
        feedId = feedId,
        feedTitle = feedId,
        title = title,
        url = "https://resp.example.com/$id",
        author = "Author",
        summary = "Summary",
        contentText = null,
        contentHtml = "<p>Body</p>",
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
