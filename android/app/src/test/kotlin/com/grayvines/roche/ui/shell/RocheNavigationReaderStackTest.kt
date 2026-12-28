package com.grayvines.roche.ui.shell

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.testDispatchers
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.ui.reader.ReaderUiState
import com.grayvines.roche.ui.reader.readerBackLabel
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class RocheNavigationReaderStackTest {
    @Test
    fun `openReader with push stacks readers collapses cycles and closeReader pops top only`() {
        val controller = RocheNavController()
        controller.selectTab(AppTab.INBOX)
        controller.openReader("entry-a")
        controller.openReader("entry-b", push = true)
        controller.openReader("entry-c", push = true)

        assertEquals(
            listOf(
                RocheNavKey.Tab(AppTab.HOME),
                RocheNavKey.Tab(AppTab.INBOX),
                RocheNavKey.Reader("entry-a"),
                RocheNavKey.Reader("entry-b"),
                RocheNavKey.Reader("entry-c"),
            ),
            controller.current(),
        )
        assertEquals("entry-c", controller.current().selectedReaderEntryId)
        assertEquals("entry-b", controller.current().previousReaderEntryId)

        controller.openReader("entry-a", push = true)
        assertEquals(
            listOf(
                RocheNavKey.Tab(AppTab.HOME),
                RocheNavKey.Tab(AppTab.INBOX),
                RocheNavKey.Reader("entry-a"),
            ),
            controller.current(),
        )
        assertNull(controller.current().previousReaderEntryId)

        controller.openReader("entry-b", push = true)
        controller.closeReader()
        assertEquals("entry-a", controller.current().selectedReaderEntryId)
        assertNull(controller.current().previousReaderEntryId)

        controller.closeReader()
        assertNull(controller.current().selectedReaderEntryId)
        assertEquals(RocheNavKey.Tab(AppTab.INBOX), controller.current().last())
    }

    @Test
    fun `openReader with push preserves underlying BoardReader and caps stacked Reader depth at 8`() {
        val controller = RocheNavController()
        controller.selectTab(AppTab.BOARDS)
        controller.openBoardReader("board-hn", "story-1")

        controller.openReader("r-1", push = true)
        assertEquals(
            listOf(
                RocheNavKey.Tab(AppTab.HOME),
                RocheNavKey.Tab(AppTab.BOARDS),
                RocheNavKey.BoardReader("board-hn", "story-1"),
                RocheNavKey.Reader("r-1"),
            ),
            controller.current(),
        )
        assertEquals("board-hn", controller.current().previousBoardReaderId)
        assertNull(controller.current().previousReaderEntryId)

        for (i in 2..10) {
            controller.openReader("r-$i", push = true)
        }
        val stack = controller.current()
        val readers = stack.filterIsInstance<RocheNavKey.Reader>()
        assertEquals(MAX_READER_BACK_STACK_DEPTH, readers.size)
        assertEquals((3..10).map { "r-$it" }, readers.map { it.entryId })
        assertEquals(RocheNavKey.BoardReader("board-hn", "story-1"), stack.selectedBoardReader)
        assertEquals("r-9", stack.previousReaderEntryId)
        assertNull(stack.previousBoardReaderId)

        repeat(MAX_READER_BACK_STACK_DEPTH) { controller.closeReader() }
        assertNull(controller.current().selectedReaderEntryId)
        assertEquals(
            RocheNavKey.BoardReader("board-hn", "story-1"),
            controller.current().last(),
        )
    }

    @Test
    fun `openReader with push from FullscreenPlayer dismisses player and preserves stack`() {
        val controller = RocheNavController()
        controller.selectTab(AppTab.QUEUE)
        controller.openFullscreenPlayer("ep-1")
        assertTrue(controller.current().isPlayerFullscreenOpen)

        controller.openReader("article-from-notes", push = true)
        assertFalse(controller.current().isPlayerFullscreenOpen)
        assertEquals(
            listOf(
                RocheNavKey.Tab(AppTab.HOME),
                RocheNavKey.Tab(AppTab.QUEUE),
                RocheNavKey.Reader("article-from-notes"),
            ),
            controller.current(),
        )

        val stacked =
            listOf(
                RocheNavKey.Tab(AppTab.HOME),
                RocheNavKey.BoardReader("board-1", "ext-1"),
                RocheNavKey.Reader("a"),
                RocheNavKey.Reader("b"),
            )
        assertEquals(stacked, normalizeRocheBackStack(stacked))
    }

    @Test
    fun `redirectReaderToCanonicalEdition collapses duplicate canonical key on back stack`() {
        val controller = RocheNavController()
        controller.selectTab(AppTab.INBOX)
        controller.openReader("other-1")
        controller.openReader("canon-1", push = true)
        controller.openReader("old-edition-1", push = true)

        assertTrue(controller.redirectReaderToCanonicalEdition("old-edition-1", "canon-1"))
        val readers = controller.current().filterIsInstance<RocheNavKey.Reader>()
        assertEquals(listOf("other-1", "canon-1"), readers.map { it.entryId })
        assertEquals("old-edition-1", readers.last().requestedEntryId)
    }

    @Test
    fun `readerBackLabel formats previous reader title truncation fallback and board reader`() {
        assertEquals(
            "← Short Title",
            readerBackLabel(
                ReaderUiState(isAboveReader = true, previousReaderTitle = "Short Title")
            ),
        )
        assertEquals(
            "← Previous",
            readerBackLabel(ReaderUiState(isAboveReader = true, previousReaderTitle = "   ")),
        )
        val truncated =
            readerBackLabel(
                ReaderUiState(
                    isAboveReader = true,
                    previousReaderTitle = "A Very Long Article Title That Exceeds Limit",
                )
            )
        assertTrue(truncated.startsWith("← ") && truncated.endsWith("…") && truncated.length <= 26)
        assertFalse(
            readerBackLabel(
                    ReaderUiState(isAboveReader = true, previousReaderTitle = "On \$x^2\$ Growth")
                )
                .contains("$")
        )
        assertEquals(
            "← Hacker News",
            readerBackLabel(
                ReaderUiState(isAboveBoardReader = true, previousBoardTitle = "Hacker News")
            ),
        )
        assertEquals(
            "← Board",
            readerBackLabel(ReaderUiState(isAboveBoardReader = true, previousBoardTitle = null)),
        )
    }

    @Test
    fun `viewmodel push OpenReader preserves BoardReader and CloseReader restores previous Reader`(
        @TempDir tempDir: File
    ) = runTest {
        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(testDispatcher)
        val env = TestRocheEnv(tempDir, dispatchers = testDispatchers(testDispatcher))
        var vm: MainViewModel? = null
        try {
            val dao = env.database.dao()
            seedBoardAndStory(dao)
            seedReaderArticle(dao, "entry-a")
            seedReaderArticle(dao, "entry-b")

            val createdVm = MainViewModel(env.repository, env.settings).also { vm = it }
            createdVm.dispatch(MainAction.OpenBoardReader("board-hn", "story-1"))
            assertNotNull(
                createdVm.boardsFeature.state.first { it.readerState != null }.readerState
            )

            createdVm.dispatch(MainAction.OpenReader("entry-a", push = true))
            assertEquals(
                "entry-a",
                createdVm.readerFeature.state
                    .first { it.selectedReaderEntryId == "entry-a" }
                    .selectedReaderEntryId,
            )
            assertNotNull(createdVm.boardsFeature.state.value.readerState)

            createdVm.dispatch(MainAction.OpenReader("entry-b", push = true))
            assertEquals(
                "entry-b",
                createdVm.readerFeature.state
                    .first { it.selectedReaderEntryId == "entry-b" }
                    .selectedReaderEntryId,
            )

            createdVm.dispatch(MainAction.CloseReader)
            assertEquals(
                "entry-a",
                createdVm.readerFeature.state
                    .first { it.selectedReaderEntryId == "entry-a" }
                    .selectedReaderEntryId,
            )
            assertEquals("entry-a", createdVm.navBackStack.value.selectedReaderEntryId)

            createdVm.dispatch(MainAction.CloseReader)
            assertNull(
                createdVm.readerFeature.state
                    .first { it.selectedReaderEntryId == null }
                    .selectedReaderEntryId
            )
            assertNull(createdVm.navBackStack.value.selectedReaderEntryId)
            assertNotNull(createdVm.boardsFeature.state.value.readerState)
            assertEquals(
                RocheNavKey.BoardReader("board-hn", "story-1"),
                createdVm.navBackStack.value.last(),
            )
        } finally {
            teardownViewModelAndEnv(vm, env)
        }
    }

    @Test
    fun `dismiss delete and sync removal of top stacked reader rehydrates underlying reader`(
        @TempDir tempDir: File
    ) = runTest {
        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(testDispatcher)
        val env = TestRocheEnv(tempDir, dispatchers = testDispatchers(testDispatcher))
        var vm: MainViewModel? = null
        try {
            val dao = env.database.dao()
            seedReaderArticle(dao, "entry-a")
            seedReaderArticle(dao, "entry-b")
            seedReaderArticle(dao, "entry-c")

            val createdVm = MainViewModel(env.repository, env.settings).also { vm = it }
            createdVm.dispatch(MainAction.OpenReader("entry-a"))
            createdVm.dispatch(MainAction.OpenReader("entry-b", push = true))
            createdVm.dispatch(MainAction.OpenReader("entry-c", push = true))
            assertEquals("entry-c", createdVm.readerFeature.state.value.selectedReaderEntryId)

            // Frame-1 Dismiss/Delete close of top stacked reader C reveals & re-activates B.
            closeActiveUiForRemovedEntryOnFrame1(createdVm, "entry-c", stopActivePlayer = false)
            assertEquals("entry-b", createdVm.navBackStack.value.selectedReaderEntryId)
            assertEquals("entry-b", createdVm.readerFeature.state.value.selectedReaderEntryId)

            // Bulk/sync cleanup removing B reveals & re-activates A.
            cleanupRemovedEntriesForHost(createdVm, setOf("entry-b"))
            assertEquals("entry-a", createdVm.navBackStack.value.selectedReaderEntryId)
            assertEquals("entry-a", createdVm.readerFeature.state.value.selectedReaderEntryId)

            // Subscribe as Feed from inside Reader preserves open Reader A.
            createdVm.dispatch(
                MainAction.SaveUrlOrFeed(
                    url = "https://blog.example.com/feed.xml",
                    titleOverride = null,
                    tagCsv = "",
                    mode = AddSheetMode.SUBSCRIBE_FEED,
                )
            )
            createdVm.shellState.first { it.statusBanner != null }
            assertEquals("entry-a", createdVm.navBackStack.value.selectedReaderEntryId)
            assertEquals("entry-a", createdVm.readerFeature.state.value.selectedReaderEntryId)
        } finally {
            teardownViewModelAndEnv(vm, env)
        }
    }

    @Test
    fun `process death restore validates and prunes all missing stacked reader keys`(
        @TempDir tempDir: File
    ) = runTest {
        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        val env = TestRocheEnv(tempDir, dispatchers = testDispatchers(testDispatcher))
        try {
            val dao = env.database.dao()
            seedReaderArticle(dao, "live-a")
            seedReaderArticle(dao, "live-c")
            val restored =
                SavedNavigationUiState(
                    backStack =
                        listOf(
                            RocheNavKey.Tab(AppTab.INBOX),
                            RocheNavKey.Reader("live-a"),
                            RocheNavKey.Reader("gone-b"),
                            RocheNavKey.Reader("live-c"),
                            RocheNavKey.Reader("gone-d"),
                        )
                )
            val missing = findMissingRestoredSelectionNarrow(restored, env.repository)
            assertEquals(setOf("gone-b", "gone-d"), missing.missingReaderIds)

            val controller = RocheNavController(restored.resolveInitialBackStack())
            controller.pruneMissing(missingReaderIds = missing.missingReaderIds)
            assertEquals(
                listOf("live-a", "live-c"),
                controller.current().filterIsInstance<RocheNavKey.Reader>().map { it.entryId },
            )
        } finally {
            env.close()
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun teardownViewModelAndEnv(vm: MainViewModel?, env: TestRocheEnv) {
    withContext(NonCancellable) {
        vm?.let {
            it.playerController.releaseController()
            it.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }
    env.close()
    Dispatchers.resetMain()
}

private suspend fun seedBoardAndStory(dao: RocheDao) {
    dao.upsertBoard(
        BoardEntity(
            id = "board-hn",
            adapterType = "hacker_news",
            sourceKey = "top",
            sourceUrl = "https://news.ycombinator.com/",
            title = "Hacker News",
            createdAt = "2026-01-01T00:00:00Z",
            updatedAt = "2026-01-01T00:00:00Z",
        )
    )
    dao.insertBoardItems(
        listOf(
            BoardItemEntity(
                boardId = "board-hn",
                externalId = "story-1",
                rank = 1,
                title = "Board Story",
                url = "https://example.com/story-1",
                fetchedAt = "2026-01-01T00:00:00Z",
            )
        )
    )
}

private suspend fun seedReaderArticle(dao: RocheDao, id: String) {
    dao.upsertItem(
        InboxItemRow(
            id = id,
            feedId = null,
            feedTitle = "Saved",
            title = "Title $id",
            url = "https://example.com/$id",
            author = null,
            summary = "Summary $id",
            contentText = "Body $id",
            contentHtml = "<p>Body $id</p>",
            contentType = "article",
            status = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-05-01T00:00:00Z",
            createdAt = "2026-05-01T00:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
            inboxState = "none",
        )
    )
}
