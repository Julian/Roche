package com.grayvines.roche.ui

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.boards.ProjectedBoardsSnapshot
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.ui.boards.BoardReaderUiState
import com.grayvines.roche.ui.boards.BoardsFeatureState
import com.grayvines.roche.ui.boards.applyOpenBoardReaderSelection
import com.grayvines.roche.ui.boards.resolveEffectiveRetainedBoardReader
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainChromeFlags
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.RocheNavController
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.SavedNavigationUiState
import com.grayvines.roche.ui.shell.SettingsNavKey
import com.grayvines.roche.ui.shell.ShellUiState
import com.grayvines.roche.ui.shell.TransientUiState
import com.grayvines.roche.ui.shell.activeSettingsSubpage
import com.grayvines.roche.ui.shell.activeTab
import com.grayvines.roche.ui.shell.computeChromeFlags
import com.grayvines.roche.ui.shell.isPlayerFullscreenOpen
import com.grayvines.roche.ui.shell.isSearchOpen
import com.grayvines.roche.ui.shell.normalizeRocheBackStack
import com.grayvines.roche.ui.shell.popActionForTopKey
import com.grayvines.roche.ui.shell.resolveBarTab
import com.grayvines.roche.ui.shell.resolveInitialBackStack
import com.grayvines.roche.ui.shell.scopeOriginTab
import com.grayvines.roche.ui.shell.selectedBoardReader
import com.grayvines.roche.ui.shell.selectedFeedId
import com.grayvines.roche.ui.shell.selectedReaderEntryId
import com.grayvines.roche.ui.shell.selectedTag
import com.grayvines.roche.ui.shell.toSavedNavigationUiState
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class RocheNavigationTest {
    @Test
    fun `settings subpages push onto root back stack and pop cleanly`() {
        val controller = RocheNavController()
        controller.selectTab(AppTab.SETTINGS)
        controller.openSettingsSubpage(SettingsNavKey.Appearance)

        assertEquals(
            listOf(
                RocheNavKey.Tab(AppTab.HOME),
                RocheNavKey.Tab(AppTab.SETTINGS),
                RocheNavKey.SettingsPage(SettingsNavKey.Appearance),
            ),
            controller.current(),
        )
        assertEquals(AppTab.SETTINGS, controller.current().activeTab)
        assertEquals(SettingsNavKey.Appearance, controller.current().activeSettingsSubpage)
        assertEquals(
            MainAction.CloseSettingsSubpage,
            popActionForTopKey(controller.current().last()),
        )

        val chrome = computeChromeFlags(controller.current().last())
        assertTrue(chrome.showChrome)
        assertFalse(chrome.showSearchFab)
        assertFalse(chrome.showAddFab)
        assertFalse(chrome.hasFab)
        assertEquals(AppTab.SETTINGS, resolveBarTab(controller.current().last(), ShellUiState()))

        controller.closeSettingsSubpage()
        assertEquals(
            listOf(RocheNavKey.Tab(AppTab.HOME), RocheNavKey.Tab(AppTab.SETTINGS)),
            controller.current(),
        )
        assertNull(controller.current().activeSettingsSubpage)

        controller.openSettingsSubpage(SettingsNavKey.Data)
        controller.resetSettingsToHub()
        assertEquals(
            listOf(RocheNavKey.Tab(AppTab.HOME), RocheNavKey.Tab(AppTab.SETTINGS)),
            controller.current(),
        )
    }

    @Test
    fun `scoped inbox preserves origin tab and clearDeletedFeedScope keeps surviving overlays`() {
        val controller = RocheNavController()
        controller.selectTab(AppTab.FEEDS)
        controller.filterByFeed("feed-1")
        assertEquals(AppTab.INBOX, controller.current().activeTab)
        assertEquals(AppTab.FEEDS, controller.current().scopeOriginTab)
        assertEquals("feed-1", controller.current().selectedFeedId)

        controller.filterByTag("rust")
        assertEquals(AppTab.FEEDS, controller.current().scopeOriginTab)
        assertNull(controller.current().selectedFeedId)
        assertEquals("rust", controller.current().selectedTag)

        controller.pruneMissing(readerId = "missing-entry", feedId = null, boardReaderId = null)
        assertEquals("rust", controller.current().selectedTag)

        controller.filterByFeed("feed-2")
        controller.openSearch()
        controller.openReader("entry-other-feed")
        controller.clearDeletedFeedScope("feed-2")
        assertEquals(
            listOf(
                RocheNavKey.Tab(AppTab.HOME),
                RocheNavKey.Tab(AppTab.FEEDS),
                RocheNavKey.Search,
                RocheNavKey.Reader("entry-other-feed"),
            ),
            controller.current(),
        )
    }

    @Test
    fun `normalizeRocheBackStack deduplicates non-adjacent keys and fullscreen player yields cleanly`() {
        val normalized =
            normalizeRocheBackStack(
                listOf(
                    RocheNavKey.Tab(AppTab.INBOX),
                    RocheNavKey.Search,
                    RocheNavKey.Tab(AppTab.HOME),
                    RocheNavKey.Tab(AppTab.INBOX),
                    RocheNavKey.Search,
                )
            )
        assertEquals(
            listOf(
                RocheNavKey.Tab(AppTab.HOME),
                RocheNavKey.Tab(AppTab.INBOX),
                RocheNavKey.Search,
            ),
            normalized,
        )

        val controller = RocheNavController()
        controller.selectTab(AppTab.QUEUE)
        controller.openFullscreenPlayer("ep-1")
        assertTrue(controller.current().isPlayerFullscreenOpen)

        controller.syncFullscreenPlayerEntry("ep-2")
        assertEquals(RocheNavKey.FullscreenPlayer("ep-2"), controller.current().last())

        controller.openReader("ep-2")
        assertFalse(controller.current().isPlayerFullscreenOpen)
        assertEquals(RocheNavKey.Reader("ep-2"), controller.current().last())

        controller.openFullscreenPlayer("ep-2")
        controller.openBoardReader("board-hn", "story-1")
        assertFalse(controller.current().isPlayerFullscreenOpen)
        assertEquals(RocheNavKey.BoardReader("board-hn", "story-1"), controller.current().last())

        controller.clearRemovedEntries(setOf("ep-2"), clearingActivePlayer = false)
        assertNull(controller.current().selectedReaderEntryId)
    }

    @Test
    fun `SavedNavigationUiState round-trips backStack and strips FullscreenPlayer`() {
        val navStack =
            listOf(
                RocheNavKey.Tab(AppTab.HOME),
                RocheNavKey.Tab(AppTab.SETTINGS),
                RocheNavKey.SettingsPage(SettingsNavKey.Navigation),
                RocheNavKey.FullscreenPlayer("ep-transient"),
            )
        val saved = toSavedNavigationUiState(navBackStack = navStack, local = TransientUiState())
        assertFalse(saved.backStack.any { it is RocheNavKey.FullscreenPlayer })
        val encoded = coreJson.encodeToString(SavedNavigationUiState.serializer(), saved)
        val decoded = coreJson.decodeFromString(SavedNavigationUiState.serializer(), encoded)
        assertEquals(
            listOf(
                RocheNavKey.Tab(AppTab.HOME),
                RocheNavKey.Tab(AppTab.SETTINGS),
                RocheNavKey.SettingsPage(SettingsNavKey.Navigation),
            ),
            decoded.resolveInitialBackStack(),
        )

        val restoredWithPlayer = SavedNavigationUiState(backStack = navStack)
        assertFalse(
            restoredWithPlayer.resolveInitialBackStack().any { it is RocheNavKey.FullscreenPlayer }
        )
    }

    @Test
    fun `board reader retained snapshot preserves A on switch to B and clears on reopen A`() {
        val board = sampleNavBoard("board-hn")
        val itemA = sampleNavBoardItem("board-hn", "story-a")
        val itemB = sampleNavBoardItem("board-hn", "story-b")
        val readerA =
            BoardReaderUiState(
                boardId = "board-hn",
                externalId = "story-a",
                initialItem = itemA,
                isLoading = false,
            )
        val projected =
            ProjectedBoardsSnapshot(
                boards = listOf(board),
                boardItems = mapOf("board-hn" to listOf(itemA, itemB)),
            )
        val stateA =
            BoardsFeatureState(
                selectedBoardId = "board-hn",
                selectedReaderBoardId = "board-hn",
                selectedReaderExternalId = "story-a",
                readerState = readerA,
            )

        val switchedToB = applyOpenBoardReaderSelection(stateA, projected, "board-hn", "story-b")
        assertNotNull(switchedToB.retainedBoardReader)
        assertEquals(
            RocheNavKey.BoardReader("board-hn", "story-a"),
            switchedToB.retainedBoardReader?.key,
        )
        assertEquals(itemA, switchedToB.retainedBoardReader?.item)

        val closedB =
            switchedToB.copy(
                selectedReaderBoardId = null,
                selectedReaderExternalId = null,
                readerState = null,
            )
        val reopenedA = applyOpenBoardReaderSelection(closedB, projected, "board-hn", "story-a")
        assertNull(reopenedA.retainedBoardReader)

        // When navBackStack pops BoardReader (or board disappears) before BoardsFeatureState
        // clears readerState, projection must still synthesize a retained snapshot instead of
        // flashing null.
        val tornRetained =
            resolveEffectiveRetainedBoardReader(
                activeReader = null,
                boards = stateA,
                projected = ProjectedBoardsSnapshot(boards = emptyList(), boardItems = emptyMap()),
            )
        assertEquals(RocheNavKey.BoardReader("board-hn", "story-a"), tornRetained?.key)
        assertEquals(itemA, tornRetained?.item)
        assertNull(
            resolveEffectiveRetainedBoardReader(
                activeReader = readerA,
                boards = stateA,
                projected = projected,
            )
        )
    }

    @Test
    fun `SaveUrlOrFeed closes search and reader and SettingsPage updates feature slices`(
        @TempDir tempDir: File
    ) = runTest {
        withNavViewModel(tempDir) { env, vm ->
            seedNavFeedItem(env, "entry-1")
            val inboxJob = backgroundScope.launch { vm.inboxState.collect {} }
            val shellJob = backgroundScope.launch { vm.shellState.collect {} }
            vm.inboxState.first { it.allEntries.size == 1 }

            vm.dispatch(MainAction.OpenSearch)
            vm.dispatch(MainAction.OpenReader("entry-1"))
            vm.dispatch(
                MainAction.SaveUrlOrFeed(
                    url = "https://example.com/saved",
                    titleOverride = "Saved Title",
                    tagCsv = "",
                )
            )
            vm.shellState.first { it.statusBanner != null }
            assertFalse(vm.navBackStack.value.isSearchOpen)
            assertNull(vm.navBackStack.value.selectedReaderEntryId)

            vm.dispatch(MainAction.SelectTab(AppTab.SETTINGS))
            vm.dispatch(MainAction.OpenSettingsSubpage(SettingsNavKey.Server))
            assertEquals(SettingsNavKey.Server, vm.navBackStack.value.activeSettingsSubpage)
            assertEquals(
                SettingsNavKey.Server,
                vm.shellState
                    .first { it.activeSettingsSubpage == SettingsNavKey.Server }
                    .activeSettingsSubpage,
            )
            vm.dispatch(MainAction.ResetSettingsToHub)
            assertNull(vm.navBackStack.value.activeSettingsSubpage)
            assertNull(
                vm.shellState.first { it.activeSettingsSubpage == null }.activeSettingsSubpage
            )

            inboxJob.cancel()
            shellJob.cancel()
        }
    }

    @Test
    fun `dismissing and deleting board reader retains snapshot and background delete closes reader`(
        @TempDir tempDir: File
    ) = runTest {
        withNavViewModel(tempDir) { env, vm ->
            seedNavBoardAndItem(env, "board-1", "story-1")
            seedNavFeedItem(env, "entry-bg-del")
            val boardsJob = backgroundScope.launch { vm.boardsState.collect {} }
            val inboxJob = backgroundScope.launch { vm.inboxState.collect {} }
            val readerJob = backgroundScope.launch { vm.readerState.collect {} }
            vm.boardsState.first { it.boards.size == 1 }
            vm.inboxState.first { it.allEntries.size == 1 }

            val liveItem = vm.boardsState.value.boardItemsByBoardId["board-1"]!!.first()
            vm.dispatch(MainAction.OpenBoardReader("board-1", "story-1", liveItem))
            vm.boardsState.first { it.readerState?.boardId == "board-1" }
            assertEquals(
                RocheNavKey.BoardReader("board-1", "story-1"),
                vm.navBackStack.value.selectedBoardReader,
            )
            vm.dispatch(
                MainAction.DismissBoardItem(
                    "board-1",
                    "story-1",
                    liveItem.title,
                    closeReaderIfOpen = true,
                )
            )
            val afterDismiss =
                vm.boardsState.first { it.readerState == null && it.retainedBoardReader != null }
            assertNull(vm.navBackStack.value.selectedBoardReader)
            assertEquals(
                RocheNavKey.BoardReader("board-1", "story-1"),
                afterDismiss.retainedBoardReader?.key,
            )

            vm.dispatch(MainAction.OpenBoardReader("board-1", "story-1", liveItem))
            vm.boardsState.first { it.readerState?.boardId == "board-1" }
            vm.dispatch(MainAction.DeleteBoard("board-1"))
            val afterDelete = vm.boardsState.first { it.boards.isEmpty() }
            assertNull(afterDelete.readerState)
            vm.navBackStack.first { it.selectedBoardReader == null }
            assertEquals(
                RocheNavKey.BoardReader("board-1", "story-1"),
                afterDelete.retainedBoardReader?.key,
            )

            vm.dispatch(MainAction.OpenReader("entry-bg-del"))
            vm.readerState.first { it.selectedReaderEntryId == "entry-bg-del" }
            env.database.catalogEntryDao().deleteRawEntryById("entry-bg-del")
            vm.readerState.first { it.selectedReaderEntryId == null }
            assertNull(vm.navBackStack.value.selectedReaderEntryId)
            boardsJob.cancel()
            inboxJob.cancel()
            readerJob.cancel()
        }
    }

    @Test
    fun `computeChromeFlags covers all navigation destinations`() {
        val dualFab = MainChromeFlags(showChrome = true, showSearchFab = true, showAddFab = true)
        val searchOnly =
            MainChromeFlags(showChrome = true, showSearchFab = true, showAddFab = false)
        val chromeOnly =
            MainChromeFlags(showChrome = true, showSearchFab = false, showAddFab = false)
        val fullscreen =
            MainChromeFlags(showChrome = false, showSearchFab = false, showAddFab = false)

        val expectedByDestination =
            listOf(
                RocheNavKey.Tab(AppTab.HOME) to dualFab,
                RocheNavKey.Tab(AppTab.QUEUE) to dualFab,
                RocheNavKey.Tab(AppTab.STARRED) to dualFab,
                RocheNavKey.Tab(AppTab.FEEDS) to dualFab,
                RocheNavKey.Tab(AppTab.OFFLINE) to dualFab,
                RocheNavKey.Tab(AppTab.LISTS) to dualFab,
                RocheNavKey.Tab(AppTab.DIARY) to dualFab,
                RocheNavKey.Tab(AppTab.INBOX) to searchOnly,
                RocheNavKey.ScopedInbox(feedId = "feed-1", tag = null) to searchOnly,
                RocheNavKey.Tab(AppTab.BOARDS) to searchOnly,
                RocheNavKey.Tab(AppTab.SETTINGS) to chromeOnly,
                RocheNavKey.SettingsPage(SettingsNavKey.Appearance) to chromeOnly,
                RocheNavKey.Search to chromeOnly,
                RocheNavKey.Reader("entry-1") to fullscreen,
                RocheNavKey.BoardReader("board-1", "story-1") to fullscreen,
                RocheNavKey.FullscreenPlayer("audio-1") to fullscreen,
            )

        expectedByDestination.forEach { (key, expected) ->
            val actual = computeChromeFlags(key)
            assertEquals(expected, actual, "chromeFlags mismatch for $key")
            assertEquals(expected.showSearchFab || expected.showAddFab, actual.hasFab)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun kotlinx.coroutines.test.TestScope.withNavViewModel(
    tempDir: File,
    block: suspend (TestRocheEnv, MainViewModel) -> Unit,
) {
    Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
    val env = TestRocheEnv(tempDir)
    val vm = MainViewModel(env.repository, env.settings)
    try {
        block(env, vm)
    } finally {
        vm.playerController.releaseController()
        vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
        env.close()
        Dispatchers.resetMain()
    }
}

private suspend fun seedNavBoardAndItem(env: TestRocheEnv, boardId: String, externalId: String) {
    env.database
        .boardDao()
        .upsertBoard(
            BoardEntity(
                id = boardId,
                adapterType = BoardAdapterType.HACKER_NEWS.wireValue,
                sourceKey = "top",
                sourceUrl = "https://news.ycombinator.com/",
                sourceConfigJson = """{"section":"top"}""",
                title = "HN Top",
                orderMode = BoardOrderMode.RANKED.wireValue,
                pollInterval = 30,
                isActive = true,
                createdAt = "2026-11-27T00:00:00Z",
                updatedAt = "2026-11-27T00:00:00Z",
            )
        )
    env.database
        .boardDao()
        .insertBoardItems(
            listOf(
                BoardItemEntity(
                    boardId = boardId,
                    externalId = externalId,
                    rank = 1,
                    title = "Board Story",
                    url = "https://example.com/story",
                    discussionUrl = "https://news.ycombinator.com/item?id=1",
                    author = "alice",
                    domain = "example.com",
                    publishedAt = "2026-11-27T00:00:00Z",
                    score = 100,
                    commentCount = 10,
                    summary = "Summary",
                    selfTextHtml = null,
                    fetchedAt = "2026-11-27T00:00:00Z",
                )
            )
        )
}

private suspend fun seedNavFeedItem(env: TestRocheEnv, id: String) {
    env.database
        .dao()
        .upsertFeed(
            FeedRow(
                id = "feed-nav",
                title = "Nav Feed",
                url = "https://example.com/nav-feed.xml",
                siteUrl = "https://example.com",
                feedType = "rss",
                isActive = true,
                showInInbox = true,
            )
        )
    env.database.dao().upsertItem(sampleNavItem(id))
}

private fun sampleNavItem(id: String): InboxItemRow =
    InboxItemRow(
        id = id,
        feedId = "feed-nav",
        feedTitle = "Nav Feed",
        title = "Item $id",
        url = "https://example.com/$id",
        author = null,
        summary = "Summary",
        contentText = "Body",
        contentHtml = "<p>Body</p>",
        contentType = "article",
        status = "unread",
        isFavorite = false,
        isCachedOffline = false,
        publishedAt = "2026-11-27T00:00:00Z",
        createdAt = "2026-11-27T00:00:00Z",
        readProgress = 0.0,
        thumbnailMediaId = null,
        duration = null,
    )

private fun sampleNavBoard(id: String): BoardSummary =
    BoardSummary(
        id = id,
        adapterType = BoardAdapterType.HACKER_NEWS,
        sourceKey = "top",
        sourceUrl = "https://news.ycombinator.com/",
        sourceConfigJson = """{"section":"top"}""",
        title = "HN Top",
        orderMode = BoardOrderMode.RANKED,
        pollInterval = 30,
        isActive = true,
    )

private fun sampleNavBoardItem(boardId: String, externalId: String): BoardItemView =
    BoardItemView(
        boardId = boardId,
        externalId = externalId,
        rank = 1,
        title = "Navigation 3 State Ownership",
        url = "https://example.com/nav3",
        discussionUrl = "https://news.ycombinator.com/item?id=1",
        author = "alice",
        domain = "example.com",
        publishedAt = "2026-11-27T00:00:00Z",
        score = 200,
        commentCount = 42,
        summary = "Deep dive",
        selfTextHtml = null,
    )
