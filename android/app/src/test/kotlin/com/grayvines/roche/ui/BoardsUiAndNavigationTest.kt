package com.grayvines.roche.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.grayvines.roche.core.DiscussionLink
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.data.RocheRepository
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.boards.BOARD_DEFAULT_PAGE_SIZE
import com.grayvines.roche.data.boards.BOARD_SNAPSHOT_BUFFER_LIMIT
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.boards.HackerNewsSection
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.collectInBackground
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.mockRepository
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.testDispatchers
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.boards.BoardFallbackKind
import com.grayvines.roche.ui.boards.BoardPaginationState
import com.grayvines.roche.ui.boards.BoardReaderUiState
import com.grayvines.roche.ui.boards.BoardStreamFilter
import com.grayvines.roche.ui.boards.BoardsFeatureModel
import com.grayvines.roche.ui.boards.BoardsFeatureState
import com.grayvines.roche.ui.boards.BoardsUiState
import com.grayvines.roche.ui.boards.computeVisibleBoardStream
import com.grayvines.roche.ui.boards.formatBoardCompactComments
import com.grayvines.roche.ui.boards.formatBoardFreshnessLabel
import com.grayvines.roche.ui.boards.formatBoardStoryMetadata
import com.grayvines.roche.ui.boards.hasReadableBoardReaderBody
import com.grayvines.roche.ui.boards.reconcileBoardPaginationFromDao
import com.grayvines.roche.ui.boards.resolveBoardEmptyCopy
import com.grayvines.roche.ui.boards.resolveBoardFallbackModel
import com.grayvines.roche.ui.boards.resolveBoardStoryKindBadge
import com.grayvines.roche.ui.boards.visibleExternalDiscussions
import com.grayvines.roche.ui.reader.ReaderUiState
import com.grayvines.roche.ui.reader.readerBackLabel
import com.grayvines.roche.ui.settings.SettingsUiState
import com.grayvines.roche.ui.settings.formatBoardsUnpinnedSubtitle
import com.grayvines.roche.ui.settings.updateBottomNavSlot
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.RocheNavController
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.SavedNavigationUiState
import com.grayvines.roche.ui.shell.TransientUiState
import com.grayvines.roche.ui.shell.UndoActionKind
import com.grayvines.roche.ui.shell.activeTab
import com.grayvines.roche.ui.shell.boardContextTarget
import com.grayvines.roche.ui.shell.computeChromeFlags
import com.grayvines.roche.ui.shell.editBoardId
import com.grayvines.roche.ui.shell.formatLocalSyncSuccessMessage
import com.grayvines.roche.ui.shell.isAddBoardOpen
import com.grayvines.roche.ui.shell.isUnpinnedDestination
import com.grayvines.roche.ui.shell.popActionForTopKey
import com.grayvines.roche.ui.shell.reduceUiAction
import com.grayvines.roche.ui.shell.resolveAddFabAction
import com.grayvines.roche.ui.shell.resolveInitialBackStack
import com.grayvines.roche.ui.shell.toInitialBoardsState
import com.grayvines.roche.ui.shell.toSavedNavigationUiState
import java.io.File
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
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
class BoardsUiAndNavigationTest {
    @Test
    fun `AppTab BOARDS is pinned in defaultBottomTabs while STARRED remains unpinned and pinnable`() {
        assertTrue(AppTab.BOARDS in AppTab.bottomTabCandidates)
        assertTrue(AppTab.BOARDS in AppTab.defaultBottomTabs)
        assertFalse(AppTab.STARRED in AppTab.defaultBottomTabs)
        assertEquals(
            listOf(AppTab.HOME, AppTab.INBOX, AppTab.LISTS, AppTab.FEEDS, AppTab.BOARDS),
            AppTab.defaultBottomTabs,
        )

        val defaultSettings = Settings()
        assertFalse(defaultSettings.isUnpinnedDestination(AppTab.BOARDS))
        assertTrue(defaultSettings.isUnpinnedDestination(AppTab.STARRED))

        val pinnedTabs = updateBottomNavSlot(AppTab.defaultBottomTabs, 3, AppTab.STARRED)
        assertEquals(AppTab.STARRED, pinnedTabs[3])
        assertTrue(AppTab.hasSettingsAccessTab(pinnedTabs))
        assertFalse(Settings(bottomNavTabs = pinnedTabs).isUnpinnedDestination(AppTab.STARRED))

        assertEquals(
            MainAction.OpenAddBoardSheet,
            resolveAddFabAction(AppTab.BOARDS),
        )
        assertEquals("← Boards", readerBackLabel(ReaderUiState(activeTab = AppTab.BOARDS)))
    }

    @Test
    fun `RocheNavController popActionForTopKey and computeChromeFlags handle BoardReader`() {
        val nav = RocheNavController()
        nav.selectTab(AppTab.BOARDS)
        assertEquals(
            listOf(RocheNavKey.Tab(AppTab.HOME), RocheNavKey.Tab(AppTab.BOARDS)),
            nav.current(),
        )
        val boardTabChrome = computeChromeFlags(RocheNavKey.Tab(AppTab.BOARDS))
        assertTrue(boardTabChrome.showChrome)
        assertTrue(boardTabChrome.showSearchFab)
        assertFalse(boardTabChrome.showAddFab)
        assertTrue(boardTabChrome.hasFab)

        nav.openBoardReader("b-hn", "42001")
        assertEquals(
            listOf(
                RocheNavKey.Tab(AppTab.HOME),
                RocheNavKey.Tab(AppTab.BOARDS),
                RocheNavKey.BoardReader("b-hn", "42001"),
            ),
            nav.current(),
        )
        assertEquals(
            MainAction.CloseBoardReader,
            popActionForTopKey(RocheNavKey.BoardReader("b-hn", "42001")),
        )

        val readerChrome = computeChromeFlags(RocheNavKey.BoardReader("b-hn", "42001"))
        assertFalse(readerChrome.showChrome)
        assertFalse(readerChrome.showSearchFab)
        assertFalse(readerChrome.hasFab)
    }

    @Test
    fun `BoardsFeatureModel and reducers handle selection and modal sheets`(
        @TempDir tempDir: File
    ) = runTest {
        val env = TestRocheEnv(tempDir)
        try {
            val boardsFeature =
                BoardsFeatureModel(
                    scope = backgroundScope,
                    boardRepository = env.repository.boards,
                    catalog = env.repository.catalog,
                    latestBoards = { env.repository.domainStreams.latestBoards },
                )
            val item = sampleBoardItem(boardId = "b-1", externalId = "101", rank = 1)
            var state = reduceUiAction(TransientUiState(), MainAction.SelectTab(AppTab.BOARDS))
            boardsFeature.handleUiAction(MainAction.SelectBoard("b-1"))
            boardsFeature.handleUiAction(
                MainAction.SelectBoardStreamFilter(BoardStreamFilter.DISMISSED)
            )
            boardsFeature.handleUiAction(MainAction.UpdateBoardFilterQuery("sqlite"))
            assertEquals("b-1", boardsFeature.state.value.selectedBoardId)
            assertEquals(BoardStreamFilter.DISMISSED, boardsFeature.state.value.streamFilter)
            assertEquals("sqlite", boardsFeature.state.value.filterQuery)

            state = reduceUiAction(state, MainAction.OpenAddBoardSheet)
            assertTrue(state.activeModal.isAddBoardOpen)
            state = reduceUiAction(state, MainAction.OpenEditBoardSheet("b-1"))
            assertFalse(state.activeModal.isAddBoardOpen)
            assertEquals("b-1", state.activeModal.editBoardId)

            state = reduceUiAction(state, MainAction.OpenBoardReader("b-1", "101", item))
            boardsFeature.handleUiAction(MainAction.OpenBoardReader("b-1", "101", item))
            assertNull(state.activeModal.editBoardId)
            assertEquals("b-1", boardsFeature.state.value.selectedReaderBoardId)
            assertEquals("101", boardsFeature.state.value.selectedReaderExternalId)
            assertTrue(boardsFeature.state.value.readerState?.isLoading == true)

            boardsFeature.handleUiAction(MainAction.CloseBoardReader)
            assertNull(boardsFeature.state.value.selectedReaderBoardId)
        } finally {
            env.close()
        }
    }

    @Test
    fun `saved board navigation state round-trips and prunes missing boards`(
        @TempDir tempDir: File
    ) = runTest {
        val env = TestRocheEnv(tempDir)
        try {
            val savedJson =
                Json.encodeToString(
                    SavedNavigationUiState.serializer(),
                    toSavedNavigationUiState(
                        navBackStack =
                            listOf(
                                RocheNavKey.Tab(AppTab.HOME),
                                RocheNavKey.Tab(AppTab.BOARDS),
                                RocheNavKey.BoardReader("b-1", "101"),
                            ),
                        local = TransientUiState(),
                        boards =
                            BoardsFeatureState(
                                selectedBoardId = "b-1",
                                streamFilter = BoardStreamFilter.DISMISSED,
                                selectedReaderBoardId = "b-1",
                                selectedReaderExternalId = "101",
                            ),
                    ),
                )
            val decoded = Json.decodeFromString(SavedNavigationUiState.serializer(), savedJson)
            val restoredStack = decoded.resolveInitialBackStack()
            assertEquals(AppTab.BOARDS, restoredStack.activeTab)
            val restoredBoards = decoded.toInitialBoardsState(restoredStack)
            assertEquals("b-1", restoredBoards.selectedBoardId)
            assertEquals("101", restoredBoards.selectedReaderExternalId)

            val restoredFeature =
                BoardsFeatureModel(
                    scope = backgroundScope,
                    boardRepository = env.repository.boards,
                    catalog = env.repository.catalog,
                    latestBoards = { env.repository.domainStreams.latestBoards },
                    initialState = restoredBoards,
                )
            restoredFeature.pruneMissingBoardSelection(
                missingBoardId = "b-1",
                missingBoardReaderId = "b-1",
            )
            assertNull(restoredFeature.state.value.selectedBoardId)
            assertNull(restoredFeature.state.value.selectedReaderBoardId)
            assertNull(restoredFeature.state.value.readerState)
        } finally {
            env.close()
        }
    }

    @Test
    fun `computeVisibleBoardStream enforces 30-item window and instant backfill on dismiss`() {
        val buffered =
            (1..BOARD_SNAPSHOT_BUFFER_LIMIT).map { rank ->
                sampleBoardItem(boardId = "b-hn", externalId = rank.toString(), rank = rank)
            }
        val initial =
            computeVisibleBoardStream(
                bufferedItems = buffered,
                pagination = BoardPaginationState(),
                filter = BoardStreamFilter.ACTIVE,
                filterQuery = "",
            )
        assertEquals(BOARD_DEFAULT_PAGE_SIZE, initial.items.size)
        assertEquals(1, initial.items.first().rank)
        assertEquals(30, initial.items.last().rank)
        assertTrue(initial.hasMoreLocalBuffer)
        assertFalse(initial.canLoadMoreLive)

        val withDismissed = buffered.map { item ->
            if (item.rank == 2) item.copy(dismissedAt = "2026-11-23T19:00:00Z") else item
        }
        val backfilled =
            computeVisibleBoardStream(
                bufferedItems = withDismissed,
                pagination = BoardPaginationState(),
                filter = BoardStreamFilter.ACTIVE,
                filterQuery = "",
            )
        assertEquals(BOARD_DEFAULT_PAGE_SIZE, backfilled.items.size)
        assertFalse(backfilled.items.any { it.rank == 2 })
        assertEquals(31, backfilled.items.last().rank)
        assertEquals(1, backfilled.dismissedCount)
    }

    @Test
    fun `computeVisibleBoardStream supports dismissed view inline search and live paging`() {
        val buffered =
            (1..BOARD_SNAPSHOT_BUFFER_LIMIT).map { rank ->
                sampleBoardItem(
                        boardId = "b-hn",
                        externalId = rank.toString(),
                        rank = rank,
                        title = if (rank == 15) "SQLite Deep Dive" else "Story #$rank",
                    )
                    .let { if (rank == 2) it.copy(dismissedAt = "2026-11-23T19:00:00Z") else it }
            }
        val dismissedView =
            computeVisibleBoardStream(
                bufferedItems = buffered,
                pagination = BoardPaginationState(),
                filter = BoardStreamFilter.DISMISSED,
                filterQuery = "",
            )
        assertEquals(listOf("2"), dismissedView.items.map { it.externalId })

        val filtered =
            computeVisibleBoardStream(
                bufferedItems = buffered,
                pagination = BoardPaginationState(),
                filter = BoardStreamFilter.ACTIVE,
                filterQuery = "sqlite",
            )
        assertEquals(listOf("15"), filtered.items.map { it.externalId })

        val fullBuffer =
            computeVisibleBoardStream(
                bufferedItems = buffered,
                pagination = BoardPaginationState(displayLimit = BOARD_SNAPSHOT_BUFFER_LIMIT),
                filter = BoardStreamFilter.ACTIVE,
                filterQuery = "",
            )
        assertEquals(BOARD_SNAPSHOT_BUFFER_LIMIT - 1, fullBuffer.items.size)
        assertFalse(fullBuffer.hasMoreLocalBuffer)
        assertTrue(fullBuffer.canLoadMoreLive)
    }

    @Test
    fun `hasReadableBoardReaderBody blocks auto-finish on loading or failed fallback cards`() {
        assertFalse(
            hasReadableBoardReaderBody(
                isLoading = true,
                isParsing = false,
                extractionFailed = false,
                blocksCount = 3,
                plainParagraphsCount = 0,
                errorMessage = null,
            )
        )
        assertFalse(
            hasReadableBoardReaderBody(
                isLoading = false,
                isParsing = false,
                extractionFailed = true,
                blocksCount = 0,
                plainParagraphsCount = 1,
                errorMessage = null,
            )
        )
        assertFalse(
            hasReadableBoardReaderBody(
                isLoading = false,
                isParsing = false,
                extractionFailed = false,
                blocksCount = 0,
                plainParagraphsCount = 0,
                errorMessage = "timeout",
            )
        )
        assertTrue(
            hasReadableBoardReaderBody(
                isLoading = false,
                isParsing = false,
                extractionFailed = false,
                blocksCount = 2,
                plainParagraphsCount = 0,
                errorMessage = null,
            )
        )
    }

    @Test
    fun `board story badges metadata and freshness formatting handle self posts and paused state`() {
        val askHn =
            sampleBoardItem(
                boardId = "b-1",
                externalId = "200",
                rank = 1,
                title = "Ask HN: Favorite CLI tools?",
                url = "https://news.ycombinator.com/item?id=200",
                discussionUrl = "https://news.ycombinator.com/item?id=200",
                domain = null,
                selfTextHtml = "<p>Tell me yours.</p>",
            )
        assertEquals("Ask HN", resolveBoardStoryKindBadge(askHn))
        val askMeta = formatBoardStoryMetadata(askHn)
        assertTrue(askMeta.startsWith("Ask HN"))
        assertFalse(askMeta.contains("news.ycombinator.com"))

        val arxivAbs =
            sampleBoardItem(
                boardId = "b-1",
                externalId = "201",
                rank = 2,
                url = "https://arxiv.org/abs/2401.12345",
                domain = "arxiv.org",
            )
        val arxivPdf =
            sampleBoardItem(
                boardId = "b-1",
                externalId = "202",
                rank = 3,
                url = "https://arxiv.org/pdf/1706.03762.pdf",
                domain = "arxiv.org",
            )
        val plainPdf =
            sampleBoardItem(
                boardId = "b-1",
                externalId = "203",
                rank = 4,
                url = "https://example.com/whitepaper.pdf",
                domain = "example.com",
            )
        assertEquals("Paper", resolveBoardStoryKindBadge(arxivAbs))
        assertEquals("Paper", resolveBoardStoryKindBadge(arxivPdf))
        assertEquals("PDF", resolveBoardStoryKindBadge(plainPdf))
        assertTrue(formatBoardStoryMetadata(arxivAbs).startsWith("Paper · arxiv.org"))
        assertEquals("142", formatBoardCompactComments(142))
        assertNull(formatBoardCompactComments(0))
        assertNull(formatBoardCompactComments(null))

        val board = sampleBoardSummary(id = "b-1", snapshotFetchedAt = "2026-11-23T19:50:00Z")
        assertEquals(
            "Updated 10m ago",
            formatBoardFreshnessLabel(board, now = Instant.parse("2026-11-23T20:00:00Z")),
        )
        assertEquals("Paused", formatBoardFreshnessLabel(board.copy(isActive = false)))
    }

    @Test
    fun `computeVisibleBoardStream relaxes canLoadMoreLive for under-90 buffer and all-dismissed state`() {
        val underFullBuffer =
            (1..89).map { rank ->
                sampleBoardItem(boardId = "b-hn", externalId = rank.toString(), rank = rank)
            }
        val stream89 =
            computeVisibleBoardStream(
                bufferedItems = underFullBuffer,
                pagination = BoardPaginationState(displayLimit = BOARD_SNAPSHOT_BUFFER_LIMIT),
                filter = BoardStreamFilter.ACTIVE,
                filterQuery = "",
            )
        assertEquals(89, stream89.items.size)
        assertFalse(stream89.hasMoreLocalBuffer)
        assertTrue(stream89.canLoadMoreLive)

        val exhausted =
            computeVisibleBoardStream(
                bufferedItems = underFullBuffer,
                pagination =
                    BoardPaginationState(
                        displayLimit = BOARD_SNAPSHOT_BUFFER_LIMIT,
                        liveExhausted = true,
                    ),
                filter = BoardStreamFilter.ACTIVE,
                filterQuery = "",
            )
        assertFalse(exhausted.canLoadMoreLive)

        val allDismissed =
            (1..10).map { rank ->
                sampleBoardItem(boardId = "b-hn", externalId = rank.toString(), rank = rank)
                    .copy(dismissedAt = "2026-11-23T19:00:00Z")
            }
        val emptyActive =
            computeVisibleBoardStream(
                bufferedItems = allDismissed,
                pagination = BoardPaginationState(),
                filter = BoardStreamFilter.ACTIVE,
                filterQuery = "",
            )
        assertTrue(emptyActive.items.isEmpty())
        assertEquals(10, emptyActive.dismissedCount)
        assertTrue(emptyActive.canLoadMoreLive)
        val (heading, _) =
            resolveBoardEmptyCopy(
                board = sampleBoardSummary(id = "b-hn"),
                streamFilter = BoardStreamFilter.ACTIVE,
                filterQuery = "",
                dismissedCount = emptyActive.dismissedCount,
            )
        assertEquals("All caught up", heading)
    }

    @Test
    fun `resolveBoardFallbackModel distinguishes fetchError bodyless Ask HN and external pages`() {
        val externalItem = sampleBoardItem(boardId = "b-1", externalId = "301", rank = 1)
        val errModel = resolveBoardFallbackModel(externalItem, fetchError = "HTTP 503")
        assertEquals(BoardFallbackKind.FETCH_ERROR, errModel.kind)
        assertEquals("Couldn't load article", errModel.heading)
        assertEquals("HTTP 503", errModel.explanation)
        assertTrue(errModel.showRetryPrimary)
        assertTrue(errModel.showOriginalLink)
        assertFalse(errModel.showDiscussionPrimary)

        val bodylessAskHn =
            sampleBoardItem(
                boardId = "b-1",
                externalId = "302",
                rank = 2,
                title = "Ask HN: Best books on compilers?",
                url = "https://news.ycombinator.com/item?id=302",
                discussionUrl = "https://news.ycombinator.com/item?id=302",
                domain = null,
                selfTextHtml = null,
            )
        val selfModel = resolveBoardFallbackModel(bodylessAskHn, fetchError = null)
        assertEquals(BoardFallbackKind.SELF_POST, selfModel.kind)
        assertEquals("Discussion post", selfModel.heading)
        assertFalse(selfModel.showRetryPrimary)
        assertFalse(selfModel.showOriginalLink)
        assertTrue(selfModel.showDiscussionPrimary)

        val paywallModel = resolveBoardFallbackModel(externalItem, fetchError = null)
        assertEquals(BoardFallbackKind.UNEXTRACTABLE, paywallModel.kind)
        assertEquals("Readable text unavailable", paywallModel.heading)
        assertFalse(paywallModel.showRetryPrimary)
        assertTrue(paywallModel.showOriginalLink)
        assertFalse(paywallModel.showDiscussionPrimary)
    }

    @Test
    fun `visibleExternalDiscussions subtitles and sync messages handle polish edge cases`() {
        val hnDiscussion =
            DiscussionLink(
                source = "hacker_news",
                url = "https://news.ycombinator.com/item?id=555",
                externalId = "555",
                label = "Hacker News",
            )
        val askEntry =
            sampleInboxEntry(
                id = "e-ask",
                url = "https://news.ycombinator.com/item?id=555",
                discussions = listOf(hnDiscussion),
            )
        assertTrue(visibleExternalDiscussions(askEntry).isEmpty())

        val extEntry =
            sampleInboxEntry(
                id = "e-ext",
                url = "https://example.com/deep-dive",
                discussions = listOf(hnDiscussion),
            )
        assertEquals(1, visibleExternalDiscussions(extEntry).size)

        val paused = sampleBoardSummary(id = "b-1", isActive = false)
        assertEquals(
            "Live front pages & Hacker News",
            formatBoardsUnpinnedSubtitle(SettingsUiState()),
        )
        assertEquals(
            "1 paused board",
            formatBoardsUnpinnedSubtitle(SettingsUiState(boards = listOf(paused))),
        )
        assertEquals(
            "2 paused boards",
            formatBoardsUnpinnedSubtitle(
                SettingsUiState(boards = listOf(paused, paused.copy(id = "b-2")))
            ),
        )
        assertEquals(
            "Sources are up to date",
            formatLocalSyncSuccessMessage(hasServer = false, hasActiveBoards = true, count = 0),
        )
        assertEquals(
            "Refreshed 2 sources",
            formatLocalSyncSuccessMessage(hasServer = false, hasActiveBoards = true, count = 2),
        )
    }

    @Test
    fun `reconcileBoardPaginationFromDao links ephemeral items by canonical URL`(
        @TempDir tempDir: File
    ) = runTest {
        val env = TestRocheEnv(tempDir, "reconcile_ephemeral_canon.preferences_pb")
        try {
            env.repository.catalog.ensureSystemSeeded()
            val dao = env.database.dao()
            seedBoardWithStories(env, boardId = "b-hn", count = 0)
            dao.upsertEntry(
                EntryEntity(
                    id = "e-ext",
                    kind = EntryKind.ARTICLE.wireValue,
                    title = "Deep Dive",
                    url = "https://example.com/deep-dive",
                    urlMatchKey = "example.com/deep-dive",
                    createdAt = "2026-11-23T19:00:00Z",
                    updatedAt = "2026-11-23T19:00:00Z",
                )
            )
            env.repository.catalog.addCollectionEntry(STARRED_COLLECTION_ID, "e-ext")
            dao.insertConsumptionLogIgnore(
                ConsumptionLogEntity(
                    id = "log-e-ext",
                    entryId = "e-ext",
                    ts = "2026-11-23T19:00:00Z",
                    status = ConsumptionStatus.CONSUMED.wireValue,
                    createdAt = "2026-11-23T19:00:00Z",
                )
            )
            val ephemeral =
                sampleBoardItem(
                    boardId = "b-hn",
                    externalId = "901",
                    rank = 91,
                    url = "HTTPS://EXAMPLE.COM:443/deep-dive",
                )
            val boardsSnapshot = env.repository.domainStreams.boards.first()
            val reconciled =
                reconcileBoardPaginationFromDao(
                    paginationByBoardId =
                        mapOf("b-hn" to BoardPaginationState(ephemeralItems = listOf(ephemeral))),
                    boardsSnapshot = boardsSnapshot,
                    dao = dao,
                )
            val syncedItem = reconciled["b-hn"]!!.ephemeralItems.single()
            assertEquals("e-ext", syncedItem.linkedEntryId)
            assertTrue(syncedItem.isStarred)
            assertTrue(syncedItem.isFinished)
        } finally {
            env.close()
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class BoardsViewModelIntegrationTest {
    @TempDir lateinit var tempDir: File

    private lateinit var testDispatcher: TestDispatcher
    private var envOrNull: TestRocheEnv? = null
    private val viewModels = mutableListOf<MainViewModel>()

    @BeforeEach
    fun setUp() {
        testDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(testDispatcher)
    }

    @AfterEach
    fun tearDown() {
        viewModels.forEach { vm ->
            vm.playerController.releaseController()
            runBlocking { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        }
        viewModels.clear()
        envOrNull?.close()
        envOrNull = null
        Dispatchers.resetMain()
    }

    @Test
    fun `MainViewModel resets board filters on SelectBoard and clears overlays on jump actions`() =
        runTest {
            val vm = createSeededBoardViewModel("boards_filters_vm.preferences_pb", storyCount = 5)
            val item = sampleBoardItem(boardId = "b-1", externalId = "101", rank = 1)
            vm.dispatch(MainAction.SelectTab(AppTab.BOARDS))
            vm.dispatch(MainAction.SelectBoard("b-1"))
            vm.dispatch(MainAction.SelectBoardStreamFilter(BoardStreamFilter.DISMISSED))
            vm.dispatch(MainAction.UpdateBoardFilterQuery("rust"))
            vm.dispatch(MainAction.OpenBoardStoryContextSheet("b-1", "101", item))
            assertNotNull(vm.transientState.value.activeModal.boardContextTarget)

            vm.dispatch(MainAction.SelectBoard("b-2"))
            assertEquals("b-2", vm.boardsFeature.state.value.selectedBoardId)
            assertEquals(BoardStreamFilter.ACTIVE, vm.boardsFeature.state.value.streamFilter)
            assertEquals("", vm.boardsFeature.state.value.filterQuery)
            assertNull(vm.transientState.value.activeModal.boardContextTarget)

            vm.dispatch(MainAction.OpenBoardReader("b-2", "101", item))
            assertNotNull(vm.boardsFeature.state.value.readerState)
            vm.dispatch(MainAction.FilterByTag("ai"))
            assertNull(vm.boardsFeature.state.value.readerState)

            vm.dispatch(MainAction.OpenBoardReader("b-2", "101", item))
            vm.dispatch(MainAction.FilterByFeed("f-1"))
            assertNull(vm.boardsFeature.state.value.readerState)

            vm.dispatch(MainAction.OpenBoardReader("b-2", "101", item))
            vm.dispatch(MainAction.OpenCatalogCollection("col-1"))
            assertNull(vm.boardsFeature.state.value.selectedReaderBoardId)
            assertNull(vm.boardsFeature.state.value.readerState)
        }

    @Test
    fun `MainViewModel board dismiss undo backfill and local loadMore work end to end`() = runTest {
        val vm = createSeededBoardViewModel("boards_dismiss_vm.preferences_pb", storyCount = 35)
        val boardsJob = collectInBackground(vm.boardsState)
        val shellJob = collectInBackground(vm.shellState)
        val loaded = vm.boardsState.first { !it.isInitialLoading && it.boards.isNotEmpty() }
        assertEquals("board-hn", loaded.activeBoardId)
        val story1 = loaded.boardItemsByBoardId["board-hn"]!!.first()

        vm.dispatch(MainAction.DismissBoardItem("board-hn", story1.externalId, story1.title))
        vm.shellState.first { it.undoEvent?.kind is UndoActionKind.RestoreBoardDismiss }
        val afterDismiss =
            vm.boardsState.first { state ->
                state.boardItemsByBoardId["board-hn"]
                    ?.firstOrNull { it.externalId == story1.externalId }
                    ?.isDismissed == true
            }
        val stream =
            computeVisibleBoardStream(
                bufferedItems = afterDismiss.boardItemsByBoardId["board-hn"].orEmpty(),
                pagination = afterDismiss.paginationByBoardId["board-hn"] ?: BoardPaginationState(),
                filter = BoardStreamFilter.ACTIVE,
                filterQuery = "",
            )
        assertEquals(30, stream.items.size)
        assertEquals(31, stream.items.last().rank)

        vm.dispatch(MainAction.UndoLastArchive)
        vm.boardsState.first { state ->
            state.boardItemsByBoardId["board-hn"]
                ?.firstOrNull { it.externalId == story1.externalId }
                ?.isDismissed == false
        }
        assertNull(vm.shellState.first { it.undoEvent == null }.undoEvent)

        vm.dispatch(MainAction.LoadMoreBoardItems("board-hn"))
        val afterLoadMore =
            vm.boardsState.first { state ->
                val limit = state.paginationByBoardId["board-hn"]?.displayLimit ?: 0
                limit == 60
            }
        assertEquals(60, afterLoadMore.paginationByBoardId["board-hn"]?.displayLimit)
        boardsJob.cancel()
        shellJob.cancel()
    }

    @Test
    fun `MainViewModel board star queue finish and on-demand reader flows work end to end`() =
        runTest {
            val vm = createSeededBoardViewModel("boards_promote_vm.preferences_pb", storyCount = 5)
            val boardsJob = collectInBackground(vm.boardsState)
            val starredJob = collectInBackground(vm.starredState)
            val shellJob = collectInBackground(vm.shellState)
            val loaded = vm.boardsState.first { !it.isInitialLoading && it.boards.isNotEmpty() }
            val story1 = loaded.boardItemsByBoardId["board-hn"]!!.first()

            vm.dispatch(MainAction.ToggleBoardItemStar("board-hn", story1.externalId, story1))
            val afterStar = waitForStoryFlag(vm, story1.externalId) { it.isStarred }
            val starredItem =
                afterStar.boardItemsByBoardId["board-hn"]!!.first {
                    it.externalId == story1.externalId
                }
            val starredAfterPromote =
                vm.starredState.first { starredItem.linkedEntryId in it.entryById }
            val promotedEntry = starredAfterPromote.entryById[starredItem.linkedEntryId]
            assertNotNull(promotedEntry)
            assertFalse(promotedEntry!!.inFeedInbox)
            assertTrue(promotedEntry.discussions.isNotEmpty())

            vm.dispatch(MainAction.ToggleBoardItemStar("board-hn", story1.externalId, starredItem))
            waitForStoryFlag(vm, story1.externalId) { !it.isStarred }

            vm.dispatch(MainAction.ToggleBoardItemQueue("board-hn", story1.externalId, story1))
            val afterQueue = waitForStoryFlag(vm, story1.externalId) { it.isInQueue }
            val queuedItem =
                afterQueue.boardItemsByBoardId["board-hn"]!!.first {
                    it.externalId == story1.externalId
                }
            vm.dispatch(MainAction.ToggleBoardItemQueue("board-hn", story1.externalId, queuedItem))
            waitForStoryFlag(vm, story1.externalId) { !it.isInQueue }

            vm.dispatch(MainAction.OpenBoardReader("board-hn", story1.externalId, story1))
            val readerLoaded =
                vm.boardsState.first { state ->
                    val reader = state.readerState
                    reader?.externalId == story1.externalId && !reader.isLoading
                }
            assertTrue(
                readerLoaded.readerState?.content?.contentHtml.orEmpty().contains("Readable")
            )

            vm.dispatch(MainAction.FinishBoardItem("board-hn", story1.externalId, story1))
            waitForStoryFlag(vm, story1.externalId) { it.isFinished }

            vm.dispatch(
                MainAction.DismissBoardItem("board-hn", story1.externalId, story1.title, true)
            )
            vm.shellState.first { it.undoEvent?.kind is UndoActionKind.RestoreBoardDismiss }
            val afterDismiss = vm.boardsState.first { state -> state.readerState == null }
            assertNull(afterDismiss.readerState)
            assertNull(vm.boardsFeature.state.value.selectedReaderExternalId)
            boardsJob.cancel()
            starredJob.cancel()
            shellJob.cancel()
        }

    @Test
    fun `MainViewModel UnfinishBoardItem clears finished without re-adding to Queue`() = runTest {
        val (vm, _) = createSeededBoardHarness("boards_unfinish_vm.preferences_pb", storyCount = 5)
        val boardsJob = collectInBackground(vm.boardsState)
        val shellJob = collectInBackground(vm.shellState)
        val loaded = vm.boardsState.first { !it.isInitialLoading && it.boards.isNotEmpty() }
        val story1 = loaded.boardItemsByBoardId["board-hn"]!!.first()

        vm.dispatch(MainAction.ToggleBoardItemQueue("board-hn", story1.externalId, story1))
        waitForStoryFlag(vm, story1.externalId) { it.isInQueue }
        vm.shellState.first { it.statusBanner != null }
        vm.dispatch(MainAction.DismissMessages)
        vm.shellState.first { it.statusBanner == null }

        vm.dispatch(
            MainAction.FinishBoardItem("board-hn", story1.externalId, story1, silent = true)
        )
        val afterFinish = waitForStoryFlag(vm, story1.externalId) { it.isFinished && !it.isInQueue }
        assertNull(vm.shellState.value.statusBanner)
        val linkedId =
            requireNotNull(
                afterFinish.boardItemsByBoardId["board-hn"]!!
                    .first { it.externalId == story1.externalId }
                    .linkedEntryId
            )

        vm.dispatch(MainAction.UnfinishBoardItem("board-hn", story1.externalId, linkedId))
        val afterUnfinish = waitForStoryFlag(vm, story1.externalId) { !it.isFinished }
        val unfinishedItem =
            afterUnfinish.boardItemsByBoardId["board-hn"]!!.first {
                it.externalId == story1.externalId
            }
        assertFalse(unfinishedItem.isInQueue)
        boardsJob.cancel()
        shellJob.cancel()
    }

    @Test
    fun `MainViewModel UpdateBoard orderMode and PromoteBoardItemToList work end to end`() =
        runTest {
            val (vm, repo) =
                createSeededBoardHarness("boards_update_list_vm.preferences_pb", storyCount = 5)
            val boardsJob = collectInBackground(vm.boardsState)
            val listsJob = collectInBackground(vm.listsState)
            val loaded = vm.boardsState.first { !it.isInitialLoading && it.boards.isNotEmpty() }
            val story1 = loaded.boardItemsByBoardId["board-hn"]!!.first()

            vm.dispatch(
                MainAction.UpdateBoard(
                    boardId = "board-hn",
                    title = "HN Chronological",
                    orderMode = BoardOrderMode.CHRONOLOGICAL,
                )
            )
            val afterUpdate =
                vm.boardsState.first { state ->
                    val b = state.boards.firstOrNull { it.id == "board-hn" }
                    b?.orderMode == BoardOrderMode.CHRONOLOGICAL && b.title == "HN Chronological"
                }
            assertEquals(BoardOrderMode.CHRONOLOGICAL, afterUpdate.boards.single().orderMode)

            val listId = repo.catalog.createCustomList("Weekend Reads")
            vm.dispatch(
                MainAction.PromoteBoardItemToList(
                    boardId = "board-hn",
                    externalId = story1.externalId,
                    listId = listId,
                    listTitle = "Weekend Reads",
                    item = story1,
                )
            )
            val afterList =
                vm.listsState.first { state ->
                    state.catalog.lists.firstOrNull { it.collectionId == listId }?.entryCount == 1
                }
            vm.boardsFeature.awaitActivePromotionsForTest()
            assertEquals(1, afterList.catalog.lists.first { it.collectionId == listId }.entryCount)
            boardsJob.cancel()
            listsJob.cancel()
        }

    @Test
    fun `BoardsFeatureModel releases promotion guard before status callback so follow-up action is not dropped`() =
        runTest {
            val env =
                TestRocheEnv(
                        tempDir,
                        "boards_guard_handoff.preferences_pb",
                        dispatchers = testDispatchers(testDispatcher),
                    )
                    .also { envOrNull = it }
            seedBoardWithStories(env, boardId = "board-hn", count = 1)
            val story = sampleBoardItem(boardId = "board-hn", externalId = "1001", rank = 1)
            val statusMessages = mutableListOf<String>()
            var sawPromotingDuringBanner = true
            var sawStarredDuringBanner = false
            var followUpJob: Job? = null
            lateinit var feature: BoardsFeatureModel
            feature =
                BoardsFeatureModel(
                    scope = backgroundScope,
                    boardRepository = env.repository.boards,
                    catalog = env.repository.catalog,
                    latestBoards = { env.repository.domainStreams.latestBoards },
                    onShowStatusMessage = { msg ->
                        statusMessages += msg
                        if (msg == "Starred") {
                            val reader = requireNotNull(feature.state.value.readerState)
                            sawPromotingDuringBanner = reader.isPromoting
                            sawStarredDuringBanner = reader.initialItem?.isStarred == true
                            followUpJob =
                                backgroundScope.launch(testDispatcher) {
                                    feature.execute(
                                        MainAction.ToggleBoardItemQueue(
                                            "board-hn",
                                            story.externalId,
                                            story,
                                        )
                                    )
                                }
                        }
                    },
                    initialState =
                        BoardsFeatureState(
                            selectedBoardId = "board-hn",
                            selectedReaderBoardId = "board-hn",
                            selectedReaderExternalId = story.externalId,
                            readerState =
                                BoardReaderUiState(
                                    boardId = "board-hn",
                                    externalId = story.externalId,
                                    initialItem = story,
                                    isLoading = false,
                                ),
                        ),
                )

            feature.execute(MainAction.ToggleBoardItemStar("board-hn", story.externalId, story))
            requireNotNull(followUpJob).join()

            val reader = requireNotNull(feature.state.value.readerState)
            val finalItem = requireNotNull(reader.initialItem)
            assertFalse(sawPromotingDuringBanner)
            assertTrue(sawStarredDuringBanner)
            assertFalse(reader.isPromoting)
            assertTrue(finalItem.isStarred)
            assertTrue(finalItem.isInQueue)
            assertEquals(2, statusMessages.size)
            assertEquals("Starred", statusMessages[0])
            assertTrue(statusMessages[1].startsWith("Added to "))
        }

    private suspend fun waitForStoryFlag(
        vm: MainViewModel,
        externalId: String,
        predicate: (BoardItemView) -> Boolean,
    ): BoardsUiState {
        val state =
            vm.boardsState.first { state ->
                val item =
                    state.boardItemsByBoardId["board-hn"]?.firstOrNull {
                        it.externalId == externalId
                    }
                item != null && predicate(item)
            }
        vm.boardsFeature.awaitActivePromotionsForTest()
        return state
    }

    private suspend fun createSeededBoardViewModel(
        prefsName: String,
        storyCount: Int,
    ): MainViewModel = createSeededBoardHarness(prefsName, storyCount).first

    private suspend fun createSeededBoardHarness(
        prefsName: String,
        storyCount: Int,
    ): Pair<MainViewModel, RocheRepository> {
        val dispatchers = testDispatchers(testDispatcher)
        val env =
            TestRocheEnv(tempDir, prefsName, dispatchers = dispatchers).also { envOrNull = it }
        val fakeTransport = HttpTransport { req ->
            if (req.url == "https://blog.example.com/story-1") {
                HttpResponse(
                    200,
                    "<html><body><article><h1>Story 1</h1><p>Readable body text.</p></article></body></html>",
                )
            } else {
                HttpResponse(404, "not found")
            }
        }
        val repo =
            mockRepository(
                env.database,
                env.settings,
                transport = fakeTransport,
                dispatchers = dispatchers,
            )
        seedBoardWithStories(env, boardId = "board-hn", count = storyCount)
        val vm =
            MainViewModel(
                    repository = repo,
                    settingsRepository = env.settings,
                    savedStateHandle = SavedStateHandle(),
                )
                .also { viewModels.add(it) }
        return vm to repo
    }
}

private fun sampleBoardSummary(
    id: String,
    isActive: Boolean = true,
    snapshotFetchedAt: String? = "2026-11-23T19:50:00Z",
): BoardSummary =
    BoardSummary(
        id = id,
        adapterType = BoardAdapterType.HACKER_NEWS,
        sourceKey = "top",
        sourceUrl = "https://news.ycombinator.com/",
        sourceConfigJson = """{"section":"top"}""",
        title = "Hacker News",
        orderMode = BoardOrderMode.RANKED,
        pollInterval = 30,
        isActive = isActive,
        snapshotFetchedAt = snapshotFetchedAt,
    )

private fun sampleInboxEntry(
    id: String,
    url: String,
    discussions: List<DiscussionLink> = emptyList(),
): InboxEntry =
    InboxEntry(
        id = id,
        feedId = null,
        feedTitle = "Boards",
        title = "Promoted Story",
        url = url,
        author = "pg",
        summary = null,
        contentText = null,
        contentHtml = null,
        contentType = ContentType.ARTICLE,
        status = ItemStatus.UNREAD,
        isFavorite = false,
        isCachedOffline = false,
        publishedAt = "2026-11-23T18:00:00Z",
        createdAt = "2026-11-23T18:00:00Z",
        readProgress = 0.0,
        thumbnailMediaId = null,
        duration = null,
        tags = emptyList(),
        inFeedInbox = false,
        discussions = discussions,
    )

private fun sampleRankedCatalogEntry(entryId: String): RankedCatalogEntry =
    RankedCatalogEntry(
        entry =
            CatalogEntryItem(
                id = entryId,
                kind = EntryKind.ARTICLE,
                title = "Promoted Story",
                creators = emptyList(),
                url = "https://example.com/deep-dive",
                publishedAt = null,
                releaseYear = null,
                summary = null,
                thumbnailUrl = null,
                identifiers = emptyList(),
            ),
        rank = 1,
        mean = 0.0,
        variance = 1.0,
        scoreOutOfTen = 5.0,
        tier = null,
    )

private suspend fun seedBoardWithStories(env: TestRocheEnv, boardId: String, count: Int) {
    val dao = env.database.dao()
    dao.upsertBoard(
        BoardEntity(
            id = boardId,
            adapterType = BoardAdapterType.HACKER_NEWS.wireValue,
            sourceKey = HackerNewsSection.TOP.sourceKey,
            sourceUrl = HackerNewsSection.TOP.sourceUrl,
            sourceConfigJson = HackerNewsSection.TOP.sourceConfigJson,
            title = "Hacker News",
            orderMode = BoardOrderMode.RANKED.wireValue,
            pollInterval = 30,
            isActive = true,
            snapshotFetchedAt = "2026-11-23T19:30:00Z",
            createdAt = "2026-11-23T18:00:00Z",
            updatedAt = "2026-11-23T19:30:00Z",
        )
    )
    val items =
        (1..count).map { rank ->
            BoardItemEntity(
                boardId = boardId,
                externalId = "${1000 + rank}",
                rank = rank,
                title = "HN Story #$rank",
                url = "https://blog.example.com/story-$rank",
                discussionUrl = "https://news.ycombinator.com/item?id=${1000 + rank}",
                author = "author$rank",
                domain = "blog.example.com",
                publishedAt = "2026-11-23T18:00:00Z",
                score = 100 + rank,
                commentCount = 20 + rank,
                summary = null,
                selfTextHtml = null,
                metadataJson = "{}",
                fetchedAt = "2026-11-23T19:30:00Z",
            )
        }
    dao.replaceBoardItemsInTx(boardId, items, "2026-11-23T19:30:00Z")
}

private fun sampleBoardItem(
    boardId: String,
    externalId: String,
    rank: Int,
    title: String = "Sample Story #$rank",
    url: String = "https://example.com/post-$rank",
    discussionUrl: String? = "https://news.ycombinator.com/item?id=$externalId",
    domain: String? = "example.com",
    selfTextHtml: String? = null,
): BoardItemView =
    BoardItemView(
        boardId = boardId,
        externalId = externalId,
        rank = rank,
        title = title,
        url = url,
        discussionUrl = discussionUrl,
        author = "pg",
        domain = domain,
        publishedAt = "2026-11-23T18:00:00Z",
        score = 245,
        commentCount = 142,
        summary = null,
        selfTextHtml = selfTextHtml,
        fetchedAt = "2026-11-23T19:00:00Z",
    )
