package com.grayvines.roche.ui

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.InboxWindowQuery
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardReaderContent
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.DiaryKindFilter
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.feeds.YoutubeBackfillCursor
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.mockRepository
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.testDispatchers
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.ThemeMode
import com.grayvines.roche.ui.boards.BoardReaderUiState
import com.grayvines.roche.ui.boards.BoardStreamFilter
import com.grayvines.roche.ui.boards.BoardsFeatureState
import com.grayvines.roche.ui.boards.markBoardReaderLoading
import com.grayvines.roche.ui.catalog.CatalogEntryContextTarget
import com.grayvines.roche.ui.ranking.RankSessionAction
import com.grayvines.roche.ui.shell.ActiveModalSheet
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.SLICE_STOP_TIMEOUT_MS
import com.grayvines.roche.ui.shell.SavedNavigationUiState
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestDispatcher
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

    private lateinit var testDispatcher: TestDispatcher
    private var envOrNull: TestRocheEnv? = null
    private val createdViewModels = mutableListOf<MainViewModel>()

    private val env: TestRocheEnv
        get() =
            envOrNull
                ?: TestRocheEnv(
                        tempDir,
                        "main_ui_slices_test.preferences_pb",
                        dispatchers = testDispatchers(testDispatcher),
                    )
                    .also { envOrNull = it }

    private fun createViewModel(
        initialSavedNavigationState: SavedNavigationUiState? = null,
        sliceStopTimeoutMillis: Long = SLICE_STOP_TIMEOUT_MS,
    ): MainViewModel =
        MainViewModel(
                repository = env.repository,
                settingsRepository = env.settings,
                sliceStopTimeoutMillis = sliceStopTimeoutMillis,
                initialSavedNavigationState = initialSavedNavigationState,
            )
            .also(createdViewModels::add)

    @BeforeEach
    fun setUp() {
        testDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(testDispatcher)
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

            shell.await { !it.isInitialLoading && it.inboxUnreadCount == 1 }
            boards.await { !it.isInitialLoading }
            search.await { it.allEntries.size == 1 && it.catalog.lists.isNotEmpty() }
            diary.await { it.diary.isLoaded }
            settings.await { it.feeds.size == 1 }
            advanceUntilIdle()

            val shellBefore = shell.count.get()
            val boardsBefore = boards.count.get()
            val diaryBefore = diary.count.get()
            val settingsBefore = settings.count.get()

            vm.dispatch(MainAction.OpenSearch)
            vm.dispatch(MainAction.UpdateSearchQuery("distributed"))
            search.await { it.isSearchOpen && it.searchQuery == "distributed" }
            vm.awaitBackgroundUiWorkForTest()

            assertEquals(shellBefore, shell.count.get())
            assertEquals(boardsBefore, boards.count.get())
            assertEquals(diaryBefore, diary.count.get())
            assertEquals(settingsBefore, settings.count.get())

            val searchBefore = search.count.get()
            vm.dispatch(MainAction.UpdateBoardFilterQuery("rust"))
            vm.dispatch(MainAction.SelectBoardStreamFilter(BoardStreamFilter.DISMISSED))
            boards.await {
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

        shell.await { !it.isInitialLoading && it.inboxUnreadCount == 1 }
        boards.await { !it.isInitialLoading }
        search.await { it.allEntries.size == 1 && it.catalog.lists.isNotEmpty() }
        diary.await { it.diary.isLoaded }
        modal.await { it.activeModal == null }
        advanceUntilIdle()

        val shellBefore = shell.count.get()
        val boardsBefore = boards.count.get()
        val searchBefore = search.count.get()
        val modalBefore = modal.count.get()

        vm.dispatch(MainAction.SetDiaryKindFilter(DiaryKindFilter.Only(EntryKind.BOOK)))
        diary.await { it.diary.kindFilter == DiaryKindFilter.Only(EntryKind.BOOK) }
        advanceUntilIdle()

        assertEquals(shellBefore, shell.count.get())
        assertEquals(boardsBefore, boards.count.get())
        assertEquals(searchBefore, search.count.get())
        assertEquals(modalBefore, modal.count.get())

        val diaryBeforeModal = diary.count.get()
        vm.dispatch(MainAction.OpenAddSheet(prefilledUrl = "https://example.com/post"))
        val modalOpen = modal.await { it.activeModal is ActiveModalSheet.AddUrlOrFeed }
        assertTrue(modalOpen.activeModal is ActiveModalSheet.AddUrlOrFeed)
        assertTrue(shell.await { it.hasOpenModalSheet }.hasOpenModalSheet)

        assertEquals(boardsBefore, boards.count.get())
        assertEquals(searchBefore, search.count.get())
        assertEquals(diaryBeforeModal, diary.count.get())

        vm.dispatch(MainAction.CloseAddSheet)
        modal.await { it.activeModal == null }
        assertFalse(shell.await { !it.hasOpenModalSheet }.hasOpenModalSheet)

        listOf(shell, boards, search, diary, modal).forEach { it.job.cancel() }
    }

    @Test
    fun `shellState reports initial load unread count and theme updates while settingsState reports serverUrl`() =
        runTest {
            seedFeedAndEntries(
                feedId = "feed-shell",
                items = listOf("item-1" to "unread", "item-2" to "unread", "item-3" to "archived"),
            )
            val vm = createViewModel()
            val shellJob = backgroundScope.launch(testDispatcher) { vm.shellState.collect {} }
            val settingsJob = backgroundScope.launch(testDispatcher) { vm.settingsState.collect {} }

            val loaded = vm.shellState.first { !it.isInitialLoading && it.inboxUnreadCount == 2 }
            assertFalse(loaded.isInitialLoading)
            assertEquals(2, loaded.inboxUnreadCount)

            env.settings.update {
                it.copy(themeMode = ThemeMode.LIGHT, serverUrl = "https://roche.example.ts.net")
            }
            val updatedShell = vm.shellState.first { it.themeMode == ThemeMode.LIGHT }
            val updatedSettings =
                vm.settingsState.first { it.settings.serverUrl == "https://roche.example.ts.net" }
            assertEquals(ThemeMode.LIGHT, updatedShell.themeMode)
            assertEquals("https://roche.example.ts.net", updatedSettings.settings.serverUrl)
            shellJob.cancel()
            settingsJob.cancel()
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
    fun `resubscription after stopTimeout reflects live DB changes without loading flash`() =
        runTest {
            seedFeedAndEntries("feed-live", listOf("live-1" to "unread"))
            val vm = createViewModel(sliceStopTimeoutMillis = 0L)
            val job1 = collectSlice(vm.shellState)
            assertEquals(1, vm.shellState.first { !it.isInitialLoading }.inboxUnreadCount)
            job1.cancelAndJoin()

            seedFeedAndEntries("feed-live", listOf("live-2" to "unread"))

            val observed = recordEmissions(vm.shellState)
            val latest = vm.shellState.first { it.inboxUnreadCount == 2 }
            assertFalse(latest.isInitialLoading)
            assertTrue(observed.items.none { it.isInitialLoading })
            observed.job.cancel()
        }

    @Test
    fun `prewarmed repository populates initial Home, BoardsUiState, and InboxUiState while cold start stays loading`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val gatedRepo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = { HttpResponse(statusCode = 200, body = "{}") },
                    beforeDomainLoad = { gate.await() },
                    dispatchers = testDispatchers(testDispatcher),
                )
            val coldVm =
                MainViewModel(repository = gatedRepo, settingsRepository = env.settings)
                    .also(createdViewModels::add)
            assertTrue(coldVm.shellState.value.isInitialLoading)
            assertTrue(coldVm.homeState.value.isInitialLoading)
            assertTrue(coldVm.boardsState.value.isInitialLoading)
            assertTrue(coldVm.inboxState.value.isInitialLoading)
            gate.complete(Unit)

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
            env.repository.prewarmColdStart()
            env.repository.domainStreams.boards.first()
            env.repository.domainStreams.inboxStamped(flowOf(InboxWindowQuery())).first()
            val warmVm = createViewModel()
            assertFalse(warmVm.shellState.value.isInitialLoading)
            assertFalse(warmVm.homeState.value.isInitialLoading)
            assertFalse(warmVm.boardsState.value.isInitialLoading)
            assertEquals(listOf("board-prewarm"), warmVm.boardsState.value.boards.map { it.id })
            assertEquals(1, warmVm.boardsState.value.boardItemsByBoardId["board-prewarm"]?.size)
            assertFalse(warmVm.inboxState.value.isInitialLoading)
            assertEquals(listOf("pre-1"), warmVm.inboxState.value.visibleEntries.map { it.id })
        }

    @Test
    fun `settingsState and modalState redact bearer token while preserving hasBearerToken`() =
        runTest {
            seedFeedAndEntries("feed-tok", listOf("tok-1" to "unread"))
            env.settings.update {
                it.copy(serverUrl = "https://roche.example.ts.net", bearerToken = "secret-tok-123")
            }
            val vm = createViewModel()
            val settingsJob = backgroundScope.launch(testDispatcher) { vm.settingsState.collect {} }
            val modalJob = backgroundScope.launch(testDispatcher) { vm.modalState.collect {} }

            val settings = vm.settingsState.first { it.hasBearerToken && it.feeds.size == 1 }
            vm.dispatch(MainAction.OpenAddSheet())
            val modal = vm.modalState.first { it.hasBearerToken }

            assertTrue(settings.hasBearerToken)
            assertEquals("", settings.settings.bearerToken)
            assertEquals(1, settings.activeFeeds.size)
            assertTrue(modal.hasBearerToken)
            assertEquals("", modal.settings.bearerToken)

            vm.dispatch(MainAction.CloseAddSheet)
            settingsJob.cancel()
            modalJob.cancel()
        }

    @Test
    fun `readerState hydrates active entry and restores isReaderHydrating from SavedState`() =
        runTest {
            seedFeedAndEntries("feed-rdr", listOf("rdr-1" to "unread"))
            val saved =
                SavedNavigationUiState(
                    backStack = listOf(RocheNavKey.Tab(AppTab.HOME), RocheNavKey.Reader("rdr-1"))
                )
            val gate = CompletableDeferred<Unit>()
            val gatedRepo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = { HttpResponse(statusCode = 200, body = "{}") },
                    beforeDomainLoad = { gate.await() },
                    dispatchers = testDispatchers(testDispatcher),
                )
            val vm =
                MainViewModel(
                        repository = gatedRepo,
                        settingsRepository = env.settings,
                        initialSavedNavigationState = saved,
                    )
                    .also(createdViewModels::add)
            val initialReader = vm.readerState.value
            assertEquals("rdr-1", initialReader.selectedReaderEntryId)
            assertTrue(
                initialReader.isReaderHydrating || initialReader.readerContent?.itemId == "rdr-1"
            )

            gate.complete(Unit)
            val readerJob = backgroundScope.launch(testDispatcher) { vm.readerState.collect {} }
            val settledReader =
                vm.readerState.first {
                    it.activeReaderEntry?.id == "rdr-1" && !it.isReaderHydrating
                }

            assertEquals("rdr-1", settledReader.activeReaderEntry?.id)
            assertNotNull(settledReader.entryById["rdr-1"])
            assertFalse(settledReader.isReaderHydrating)

            readerJob.cancel()
        }

    @Test
    fun `inboxState keeps activeFilter and visibleEntries synchronized`() = runTest {
        seedFeedAndEntries(
            feedId = "feed-inbox",
            items = listOf("u-1" to "unread", "a-1" to "archived"),
        )
        val vm = createViewModel()
        val inboxJob = backgroundScope.launch(testDispatcher) { vm.inboxState.collect {} }

        val unread = vm.inboxState.first { it.visibleEntries.map { e -> e.id } == listOf("u-1") }
        assertFalse(unread.isInitialLoading)
        assertEquals(InboxFilter.UNREAD, unread.activeFilter)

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
    fun `rankSessionState mutations stay isolated from modalState while updating shellState`() =
        runTest {
            env.repository.catalog.logEntry(
                input = UpsertCatalogEntryInput(kind = EntryKind.ALBUM, title = "Kid A"),
                status = ConsumptionStatus.CONSUMED,
            )
            env.repository.catalog.logEntry(
                input = UpsertCatalogEntryInput(kind = EntryKind.ALBUM, title = "In Rainbows"),
                status = ConsumptionStatus.CONSUMED,
            )
            val vm = createViewModel()
            val modal = countEmissions(vm.modalState)
            vm.listsState.first { it.catalog.lists.any { list -> list.entryCount >= 2 } }
            modal.await { it.activeModal == null }
            advanceUntilIdle()

            val modalBefore = modal.count.get()
            vm.dispatch(MainAction.StartRankingSession("albums"))
            assertNotNull(vm.rankSessionState.first { it != null })
            assertTrue(vm.shellState.first { it.hasActiveRankSession }.hasActiveRankSession)
            assertEquals(modalBefore, modal.count.get())

            vm.dispatchRank(RankSessionAction.Close)
            assertNull(vm.rankSessionState.first { it == null })
            assertFalse(vm.shellState.first { !it.hasActiveRankSession }.hasActiveRankSession)
            assertEquals(modalBefore, modal.count.get())
            modal.job.cancel()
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
        env.repository.catalog.ensureSystemSeeded()
    }

    private sealed interface ObservedEmission<out T> {
        data object Unset : ObservedEmission<Nothing>

        data class Seen<T>(val value: T) : ObservedEmission<T>
    }

    private class EmissionCounter<T>(
        val count: AtomicInteger,
        private val latest: MutableStateFlow<ObservedEmission<T>>,
        val job: Job,
    ) {
        suspend fun await(predicate: (T) -> Boolean): T =
            latest.mapNotNull { (it as? ObservedEmission.Seen)?.value }.first(predicate)
    }

    private fun <T> TestScope.countEmissions(flow: StateFlow<T>): EmissionCounter<T> {
        val counter = AtomicInteger(0)
        val latest = MutableStateFlow<ObservedEmission<T>>(ObservedEmission.Unset)
        val job =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                flow.collect { value ->
                    counter.incrementAndGet()
                    latest.value = ObservedEmission.Seen(value)
                }
            }
        return EmissionCounter(counter, latest, job)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class MainUiSlicesLifecycleTest {
    @TempDir lateinit var tempDir: File

    private lateinit var testDispatcher: TestDispatcher
    private var envOrNull: TestRocheEnv? = null
    private val createdViewModels = mutableListOf<MainViewModel>()

    private val env: TestRocheEnv
        get() =
            envOrNull
                ?: TestRocheEnv(
                        tempDir,
                        "main_ui_slices_lifecycle_test.preferences_pb",
                        dispatchers = testDispatchers(testDispatcher),
                    )
                    .also { envOrNull = it }

    @BeforeEach
    fun setUp() {
        testDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(testDispatcher)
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

    private fun createViewModel(
        sliceStopTimeoutMillis: Long = SLICE_STOP_TIMEOUT_MS
    ): MainViewModel =
        MainViewModel(
                repository = env.repository,
                settingsRepository = env.settings,
                sliceStopTimeoutMillis = sliceStopTimeoutMillis,
            )
            .also(createdViewModels::add)

    @Test
    fun `unsubscribed slices expose fresh Frame-1 values and post-timeout resubscription avoids stale flashes`() =
        runTest {
            seedLifecycleFeedAndEntries("feed-fresh", listOf("e-1" to "unread"))
            val vm = createViewModel(sliceStopTimeoutMillis = 0L)
            val homeJob =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.homeState.collect {}
                }
            vm.homeState.first { it.allEntries.any { e -> e.id == "e-1" } }
            env.settings.update {
                it.copy(serverUrl = "https://roche.example.ts.net", bearerToken = "tok-paired")
            }

            // Frame-1 reads on readerState and settingsState reflect cached entry & settings.
            vm.dispatch(MainAction.OpenReader("e-1"))
            assertEquals("e-1", vm.readerState.value.activeReaderEntry?.id)
            assertTrue(vm.settingsState.value.hasBearerToken)
            assertEquals("https://roche.example.ts.net", vm.settingsState.value.settings.serverUrl)

            // Subscribe inboxState, stop after timeout (0ms), mutate DB, then verify resubscription
            // settles to the updated unread set without regressing to isInitialLoading.
            val firstInboxJob =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.inboxState.collect {}
                }
            vm.inboxState.first { it.visibleEntries.map { e -> e.id } == listOf("e-1") }
            firstInboxJob.cancelAndJoin()

            seedLifecycleFeedAndEntries(
                "feed-fresh",
                listOf("e-1" to "archived", "e-2" to "unread"),
            )
            vm.homeState.first { snap -> snap.allEntries.any { it.id == "e-2" } }

            val observedLoading = CopyOnWriteArrayList<Boolean>()
            val secondInboxJob =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.inboxState.collect { st -> observedLoading.add(st.isInitialLoading) }
                }
            val settled =
                vm.inboxState.first { it.visibleEntries.map { e -> e.id } == listOf("e-2") }
            assertEquals(listOf("e-2"), settled.visibleEntries.map { it.id })
            assertTrue(observedLoading.none { it })

            secondInboxJob.cancel()
            homeJob.cancel()
        }

    @Test
    fun `modalState FeedContext gating delivers existing and live backfill updates only while open`() =
        runTest {
            seedLifecycleFeedAndEntries("feed-yt", listOf("yt-1" to "unread"))
            env.settings.settings.first()
            val vm = createViewModel()
            val emissions = AtomicInteger(0)
            val modalJob =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.modalState.collect { emissions.incrementAndGet() }
                }
            advanceUntilIdle()

            val cursor1 = YoutubeBackfillCursor("tok-1", null, null, hasMore = true)
            val closedCountBefore = emissions.get()
            vm.transientState.value =
                vm.transientState.value.copy(
                    backfillingFeedId = "feed-yt",
                    feedBackfillCursors = mapOf("feed-yt" to cursor1),
                )
            advanceUntilIdle()
            assertEquals(closedCountBefore, emissions.get())
            assertNull(vm.modalState.value.backfillingFeedId)
            assertTrue(vm.modalState.value.feedBackfillCursors.isEmpty())

            vm.dispatch(MainAction.OpenFeedContextSheet("feed-yt"))
            val opened = vm.modalState.first { it.activeModal is ActiveModalSheet.FeedContext }
            assertEquals("feed-yt", opened.backfillingFeedId)
            assertEquals(cursor1, opened.feedBackfillCursors["feed-yt"])

            val cursor2 = YoutubeBackfillCursor("tok-2", null, null, hasMore = false)
            vm.transientState.value =
                vm.transientState.value.copy(
                    backfillingFeedId = null,
                    feedBackfillCursors = mapOf("feed-yt" to cursor2),
                )
            val updated = vm.modalState.first { it.feedBackfillCursors["feed-yt"] == cursor2 }
            assertNull(updated.backfillingFeedId)

            vm.dispatch(MainAction.CloseFeedContextSheet)
            vm.modalState.first { it.activeModal == null }
            advanceUntilIdle()
            val afterClose = emissions.get()
            vm.transientState.value =
                vm.transientState.value.copy(
                    backfillingFeedId = "feed-yt",
                    feedBackfillCursors = mapOf("feed-yt" to cursor1),
                )
            advanceUntilIdle()
            assertEquals(afterClose, emissions.get())
            modalJob.cancel()
        }

    @Test
    fun `modalState catalog overlay gating delivers existing and live fallback updates only while open`() =
        runTest {
            val (listId, bookId) = seedCatalogOverlayFixture()
            val vm = createViewModel()
            val emissions = AtomicInteger(0)
            val modalJob =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.modalState.collect { emissions.incrementAndGet() }
                }
            val listsJob =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.listsState.collect {}
                }
            val diaryJob =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.diaryState.collect {}
                }
            vm.dispatch(MainAction.OpenCatalogCollection(listId))
            vm.listsState.first {
                it.activeCollection.isLoaded && it.activeCollection.entries.isNotEmpty()
            }
            vm.diaryState.first { it.diary.entries.isNotEmpty() }
            vm.dispatch(MainAction.UpdateSearchQuery("Dune"))
            vm.awaitBackgroundUiWorkForTest()
            vm.searchState.first { it.workspaceSearch.matchedCatalogEntries.isNotEmpty() }
            advanceUntilIdle()

            assertTrue(vm.modalState.value.activeCollection.entries.isEmpty())
            assertTrue(vm.modalState.value.diaryEntries.isEmpty())
            assertTrue(vm.modalState.value.searchCatalogMatches.isEmpty())

            assertCatalogOverlayLifecycle(vm, listId, bookId, emissions)

            modalJob.cancel()
            listsJob.cancel()
            diaryJob.cancel()
        }

    @Test
    fun `modalState gates detail, logs, membership, and edit payloads strictly to their active modal`() =
        runTest {
            val (listId, bookId) = seedCatalogOverlayFixture()
            val vm = createViewModel()
            val emissions = AtomicInteger(0)
            val modalJob =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.modalState.collect { emissions.incrementAndGet() }
                }
            val detailJob =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.catalogDetailState.collect {}
                }
            advanceUntilIdle()

            vm.dispatch(MainAction.OpenCatalogDetail(bookId))
            val detailLoaded =
                vm.catalogDetailState.first {
                    it.catalogDetail?.entry?.id == bookId && it.catalogDetailLogs?.entryId == bookId
                }
            assertNotNull(detailLoaded.catalogDetailParsedMetadata)

            // Opening EditEntry over full-screen CatalogDetail preserves detail while loading edit.
            vm.dispatch(MainAction.OpenEditEntrySheet(bookId))
            val nestedEdit = vm.modalState.first { it.editingCatalogEntry?.id == bookId }
            assertEquals(bookId, nestedEdit.editingCatalogEntry?.id)
            assertEquals(bookId, vm.catalogDetailState.value.catalogDetail?.entry?.id)

            // Closing edit clears modal editingCatalogEntry while keeping full-screen detail open.
            vm.dispatch(MainAction.CloseEditEntrySheet)
            val backToDetail = vm.modalState.first { it.editingCatalogEntryId == null }
            assertNull(backToDetail.editingCatalogEntry)
            assertEquals(bookId, vm.catalogDetailState.value.catalogDetail?.entry?.id)
            assertEquals(bookId, vm.catalogDetailState.value.catalogDetailLogs?.entryId)

            // Closing CatalogDetail clears detail/logs immediately.
            vm.dispatch(MainAction.CloseCatalogDetail)
            val detailClosed = vm.catalogDetailState.first { it.entryStack.isEmpty() }
            assertNull(detailClosed.catalogDetail)
            assertNull(detailClosed.catalogDetailParsedMetadata)
            assertNull(detailClosed.catalogDetailLogs)

            val ctxTarget = sampleDuneContextTarget(listId, bookId)
            vm.dispatch(MainAction.OpenCatalogEntryContextSheet(ctxTarget))
            val ctxLoaded =
                vm.modalState.first { it.catalogEntryContextMembership?.entryId == bookId }
            assertTrue(listId in ctxLoaded.catalogEntryContextMembership!!.collectionIds)

            // Closing context sheet immediately clears membership with no trailing clear emission.
            vm.dispatch(MainAction.CloseCatalogEntryContextSheet)
            val closed = vm.modalState.first { it.activeModal == null }
            assertNull(closed.catalogEntryContextMembership)
            assertNull(closed.editingCatalogEntry)
            val countAfterClose = emissions.get()
            vm.dispatch(MainAction.UpdateSearchQuery("Dune"))
            vm.awaitBackgroundUiWorkForTest()
            advanceUntilIdle()
            assertEquals(countAfterClose, emissions.get())

            detailJob.cancel()
            modalJob.cancel()
        }

    @Test
    fun `SelectTab clears modal without torn tab state and does not emit on modalState when closed`() =
        runTest {
            seedLifecycleFeedAndEntries("feed-tab", listOf("tab-1" to "unread"))
            env.settings.settings.first()
            val vm = createViewModel()
            val observed = CopyOnWriteArrayList<Pair<ActiveModalSheet?, AppTab>>()
            val modalJob =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.modalState.collect { st -> observed.add(st.activeModal to st.activeTab) }
                }
            advanceUntilIdle()

            // Switching tabs while no modal is open must not emit on modalState.
            val countClosedBefore = observed.size
            vm.dispatch(MainAction.SelectTab(AppTab.FEEDS))
            advanceUntilIdle()
            assertEquals(countClosedBefore, observed.size)

            // Opening AddSheet on FEEDS reflects activeTab = FEEDS; switching tab closes modal
            // cleanly.
            vm.dispatch(MainAction.OpenAddSheet())
            val opened = vm.modalState.first { it.activeModal is ActiveModalSheet.AddUrlOrFeed }
            assertEquals(AppTab.FEEDS, opened.activeTab)

            observed.clear()
            vm.dispatch(MainAction.SelectTab(AppTab.LISTS))
            vm.modalState.first { it.activeModal == null }
            assertTrue(
                observed.none { (modal, tab) ->
                    modal is ActiveModalSheet.AddUrlOrFeed && tab == AppTab.LISTS
                }
            )
            modalJob.cancel()
        }

    @Test
    fun `catalogDetailState gates CatalogDetail payload by entryId across stacked detail switches`() =
        runTest {
            val (_, bookAId) = seedCatalogOverlayFixture()
            val bookBId =
                env.repository.catalog.logEntry(
                    UpsertCatalogEntryInput(
                        kind = EntryKind.BOOK,
                        title = "Dune Messiah",
                        creators = listOf("Frank Herbert"),
                        releaseYear = 1969,
                    ),
                    ConsumptionStatus.CONSUMED,
                )
            val vm = createViewModel()
            val observed = CopyOnWriteArrayList<Pair<String?, String?>>()
            val detailJob =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.catalogDetailState.collect { st ->
                        observed.add(st.topEntryId to st.catalogDetail?.entry?.id)
                    }
                }
            vm.dispatch(MainAction.OpenCatalogDetail(bookAId))
            vm.catalogDetailState.first { it.catalogDetail?.entry?.id == bookAId }

            observed.clear()
            vm.dispatch(MainAction.OpenCatalogDetail(bookBId))
            vm.catalogDetailState.first { it.catalogDetail?.entry?.id == bookBId }
            assertTrue(
                observed.none { (targetId, payloadId) ->
                    targetId == bookBId && payloadId == bookAId
                }
            )
            detailJob.cancel()
        }

    private suspend fun TestScope.assertCatalogOverlayLifecycle(
        vm: MainViewModel,
        listId: String,
        bookId: String,
        emissions: AtomicInteger,
    ) {
        val detailJob =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                vm.catalogDetailState.collect {}
            }
        vm.dispatch(MainAction.OpenCatalogDetail(bookId))
        val detailOpen = vm.catalogDetailState.first { it.topEntryId == bookId }
        assertTrue(detailOpen.activeCollection.entries.any { it.entry.id == bookId })
        assertTrue(detailOpen.diaryEntries.any { it.entryId == bookId })
        assertTrue(detailOpen.searchCatalogMatches.any { it.entry.id == bookId })

        val book2Id =
            env.repository.catalog.logEntry(
                UpsertCatalogEntryInput(kind = EntryKind.BOOK, title = "Dune Messiah"),
                ConsumptionStatus.CONSUMED,
            )
        val liveUpdated =
            vm.catalogDetailState.first { it.diaryEntries.any { d -> d.entryId == book2Id } }
        assertTrue(liveUpdated.diaryEntries.any { it.entryId == book2Id })

        vm.dispatch(MainAction.CloseCatalogDetail)
        vm.catalogDetailState.first { it.entryStack.isEmpty() }
        detailJob.cancel()

        val ctxTarget = sampleDuneContextTarget(listId, bookId)
        vm.dispatch(MainAction.OpenCatalogEntryContextSheet(ctxTarget))
        val ctxOpen = vm.modalState.first { it.activeModal is ActiveModalSheet.CatalogEntryContext }
        assertTrue(ctxOpen.activeCollection.entries.any { it.entry.id == bookId })

        vm.dispatch(MainAction.OpenEditEntrySheet(bookId))
        val editOpen = vm.modalState.first { it.activeModal is ActiveModalSheet.EditCatalogEntry }
        assertTrue(editOpen.diaryEntries.any { it.entryId == bookId })
        assertNull(editOpen.catalogEntryContextMembership)

        vm.dispatch(MainAction.CloseEditEntrySheet)
        val closed = vm.modalState.first { it.activeModal == null }
        assertNull(closed.editingCatalogEntry)
        assertNull(closed.catalogEntryContextMembership)
        advanceUntilIdle()
        val countAfterClose = emissions.get()
        vm.dispatch(MainAction.SetDiaryKindFilter(DiaryKindFilter.Only(EntryKind.BOOK)))
        vm.dispatch(MainAction.UpdateSearchQuery("Messiah"))
        vm.awaitBackgroundUiWorkForTest()
        advanceUntilIdle()
        assertEquals(countAfterClose, emissions.get())
    }

    private fun sampleDuneContextTarget(listId: String, bookId: String): CatalogEntryContextTarget =
        CatalogEntryContextTarget(
            entry =
                CatalogEntryItem(
                    id = bookId,
                    kind = EntryKind.BOOK,
                    title = "Dune",
                    creators = listOf("Frank Herbert"),
                    url = null,
                    publishedAt = null,
                    releaseYear = 1965,
                    summary = null,
                    thumbnailUrl = null,
                    identifiers = emptyList(),
                ),
            sourceCollectionId = listId,
            sourceCollectionTitle = "Sci-Fi",
        )

    private suspend fun seedCatalogOverlayFixture(): Pair<String, String> {
        val catalog = env.repository.catalog
        catalog.ensureSystemSeeded()
        val listId = catalog.createCustomList("Sci-Fi")
        val bookId =
            catalog.logEntry(
                UpsertCatalogEntryInput(
                    kind = EntryKind.BOOK,
                    title = "Dune",
                    creators = listOf("Frank Herbert"),
                    releaseYear = 1965,
                ),
                ConsumptionStatus.CONSUMED,
            )
        catalog.addCollectionEntry(listId, bookId)
        return listId to bookId
    }

    private suspend fun seedLifecycleFeedAndEntries(
        feedId: String,
        items: List<Pair<String, String>>,
    ) {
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
}
