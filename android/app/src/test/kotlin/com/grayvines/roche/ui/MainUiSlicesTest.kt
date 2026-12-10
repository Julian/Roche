package com.grayvines.roche.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.data.RepositorySnapshot
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardReaderContent
import com.grayvines.roche.data.catalog.DiaryKindFilter
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.ThemeMode
import com.grayvines.roche.ui.boards.BoardReaderUiState
import com.grayvines.roche.ui.boards.BoardStreamFilter
import com.grayvines.roche.ui.boards.BoardsFeatureModel
import com.grayvines.roche.ui.boards.BoardsFeatureState
import com.grayvines.roche.ui.boards.markBoardReaderLoading
import com.grayvines.roche.ui.catalog.CatalogCollectionFeatureModel
import com.grayvines.roche.ui.catalog.CatalogDetailFeatureModel
import com.grayvines.roche.ui.catalog.CollectionDrawLauncherFeatureModel
import com.grayvines.roche.ui.diary.DiaryFeatureModel
import com.grayvines.roche.ui.inbox.InboxFeedsFeatureModel
import com.grayvines.roche.ui.ranking.RankSessionFeatureModel
import com.grayvines.roche.ui.reader.ReaderFeatureModel
import com.grayvines.roche.ui.search.SearchFeatureModel
import com.grayvines.roche.ui.settings.SettingsFeatureModel
import com.grayvines.roche.ui.shell.ActiveModalSheet
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainUiSliceDeps
import com.grayvines.roche.ui.shell.MainUiSliceStore
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.SLICE_STOP_TIMEOUT_MS
import com.grayvines.roche.ui.shell.SavedNavigationUiState
import com.grayvines.roche.ui.shell.TransientUiState
import com.grayvines.roche.ui.shell.mergeStateTriggers
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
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
class MainUiSlicesTest {
    @TempDir lateinit var tempDir: File

    private var envOrNull: TestRocheEnv? = null
    private val createdViewModels = mutableListOf<MainViewModel>()

    private val env: TestRocheEnv
        get() =
            envOrNull
                ?: TestRocheEnv(tempDir, "main_ui_slices_test.preferences_pb").also {
                    envOrNull = it
                }

    private fun createViewModel(
        savedStateHandle: SavedStateHandle? = null,
        sliceStopTimeoutMillis: Long = SLICE_STOP_TIMEOUT_MS,
    ): MainViewModel =
        MainViewModel(
                repository = env.repository,
                settingsRepository = env.settings,
                savedStateHandle = savedStateHandle,
                sliceStopTimeoutMillis = sliceStopTimeoutMillis,
            )
            .also(createdViewModels::add)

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

    @Test
    fun `search and board slice mutations do not trigger emissions on unrelated feature slices`() =
        runTest {
            seedFeedAndEntries("feed-iso", listOf("iso-1" to "unread"))
            val vm = createViewModel()
            val shell = countEmissions(vm.shellState)
            val boards = countEmissions(vm.boardsState)
            val search = countEmissions(vm.searchState)
            val diary = countEmissions(vm.diaryState)
            val settings = countEmissions(vm.settingsState)

            vm.shellState.first { !it.isInitialLoading && it.inboxUnreadCount == 1 }
            vm.boardsState.first { !it.isInitialLoading }
            vm.searchState.first { it.allEntries.size == 1 }
            vm.diaryState.first { it.diary.isLoaded }
            vm.settingsState.first { it.feeds.size == 1 }
            advanceUntilIdle()

            val shellBefore = shell.count.get()
            val boardsBefore = boards.count.get()
            val diaryBefore = diary.count.get()
            val settingsBefore = settings.count.get()

            vm.dispatch(MainAction.OpenSearch)
            vm.dispatch(MainAction.UpdateSearchQuery("distributed"))
            vm.searchState.first { it.isSearchOpen && it.searchQuery == "distributed" }
            vm.awaitBackgroundUiWorkForTest()

            assertEquals(shellBefore, shell.count.get())
            assertEquals(boardsBefore, boards.count.get())
            assertEquals(diaryBefore, diary.count.get())
            assertEquals(settingsBefore, settings.count.get())

            val searchBefore = search.count.get()
            vm.dispatch(MainAction.UpdateBoardFilterQuery("rust"))
            vm.dispatch(MainAction.SelectBoardStreamFilter(BoardStreamFilter.DISMISSED))
            vm.boardsState.first {
                it.filterQuery == "rust" && it.streamFilter == BoardStreamFilter.DISMISSED
            }

            assertEquals(shellBefore, shell.count.get())
            assertEquals(searchBefore, search.count.get())
            assertEquals(diaryBefore, diary.count.get())
            assertEquals(settingsBefore, settings.count.get())

            listOf(shell, boards, search, diary, settings).forEach { it.job.cancel() }
        }

    @Test
    fun `diary and modal mutations stay isolated from unrelated feature slices`() = runTest {
        seedFeedAndEntries("feed-dm", listOf("dm-1" to "unread"))
        val vm = createViewModel()
        val shell = countEmissions(vm.shellState)
        val boards = countEmissions(vm.boardsState)
        val search = countEmissions(vm.searchState)
        val diary = countEmissions(vm.diaryState)
        val modal = countEmissions(vm.modalState)

        vm.shellState.first { !it.isInitialLoading }
        vm.boardsState.first { !it.isInitialLoading }
        vm.searchState.first { it.allEntries.size == 1 }
        vm.diaryState.first { it.diary.isLoaded }
        vm.modalState.first { it.feeds.size == 1 }
        advanceUntilIdle()

        val shellBefore = shell.count.get()
        val boardsBefore = boards.count.get()
        val searchBefore = search.count.get()
        val modalBefore = modal.count.get()

        vm.dispatch(MainAction.SetDiaryKindFilter(DiaryKindFilter.Only(EntryKind.BOOK)))
        vm.diaryState.first { it.diary.kindFilter == DiaryKindFilter.Only(EntryKind.BOOK) }
        advanceUntilIdle()

        assertEquals(shellBefore, shell.count.get())
        assertEquals(boardsBefore, boards.count.get())
        assertEquals(searchBefore, search.count.get())
        assertEquals(modalBefore, modal.count.get())

        val diaryBeforeModal = diary.count.get()
        vm.dispatch(MainAction.OpenAddSheet(prefilledUrl = "https://example.com/post"))
        val modalOpen = vm.modalState.first { it.activeModal is ActiveModalSheet.AddUrlOrFeed }
        assertTrue(modalOpen.activeModal is ActiveModalSheet.AddUrlOrFeed)
        assertTrue(vm.shellState.first { it.hasOpenModalSheet }.hasOpenModalSheet)

        assertEquals(boardsBefore, boards.count.get())
        assertEquals(searchBefore, search.count.get())
        assertEquals(diaryBeforeModal, diary.count.get())

        vm.dispatch(MainAction.CloseAddSheet)
        vm.modalState.first { it.activeModal == null }
        assertFalse(vm.shellState.first { !it.hasOpenModalSheet }.hasOpenModalSheet)

        listOf(shell, boards, search, diary, modal).forEach { it.job.cancel() }
    }

    @Test
    fun `shellState reports initial load unread count and theme or server updates`() = runTest {
        seedFeedAndEntries(
            feedId = "feed-shell",
            items = listOf("item-1" to "unread", "item-2" to "unread", "item-3" to "archived"),
        )
        val vm = createViewModel()
        val shellJob =
            backgroundScope.launch(UnconfinedTestDispatcher()) { vm.shellState.collect {} }

        val loaded = vm.shellState.first { !it.isInitialLoading && it.inboxUnreadCount == 2 }
        assertFalse(loaded.isInitialLoading)
        assertEquals(2, loaded.inboxUnreadCount)

        env.settings.update {
            it.copy(themeMode = ThemeMode.LIGHT, serverUrl = "https://roche.example.ts.net")
        }
        val updated =
            vm.shellState.first {
                it.themeMode == ThemeMode.LIGHT && it.serverUrl == "https://roche.example.ts.net"
            }
        assertEquals(ThemeMode.LIGHT, updated.themeMode)
        assertEquals("https://roche.example.ts.net", updated.serverUrl)
        shellJob.cancel()
    }

    @Test
    fun `WhileSubscribed resubscription never regresses isInitialLoading or flashes startup state`() =
        runTest {
            seedFeedAndEntries("feed-resub", listOf("resub-1" to "unread"))
            seedBoard("board-resub-1", "HN Front")
            val vm = createViewModel(sliceStopTimeoutMillis = 0L)

            val firstJobs =
                listOf(vm.shellState, vm.boardsState, vm.settingsState).map { collectSlice(it) }
            vm.shellState.first { !it.isInitialLoading && it.inboxUnreadCount == 1 }
            vm.boardsState.first { !it.isInitialLoading && it.boards.size == 1 }
            vm.settingsState.first { it.feeds.size == 1 && it.boards.size == 1 }
            firstJobs.forEach { it.cancelAndJoin() }

            seedFeedAndEntries("feed-resub", listOf("resub-2" to "unread"))
            seedBoard("board-resub-2", "Lobsters")
            env.repository.snapshot.first { it.entries.size == 2 && it.boards.size == 2 }

            val shellLog = recordEmissions(vm.shellState)
            val boardsLog = recordEmissions(vm.boardsState)
            val settingsLog = recordEmissions(vm.settingsState)

            assertFalse(vm.shellState.first { it.inboxUnreadCount == 2 }.isInitialLoading)
            assertFalse(vm.boardsState.first { it.boards.size == 2 }.isInitialLoading)
            assertEquals(2, vm.settingsState.first { it.boards.size == 2 }.boards.size)
            assertTrue(shellLog.items.none { it.isInitialLoading })
            assertTrue(boardsLog.items.none { it.isInitialLoading || it.boards.isEmpty() })
            assertTrue(settingsLog.items.none { it.boards.isEmpty() || it.feeds.isEmpty() })

            listOf(shellLog.job, boardsLog.job, settingsLog.job).forEach { it.cancel() }
        }

    @Test
    fun `empty replayCache resubscription reads live latestSnapshot instead of startup snapshot`() =
        runTest {
            val sharedSnap = MutableSharedFlow<RepositorySnapshot>(replay = 1)
            var currentSnap: RepositorySnapshot? = null
            val store = buildCustomSliceStore(sharedSnap) { currentSnap }

            seedFeedAndEntries("feed-live", listOf("live-1" to "unread"))
            val snap1 = env.repository.snapshot.first { it.entries.size == 1 }
            currentSnap = snap1
            sharedSnap.emit(snap1)
            val job1 = collectSlice(store.shellState)
            assertEquals(1, store.shellState.first { !it.isInitialLoading }.inboxUnreadCount)
            job1.cancelAndJoin()

            seedFeedAndEntries("feed-live", listOf("live-2" to "unread"))
            val snap2 = env.repository.snapshot.first { it.entries.size == 2 }
            currentSnap = snap2
            sharedSnap.resetReplayCache()

            val observed = recordEmissions(store.shellState)
            val latest = store.shellState.first { it.inboxUnreadCount == 2 }
            assertFalse(latest.isInitialLoading)
            assertTrue(observed.items.none { it.isInitialLoading })
            observed.job.cancel()
        }

    @Test
    fun `prewarmed snapshot populates initial BoardsUiState and keeps InboxUiState loading`() =
        runTest {
            seedFeedAndEntries("feed-prewarm", listOf("pre-1" to "unread"))
            seedBoard("board-prewarm", "HN Front")
            env.database
                .boardDao()
                .insertBoardItems(
                    listOf(
                        BoardItemEntity(
                            boardId = "board-prewarm",
                            externalId = "story-prewarm-1",
                            rank = 1,
                            title = "Prewarmed Story",
                            url = "https://example.com/prewarm",
                            fetchedAt = "2026-11-20T00:00:00Z",
                        )
                    )
                )
            val snap =
                env.repository.snapshot.first {
                    it.entries.size == 1 &&
                        it.boards.size == 1 &&
                        it.boardItems["board-prewarm"]?.size == 1
                }
            val store = buildCustomSliceStore(MutableSharedFlow(replay = 1)) { snap }
            assertFalse(store.boardsState.value.isInitialLoading)
            assertEquals(listOf("board-prewarm"), store.boardsState.value.boards.map { it.id })
            assertEquals(1, store.boardsState.value.boardItemsByBoardId["board-prewarm"]?.size)
            assertTrue(store.inboxState.value.isInitialLoading)
        }

    @Test
    fun `settingsState and modalState redact bearer token while preserving hasBearerToken`() =
        runTest {
            seedFeedAndEntries("feed-tok", listOf("tok-1" to "unread"))
            env.settings.update {
                it.copy(serverUrl = "https://roche.example.ts.net", bearerToken = "secret-tok-123")
            }
            val vm = createViewModel()
            val settingsJob =
                backgroundScope.launch(UnconfinedTestDispatcher()) { vm.settingsState.collect {} }
            val modalJob =
                backgroundScope.launch(UnconfinedTestDispatcher()) { vm.modalState.collect {} }

            val settings = vm.settingsState.first { it.hasBearerToken && it.feeds.size == 1 }
            val modal = vm.modalState.first { it.hasBearerToken && it.feeds.size == 1 }

            assertTrue(settings.hasBearerToken)
            assertEquals("", settings.settings.bearerToken)
            assertEquals(1, settings.activeFeeds.size)
            assertTrue(modal.hasBearerToken)
            assertEquals("", modal.settings.bearerToken)

            settingsJob.cancel()
            modalJob.cancel()
        }

    @Test
    fun `readerState matches MainUiState hydration and restores isReaderHydrating from SavedState`() =
        runTest {
            seedFeedAndEntries("feed-rdr", listOf("rdr-1" to "unread"))
            val savedJson =
                coreJson.encodeToString(
                    SavedNavigationUiState.serializer(),
                    SavedNavigationUiState(selectedReaderEntryId = "rdr-1"),
                )
            val handle = SavedStateHandle(mapOf(MainViewModel.SAVED_NAV_JSON_KEY to savedJson))
            val vm = createViewModel(savedStateHandle = handle)

            assertEquals("rdr-1", vm.readerState.value.selectedReaderEntryId)
            assertTrue(vm.readerState.value.isReaderHydrating)

            val readerJob =
                backgroundScope.launch(UnconfinedTestDispatcher()) { vm.readerState.collect {} }
            val uiJob = backgroundScope.launch(UnconfinedTestDispatcher()) { vm.uiState.collect {} }
            val settledReader =
                vm.readerState.first {
                    it.activeReaderEntry?.id == "rdr-1" && !it.isReaderHydrating
                }
            val settledUi =
                vm.uiState.first { it.activeReaderEntry?.id == "rdr-1" && !it.isReaderHydrating }

            assertEquals(settledUi.activeReaderEntry, settledReader.activeReaderEntry)
            assertNotNull(settledReader.entryById["rdr-1"])
            assertEquals(settledUi.isReaderHydrating, settledReader.isReaderHydrating)

            readerJob.cancel()
            uiJob.cancel()
        }

    @Test
    fun `inboxState keeps activeFilter and visibleEntries synchronized`() = runTest {
        seedFeedAndEntries(
            feedId = "feed-inbox",
            items = listOf("u-1" to "unread", "a-1" to "archived"),
        )
        val vm = createViewModel()
        val inboxJob =
            backgroundScope.launch(UnconfinedTestDispatcher()) { vm.inboxState.collect {} }

        val unread = vm.inboxState.first { it.visibleEntries.map { e -> e.id } == listOf("u-1") }
        assertFalse(unread.isInitialLoading)
        assertEquals(InboxFilter.UNREAD, unread.activeFilter)
        assertEquals(2, unread.allEntries.size)

        vm.dispatch(MainAction.SelectFilter(InboxFilter.ARCHIVED))
        val archived =
            vm.inboxState.first {
                it.activeFilter == InboxFilter.ARCHIVED &&
                    it.visibleEntries.map { e -> e.id } == listOf("a-1")
            }
        assertEquals(listOf("a-1"), archived.visibleEntries.map { it.id })
        inboxJob.cancel()
    }

    @Test
    fun `mergeStateTriggers collapses initial StateFlow burst into single emission`() = runTest {
        val f1 = MutableStateFlow(1)
        val f2 = MutableStateFlow("a")
        val f3 = MutableStateFlow(false)
        val emissions = AtomicInteger(0)
        val job =
            backgroundScope.launch(UnconfinedTestDispatcher()) {
                mergeStateTriggers(f1, f2, f3).collect { emissions.incrementAndGet() }
            }

        assertEquals(1, emissions.get())
        f2.value = "b"
        assertEquals(2, emissions.get())
        f3.value = true
        assertEquals(3, emissions.get())
        job.cancel()
    }

    @Test
    fun `markBoardReaderLoading isolates switched story and preserves same-story retry`() {
        val storyItem = sampleBoardItem("board-1", "story-1")
        val storyContent =
            BoardReaderContent(
                boardId = "board-1",
                externalId = "story-1",
                item = storyItem,
                contentHtml = "<p>Cached body</p>",
                contentText = "Cached body",
            )

        val switchedState =
            BoardsFeatureState(
                selectedReaderBoardId = "board-1",
                selectedReaderExternalId = "story-2",
                readerState =
                    BoardReaderUiState(
                        boardId = "board-1",
                        externalId = "story-1",
                        initialItem = storyItem,
                        content = storyContent,
                    ),
            )
        val switched = markBoardReaderLoading(switchedState, "board-1", "story-2", null)
        assertEquals("story-2", switched.readerState?.externalId)
        assertNull(switched.readerState?.initialItem)
        assertNull(switched.readerState?.content)
        assertTrue(switched.readerState?.isLoading == true)

        val retryState =
            BoardsFeatureState(
                selectedReaderBoardId = "board-1",
                selectedReaderExternalId = "story-1",
                readerState =
                    BoardReaderUiState(
                        boardId = "board-1",
                        externalId = "story-1",
                        initialItem = storyItem,
                        content = storyContent,
                        errorMessage = "Network failed",
                    ),
            )
        val retried = markBoardReaderLoading(retryState, "board-1", "story-1", null)
        assertEquals(storyItem, retried.readerState?.initialItem)
        assertEquals(storyContent, retried.readerState?.content)
        assertNull(retried.readerState?.errorMessage)
        assertTrue(retried.readerState?.isLoading == true)
    }

    private fun sampleBoardItem(boardId: String, externalId: String): BoardItemView =
        BoardItemView(
            boardId = boardId,
            externalId = externalId,
            rank = 1,
            title = "Story $externalId",
            url = "https://example.com/$externalId",
            discussionUrl = null,
            author = "Author",
            domain = "example.com",
            publishedAt = "2026-11-20T00:00:00Z",
            score = 10,
            commentCount = 2,
            summary = null,
            selfTextHtml = null,
        )

    private suspend fun seedBoard(boardId: String, title: String) {
        env.database
            .boardDao()
            .upsertBoard(
                BoardEntity(
                    id = boardId,
                    adapterType = "hacker_news",
                    title = title,
                    sourceKey = "hn:$boardId",
                    sourceUrl = "https://news.ycombinator.com",
                    createdAt = "2026-11-20T00:00:00Z",
                    updatedAt = "2026-11-20T00:00:00Z",
                )
            )
    }

    private fun TestScope.buildCustomSliceStore(
        sharedSnap: MutableSharedFlow<RepositorySnapshot>,
        latestSnapshot: () -> RepositorySnapshot?,
    ): MainUiSliceStore =
        MainUiSliceStore(
            MainUiSliceDeps(
                scope = backgroundScope,
                sharedSnapshotFlow = sharedSnap,
                latestSnapshot = latestSnapshot,
                latestSettings = { env.settings.latestSettings },
                settingsFeature = SettingsFeatureModel(env.settings),
                navBackStack = MutableStateFlow(listOf(RocheNavKey.Tab(AppTab.HOME))),
                transientState = MutableStateFlow(TransientUiState()),
                inboxFeedsFeature =
                    InboxFeedsFeatureModel(
                        backgroundScope,
                        env.repository.inbox,
                        env.repository.sync,
                    ),
                readerFeature =
                    ReaderFeatureModel(
                        scope = backgroundScope,
                        inbox = env.repository.inbox,
                        activePlayerIdProvider = { null },
                        onActivePlayerNotesUpdated = { _, _ -> },
                    ),
                searchFeature =
                    SearchFeatureModel(
                        backgroundScope,
                        env.repository.inbox,
                        env.repository.catalog,
                    ),
                boardsFeature =
                    BoardsFeatureModel(
                        scope = backgroundScope,
                        boardRepository = env.repository.boards,
                        catalog = env.repository.catalog,
                        latestSnapshot = latestSnapshot,
                    ),
                rankSessionFeature =
                    RankSessionFeatureModel(
                        catalog = env.repository.catalog,
                        settingsRepository = env.settings,
                        onShowStatusMessage = {},
                    ),
                drawLauncherFeature =
                    CollectionDrawLauncherFeatureModel(
                        backgroundScope,
                        env.repository::resolveCollectionDrawStreaming,
                    ),
                diaryFeature = DiaryFeatureModel(backgroundScope, env.repository.catalog),
                catalogCollectionFeature =
                    CatalogCollectionFeatureModel(backgroundScope, env.repository.catalog),
                catalogDetailFeature =
                    CatalogDetailFeatureModel(backgroundScope, env.repository.catalog),
                stopTimeoutMillis = 0L,
            )
        )

    private fun TestScope.collectSlice(flow: StateFlow<*>): Job =
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { flow.collect {} }

    private data class RecordedEmissions<T>(val items: CopyOnWriteArrayList<T>, val job: Job)

    private fun <T> TestScope.recordEmissions(flow: StateFlow<T>): RecordedEmissions<T> {
        val items = CopyOnWriteArrayList<T>()
        val job =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                flow.collect { items.add(it) }
            }
        return RecordedEmissions(items, job)
    }

    private suspend fun seedFeedAndEntries(feedId: String, items: List<Pair<String, String>>) {
        val dao = env.database.dao()
        dao.upsertFeed(
            FeedRow(
                id = feedId,
                title = "Feed $feedId",
                url = "https://example.com/$feedId.xml",
                siteUrl = "https://example.com",
                feedType = "rss",
            )
        )
        items.forEachIndexed { idx, (id, status) ->
            dao.upsertItem(
                InboxItemRow(
                    id = id,
                    feedId = feedId,
                    feedTitle = "Feed $feedId",
                    title = "Entry $id",
                    url = "https://example.com/$id",
                    author = null,
                    summary = null,
                    contentText = null,
                    contentHtml = "<p>Body</p>",
                    contentType = "article",
                    status = status,
                    isFavorite = false,
                    isCachedOffline = false,
                    publishedAt = "2026-11-20T0${idx}:00:00Z",
                    createdAt = "2026-11-20T0${idx}:00:00Z",
                    readProgress = 0.0,
                    thumbnailMediaId = null,
                    duration = null,
                )
            )
        }
    }

    private data class EmissionCounter(val count: AtomicInteger, val job: Job)

    private fun <T> TestScope.countEmissions(flow: StateFlow<T>): EmissionCounter {
        val counter = AtomicInteger(0)
        val job =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                flow.collect { counter.incrementAndGet() }
            }
        return EmissionCounter(counter, job)
    }
}
