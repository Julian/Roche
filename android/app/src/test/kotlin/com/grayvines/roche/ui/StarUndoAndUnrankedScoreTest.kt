package com.grayvines.roche.ui

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeeds
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.UndoActionKind
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
class StarUndoAndUnrankedScoreTest {
    @TempDir lateinit var tempDir: File

    private var envOrNull: TestRocheEnv? = null
    private var viewModelOrNull: MainViewModel? = null

    private val env: TestRocheEnv
        get() =
            envOrNull
                ?: TestRocheEnv(tempDir, "star_undo_unranked_test.preferences_pb").also {
                    envOrNull = it
                }

    private val viewModel: MainViewModel
        get() =
            viewModelOrNull
                ?: MainViewModel(repository = env.repository, settingsRepository = env.settings)
                    .also { viewModelOrNull = it }

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterEach
    fun tearDown() {
        viewModelOrNull?.let { vm ->
            vm.playerController.releaseController()
            runBlocking { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        }
        viewModelOrNull = null
        envOrNull?.close()
        envOrNull = null
        Dispatchers.resetMain()
    }

    @Test
    fun `unstar followed immediately by undo restores starred state in UI and database`() =
        runTest {
            seedStarredEssayItem()
            val dao = env.database.dao()
            val inboxJob = backgroundScope.launch { viewModel.inboxState.collect {} }
            val shellJob = backgroundScope.launch { viewModel.shellState.collect {} }

            val initial =
                viewModel.inboxState.first { state ->
                    state.allEntries.any { it.id == "item-star-1" && it.isFavorite }
                }
            assertTrue(initial.allEntries.first { it.id == "item-star-1" }.isFavorite)

            viewModel.dispatch(MainAction.ToggleStar("item-star-1"))
            viewModel.shellState.first { state ->
                state.undoEvent?.kind == UndoActionKind.RestoreEntryStar("item-star-1")
            }
            val afterUnstar =
                viewModel.inboxState.first { state ->
                    state.allEntries.firstOrNull { it.id == "item-star-1" }?.isFavorite == false
                }
            assertFalse(afterUnstar.allEntries.first { it.id == "item-star-1" }.isFavorite)

            viewModel.dispatch(MainAction.UndoLastArchive)
            val afterUndoShell =
                viewModel.shellState.first { state ->
                    state.statusBanner == "Restored to Starred" && state.undoEvent == null
                }
            val afterUndo =
                viewModel.inboxState.first { state ->
                    state.allEntries.firstOrNull { it.id == "item-star-1" }?.isFavorite == true
                }
            assertTrue(afterUndo.allEntries.first { it.id == "item-star-1" }.isFavorite)
            assertNull(afterUndoShell.undoEvent)
            assertEquals(true, dao.getItemById("item-star-1")?.isFavorite)
            inboxJob.cancel()
            shellJob.cancel()
        }

    private suspend fun seedStarredEssayItem() {
        val dao = env.database.dao()
        dao.upsertFeeds(
            listOf(
                FeedRow(
                    id = "f-star",
                    title = "Star Feed",
                    url = "https://star.example.com/rss",
                    siteUrl = "https://star.example.com",
                    feedType = "rss",
                )
            )
        )
        dao.upsertItem(
            InboxItemRow(
                id = "item-star-1",
                feedId = "f-star",
                feedTitle = "Star Feed",
                title = "Starred Essay",
                url = "https://star.example.com/post-1",
                author = "Author",
                summary = "Summary",
                contentText = null,
                contentHtml = "<p>Body</p>",
                contentType = "article",
                status = "unread",
                isFavorite = true,
                isCachedOffline = false,
                publishedAt = "2026-11-20T00:00:00Z",
                createdAt = "2026-11-20T00:00:00Z",
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = null,
            )
        )
    }

    @Test
    fun `unranked catalog appearance omits bogus scoreOutOfTen when tier is null`() = runTest {
        val catalog = env.repository.catalog
        catalog.ensureSystemSeeded()
        val entryId =
            catalog.upsertEntry(
                UpsertCatalogEntryInput(
                    id = "book-unranked-1",
                    kind = EntryKind.BOOK,
                    title = "Solo Uncompared Book",
                )
            )
        catalog.logExistingEntry(entryId = entryId, status = ConsumptionStatus.CONSUMED)

        val detail = requireNotNull(catalog.loadEntryDetail(entryId))
        val appearance = detail.appearances.firstOrNull()
        assertNotNull(appearance)
        assertNull(appearance?.tier)
        assertNull(appearance?.scoreOutOfTen)
    }

    @Test
    fun `board reader rank on already finished single item shows compare threshold message`() =
        runTest {
            seedSingleBoardStory()
            val boardsJob = backgroundScope.launch { viewModel.boardsState.collect {} }
            val shellJob = backgroundScope.launch { viewModel.shellState.collect {} }
            val loaded =
                viewModel.boardsState.first { state ->
                    state.boardItemsByBoardId["board-single"]?.isNotEmpty() == true
                }
            val story = loaded.boardItemsByBoardId["board-single"]!!.first()

            viewModel.dispatch(MainAction.FinishBoardItem("board-single", story.externalId, story))
            viewModel.shellState.first { state ->
                state.statusBanner == "Marked finished · Saved to Diary"
            }
            val finishedState =
                viewModel.boardsState.first { state ->
                    val finished =
                        state.boardItemsByBoardId["board-single"]?.firstOrNull {
                            it.externalId == "hn-1"
                        }
                    finished?.isFinished == true && finished.linkedEntryId != null
                }
            val finishedStory = finishedState.boardItemsByBoardId["board-single"]!!.first()
            viewModel.dispatch(MainAction.DismissMessages)
            viewModel.shellState.first { state -> state.statusBanner == null }

            viewModel.dispatch(
                MainAction.FinishBoardItem(
                    boardId = "board-single",
                    externalId = finishedStory.externalId,
                    item = finishedStory,
                    rankImmediately = true,
                )
            )
            val afterRankTap =
                viewModel.shellState.first { state -> !state.statusBanner.isNullOrBlank() }
            assertEquals(
                "Need at least 2 entries in this list to compare",
                afterRankTap.statusBanner,
            )
            boardsJob.cancel()
            shellJob.cancel()
        }

    private suspend fun seedSingleBoardStory() {
        val dao = env.database.dao()
        dao.upsertBoard(
            BoardEntity(
                id = "board-single",
                adapterType = "hacker_news",
                sourceKey = "top",
                sourceUrl = "https://news.ycombinator.com/",
                sourceConfigJson = "{}",
                title = "HN Single",
                orderMode = "ranked",
                pollInterval = 30,
                isActive = true,
                createdAt = "2026-11-20T00:00:00Z",
                updatedAt = "2026-11-20T00:00:00Z",
            )
        )
        dao.replaceBoardItemsInTx(
            "board-single",
            listOf(
                BoardItemEntity(
                    boardId = "board-single",
                    externalId = "hn-1",
                    rank = 1,
                    title = "Only Finished Story",
                    url = "https://example.com/only-story",
                    fetchedAt = "2026-11-20T00:00:00Z",
                )
            ),
            "2026-11-20T00:00:00Z",
        )
    }
}
