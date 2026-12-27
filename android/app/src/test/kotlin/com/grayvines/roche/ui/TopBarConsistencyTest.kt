package com.grayvines.roche.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.boards.HackerNewsSection
import com.grayvines.roche.data.collectInBackground
import com.grayvines.roche.data.loadFeedContextModalDataFromDao
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeeds
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.ui.inbox.InboxHeaderActionSlot
import com.grayvines.roche.ui.inbox.resolveInboxHeaderActionSlots
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.UndoActionKind
import com.grayvines.roche.ui.shell.activeTab
import com.grayvines.roche.ui.shell.boardContextTarget
import com.grayvines.roche.ui.shell.selectedBoardReader
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class TopBarConsistencyTest {
    @TempDir lateinit var tempDir: File

    private var envOrNull: TestRocheEnv? = null
    private val viewModels = mutableListOf<MainViewModel>()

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
        envOrNull?.close()
        envOrNull = null
        Dispatchers.resetMain()
    }

    @Test
    fun `resolveInboxHeaderActionSlots places More rightmost across all inbox scopes`() {
        assertEquals(
            listOf(InboxHeaderActionSlot.TAG_FILTER, InboxHeaderActionSlot.OVERFLOW_MENU),
            resolveInboxHeaderActionSlots(
                hasTags = true,
                hasScopedFeedSettings = false,
                unarchivedCount = 4,
            ),
        )
        assertEquals(
            listOf(InboxHeaderActionSlot.OVERFLOW_MENU),
            resolveInboxHeaderActionSlots(
                hasTags = false,
                hasScopedFeedSettings = false,
                unarchivedCount = 1,
            ),
        )
        assertEquals(
            listOf(InboxHeaderActionSlot.TAG_FILTER),
            resolveInboxHeaderActionSlots(
                hasTags = true,
                hasScopedFeedSettings = false,
                unarchivedCount = 0,
            ),
        )
        assertEquals(
            emptyList<InboxHeaderActionSlot>(),
            resolveInboxHeaderActionSlots(
                hasTags = false,
                hasScopedFeedSettings = false,
                unarchivedCount = 0,
            ),
        )
        assertEquals(
            listOf(InboxHeaderActionSlot.TAG_FILTER, InboxHeaderActionSlot.FEED_SETTINGS),
            resolveInboxHeaderActionSlots(
                hasTags = true,
                hasScopedFeedSettings = true,
                unarchivedCount = 5,
            ),
        )
        assertEquals(
            listOf(InboxHeaderActionSlot.FEED_SETTINGS),
            resolveInboxHeaderActionSlots(
                hasTags = false,
                hasScopedFeedSettings = true,
                unarchivedCount = 0,
            ),
        )
    }

    @Test
    fun `feed context modal data populates real unread count and clears after ArchiveFeedUnread`() =
        runTest {
            val env =
                TestRocheEnv(tempDir, "feed_ctx_unread.preferences_pb").also { envOrNull = it }
            val dao = env.database.dao()
            dao.upsertFeeds(
                listOf(
                    FeedRow(
                        id = "feed-systems",
                        title = "Systems Blog",
                        url = "https://systems.example.com/rss.xml",
                        siteUrl = "https://systems.example.com",
                        feedType = "rss",
                    )
                )
            )
            dao.upsertItem(sampleInboxItemRow(id = "item-new-1", feedId = "feed-systems"))
            dao.upsertItem(sampleInboxItemRow(id = "item-new-2", feedId = "feed-systems"))
            dao.upsertItem(
                sampleInboxItemRow(
                    id = "item-archived",
                    feedId = "feed-systems",
                    status = "archived",
                )
            )

            val loaded = loadFeedContextModalDataFromDao(dao, "feed-systems")
            assertEquals(2, loaded.feed?.unreadCount)

            val vm =
                MainViewModel(
                        repository = env.repository,
                        settingsRepository = env.settings,
                        savedStateHandle = SavedStateHandle(),
                    )
                    .also { viewModels.add(it) }
            val modalJob = collectInBackground(vm.modalState)
            val shellJob = collectInBackground(vm.shellState)

            vm.dispatch(MainAction.OpenFeedContextSheet("feed-systems"))
            val openedModal = vm.modalState.first { it.contextSheetFeed?.id == "feed-systems" }
            assertEquals(2, openedModal.contextSheetFeed?.unreadCount)

            vm.dispatch(MainAction.ArchiveFeedUnread("feed-systems"))
            vm.modalState.first { it.contextSheetFeed == null }
            vm.shellState.first { it.undoEvent?.kind is UndoActionKind.RestoreBatchArchive }
            val afterArchive = loadFeedContextModalDataFromDao(dao, "feed-systems")
            assertEquals(0, afterArchive.feed?.unreadCount)

            modalJob.cancel()
            shellJob.cancel()
        }

    @Test
    fun `board story dismiss with closeReaderIfOpen closes open reader and keeps list`() = runTest {
        val env = TestRocheEnv(tempDir, "board_ctx_dismiss.preferences_pb").also { envOrNull = it }
        seedBoardStories(env, boardId = "board-hn")
        val vm =
            MainViewModel(
                    repository = env.repository,
                    settingsRepository = env.settings,
                    savedStateHandle = SavedStateHandle(),
                )
                .also { viewModels.add(it) }
        val boardsJob = collectInBackground(vm.boardsState)
        val shellJob = collectInBackground(vm.shellState)

        val loaded = vm.boardsState.first { !it.isInitialLoading && it.boards.isNotEmpty() }
        val stories = requireNotNull(loaded.boardItemsByBoardId["board-hn"])
        val firstStory = stories[0]
        val secondStory = stories[1]

        vm.dispatch(MainAction.SelectTab(AppTab.BOARDS))
        vm.dispatch(MainAction.OpenBoardReader("board-hn", firstStory.externalId, firstStory))
        assertNotNull(vm.navBackStack.value.selectedBoardReader)
        vm.dispatch(
            MainAction.OpenBoardStoryContextSheet("board-hn", firstStory.externalId, firstStory)
        )
        assertNotNull(vm.transientState.value.activeModal.boardContextTarget)

        vm.dispatch(
            MainAction.DismissBoardItem(
                boardId = "board-hn",
                externalId = firstStory.externalId,
                title = firstStory.title,
                itemUrl = firstStory.url,
                closeReaderIfOpen = true,
            )
        )
        vm.shellState.first { it.undoEvent?.kind is UndoActionKind.RestoreBoardDismiss }
        assertNull(vm.transientState.value.activeModal.boardContextTarget)
        assertNull(vm.navBackStack.value.selectedBoardReader)
        assertEquals(AppTab.BOARDS, vm.navBackStack.value.activeTab)

        vm.dispatch(
            MainAction.DismissBoardItem(
                boardId = "board-hn",
                externalId = secondStory.externalId,
                title = secondStory.title,
                itemUrl = secondStory.url,
                closeReaderIfOpen = true,
            )
        )
        val updated =
            vm.boardsState.first { state ->
                state.boardItemsByBoardId["board-hn"]
                    ?.firstOrNull { it.externalId == secondStory.externalId }
                    ?.isDismissed == true
            }
        assertTrue(
            updated.boardItemsByBoardId["board-hn"]
                ?.firstOrNull { it.externalId == secondStory.externalId }
                ?.isDismissed == true
        )
        assertEquals(AppTab.BOARDS, vm.navBackStack.value.activeTab)

        boardsJob.cancel()
        shellJob.cancel()
    }

    private fun sampleInboxItemRow(
        id: String,
        feedId: String,
        status: String = "unread",
    ): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = "Systems Blog",
            title = "Entry $id",
            url = "https://systems.example.com/$id",
            author = "Author",
            summary = "Summary",
            contentText = null,
            contentHtml = "<p>Body</p>",
            contentType = "article",
            status = status,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-06-01T12:00:00Z",
            createdAt = "2026-06-01T12:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
        )

    private suspend fun seedBoardStories(env: TestRocheEnv, boardId: String) {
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
            listOf(1, 2).map { rank ->
                BoardItemEntity(
                    boardId = boardId,
                    externalId = "${2000 + rank}",
                    rank = rank,
                    title = "HN Story #$rank",
                    url = "https://blog.example.com/story-$rank",
                    discussionUrl = "https://news.ycombinator.com/item?id=${2000 + rank}",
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
}
