package com.grayvines.roche.ui

import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.boards.HackerNewsSection
import com.grayvines.roche.data.boards.isCrossPeerRescueError
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.mockRepository
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.testDispatchers
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.ui.boards.BoardReaderUiState
import com.grayvines.roche.ui.boards.BoardsFeatureModel
import com.grayvines.roche.ui.boards.BoardsFeatureState
import com.grayvines.roche.ui.boards.canAutoFinishBoardReader
import com.grayvines.roche.ui.boards.markBoardReaderLoading
import com.grayvines.roche.ui.settings.buildPeerMeshHealthSummary
import com.grayvines.roche.ui.settings.countCrossPeerRescueReady
import com.grayvines.roche.ui.shell.MainAction
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class BoardReaderPromotionAndRescueTest {
    @Test
    fun `BoardsFeatureModel tracks isPromoting and drops overlapping board reader promotions`(
        @TempDir tempDir: File
    ) = runTest {
        val workerDispatcher = StandardTestDispatcher(testScheduler)
        val env =
            TestRocheEnv(
                tempDir,
                "board_reader_promoting_guard.preferences_pb",
                dispatchers = testDispatchers(workerDispatcher),
            )
        try {
            val repo =
                mockRepository(
                    env.database,
                    env.settings,
                    transport = HttpTransport { HttpResponse(404, "not found") },
                    dispatchers = testDispatchers(workerDispatcher),
                )
            seedSingleStoryBoard(env, boardId = "board-hn", externalId = "1001")
            val item = testBoardItem(boardId = "board-hn", externalId = "1001")
            val statusMessages = mutableListOf<String>()
            val feature =
                BoardsFeatureModel(
                    scope = backgroundScope,
                    boardRepository = repo.boards,
                    catalog = repo.catalog,
                    latestBoards = { repo.domainStreams.latestBoards },
                    onShowStatusMessage = statusMessages::add,
                    initialState =
                        BoardsFeatureState(
                            selectedBoardId = "board-hn",
                            selectedReaderBoardId = "board-hn",
                            selectedReaderExternalId = "1001",
                            readerState =
                                BoardReaderUiState(
                                    boardId = "board-hn",
                                    externalId = "1001",
                                    initialItem = item,
                                    isLoading = false,
                                ),
                        ),
                )

            assertFalse(feature.state.value.readerState!!.isPromoting)

            val firstStarJob =
                launch(UnconfinedTestDispatcher(testScheduler)) {
                    feature.execute(MainAction.ToggleBoardItemStar("board-hn", "1001", item))
                }
            assertTrue(feature.state.value.readerState!!.isPromoting)
            assertFalse(
                canAutoFinishBoardReader(
                    item = item,
                    hasReadableBody = true,
                    suppressAutoFinish = false,
                    isPromoting = feature.state.value.readerState!!.isPromoting,
                )
            )
            assertTrue(
                markBoardReaderLoading(
                        current = feature.state.value,
                        boardId = "board-hn",
                        externalId = "1001",
                        resolvedFallback = item,
                    )
                    .readerState!!
                    .isPromoting
            )

            // Overlapping Star double-tap and Queue tap on the same item must be dropped.
            feature.execute(MainAction.ToggleBoardItemStar("board-hn", "1001", item))
            feature.execute(MainAction.ToggleBoardItemQueue("board-hn", "1001", item))
            assertTrue(statusMessages.isEmpty())

            testScheduler.advanceUntilIdle()
            firstStarJob.join()

            val afterFirst = feature.state.value.readerState!!
            val starredItem = afterFirst.initialItem!!
            assertFalse(afterFirst.isPromoting)
            assertEquals(listOf("Starred"), statusMessages)
            assertTrue(starredItem.isStarred)
            assertFalse(starredItem.isInQueue)

            // Once settled, subsequent promotions proceed and reset isPromoting cleanly.
            val queueJob =
                launch(UnconfinedTestDispatcher(testScheduler)) {
                    feature.execute(
                        MainAction.ToggleBoardItemQueue("board-hn", "1001", starredItem)
                    )
                }
            assertTrue(feature.state.value.readerState!!.isPromoting)
            testScheduler.advanceUntilIdle()
            queueJob.join()

            assertFalse(feature.state.value.readerState!!.isPromoting)
            assertTrue(feature.state.value.readerState!!.initialItem!!.isInQueue)
        } finally {
            env.close()
        }
    }

    @Test
    fun `BoardsFeatureModel resets isPromoting in finally when promotion fails`(
        @TempDir tempDir: File
    ) = runTest {
        val workerDispatcher = StandardTestDispatcher(testScheduler)
        val env =
            TestRocheEnv(
                tempDir,
                "board_reader_promoting_error.preferences_pb",
                dispatchers = testDispatchers(workerDispatcher),
            )
        try {
            val repo =
                mockRepository(
                    env.database,
                    env.settings,
                    transport = HttpTransport { HttpResponse(404, "not found") },
                    dispatchers = testDispatchers(workerDispatcher),
                )
            val item = testBoardItem(boardId = "missing-board", externalId = "9999")
            val statusMessages = mutableListOf<String>()
            val feature =
                BoardsFeatureModel(
                    scope = backgroundScope,
                    boardRepository = repo.boards,
                    catalog = repo.catalog,
                    onShowStatusMessage = statusMessages::add,
                    initialState =
                        BoardsFeatureState(
                            selectedReaderBoardId = "missing-board",
                            selectedReaderExternalId = "9999",
                            readerState =
                                BoardReaderUiState(
                                    boardId = "missing-board",
                                    externalId = "9999",
                                    initialItem = item,
                                    isLoading = false,
                                ),
                        ),
                )

            val job =
                launch(UnconfinedTestDispatcher(testScheduler)) {
                    feature.execute(MainAction.ToggleBoardItemStar("missing-board", "9999", item))
                }
            assertTrue(feature.state.value.readerState!!.isPromoting)
            testScheduler.advanceUntilIdle()
            job.join()

            assertFalse(feature.state.value.readerState!!.isPromoting)
            assertTrue(statusMessages.single().startsWith("Could not star story"))
        } finally {
            env.close()
        }
    }

    @Test
    fun `BoardsFeatureModel cleans up isPromoting and guard lock on coroutine cancellation`(
        @TempDir tempDir: File
    ) = runTest {
        val workerDispatcher = StandardTestDispatcher(testScheduler)
        val env =
            TestRocheEnv(
                tempDir,
                "board_reader_promoting_cancel.preferences_pb",
                dispatchers = testDispatchers(workerDispatcher),
            )
        try {
            val repo =
                mockRepository(
                    env.database,
                    env.settings,
                    transport = HttpTransport { HttpResponse(404, "not found") },
                    dispatchers = testDispatchers(workerDispatcher),
                )
            seedStoriesBoard(env, boardId = "board-hn", externalIds = listOf("1001"))
            val item = testBoardItem(boardId = "board-hn", externalId = "1001")
            val statusMessages = mutableListOf<String>()
            val feature =
                BoardsFeatureModel(
                    scope = backgroundScope,
                    boardRepository = repo.boards,
                    catalog = repo.catalog,
                    latestBoards = { repo.domainStreams.latestBoards },
                    onShowStatusMessage = statusMessages::add,
                    initialState =
                        BoardsFeatureState(
                            selectedBoardId = "board-hn",
                            selectedReaderBoardId = "board-hn",
                            selectedReaderExternalId = "1001",
                            readerState =
                                BoardReaderUiState(
                                    boardId = "board-hn",
                                    externalId = "1001",
                                    initialItem = item,
                                    isLoading = false,
                                ),
                        ),
                )

            val cancelledJob =
                launch(UnconfinedTestDispatcher(testScheduler)) {
                    feature.execute(MainAction.ToggleBoardItemStar("board-hn", "1001", item))
                }
            assertTrue(feature.state.value.readerState!!.isPromoting)

            cancelledJob.cancelAndJoin()
            assertFalse(feature.state.value.readerState!!.isPromoting)
            assertTrue(statusMessages.isEmpty())

            // Subsequent promotion on the same item must run cleanly after cancellation cleanup.
            val retryJob =
                launch(UnconfinedTestDispatcher(testScheduler)) {
                    feature.execute(MainAction.ToggleBoardItemStar("board-hn", "1001", item))
                }
            assertTrue(feature.state.value.readerState!!.isPromoting)
            testScheduler.advanceUntilIdle()
            retryJob.join()

            val afterRetry = feature.state.value.readerState!!
            assertFalse(afterRetry.isPromoting)
            assertEquals(listOf("Starred"), statusMessages)
            assertTrue(afterRetry.initialItem!!.isStarred)
        } finally {
            env.close()
        }
    }

    @Test
    fun `BoardsFeatureModel isolates isPromoting across story navigation and restores on reopen`(
        @TempDir tempDir: File
    ) = runTest {
        val workerDispatcher = StandardTestDispatcher(testScheduler)
        val env =
            TestRocheEnv(
                tempDir,
                "board_reader_promoting_nav.preferences_pb",
                dispatchers = testDispatchers(workerDispatcher),
            )
        try {
            val repo =
                mockRepository(
                    env.database,
                    env.settings,
                    transport = HttpTransport { HttpResponse(404, "not found") },
                    dispatchers = testDispatchers(workerDispatcher),
                )
            seedStoriesBoard(env, boardId = "board-hn", externalIds = listOf("1001", "1002"))
            val item1 = testBoardItem(boardId = "board-hn", externalId = "1001", rank = 1)
            val item2 = testBoardItem(boardId = "board-hn", externalId = "1002", rank = 2)
            val statusMessages = mutableListOf<String>()
            val feature =
                BoardsFeatureModel(
                    scope = backgroundScope,
                    boardRepository = repo.boards,
                    catalog = repo.catalog,
                    latestBoards = { repo.domainStreams.latestBoards },
                    onShowStatusMessage = statusMessages::add,
                    initialState =
                        BoardsFeatureState(
                            selectedBoardId = "board-hn",
                            selectedReaderBoardId = "board-hn",
                            selectedReaderExternalId = "1001",
                            readerState =
                                BoardReaderUiState(
                                    boardId = "board-hn",
                                    externalId = "1001",
                                    initialItem = item1,
                                    isLoading = false,
                                ),
                        ),
                )

            val promote1001 =
                launch(UnconfinedTestDispatcher(testScheduler)) {
                    feature.execute(MainAction.ToggleBoardItemStar("board-hn", "1001", item1))
                }
            assertTrue(feature.state.value.readerState!!.isPromoting)

            // Navigating to 1002 while 1001 is promoting must show isPromoting == false.
            feature.handleUiAction(MainAction.OpenBoardReader("board-hn", "1002", item2))
            val on1002 = feature.state.value.readerState!!
            assertEquals("1002", on1002.externalId)
            assertFalse(on1002.isPromoting)

            // Reopening 1001 while its promotion is still in flight must restore isPromoting.
            feature.handleUiAction(MainAction.OpenBoardReader("board-hn", "1001", item1))
            val backOn1001 = feature.state.value.readerState!!
            assertEquals("1001", backOn1001.externalId)
            assertTrue(backOn1001.isPromoting)

            // Switch back to 1002 and let 1001 complete; 1002 must remain isPromoting == false.
            feature.handleUiAction(MainAction.OpenBoardReader("board-hn", "1002", item2))
            assertEquals("1002", feature.state.value.readerState!!.externalId)
            assertFalse(feature.state.value.readerState!!.isPromoting)

            testScheduler.advanceUntilIdle()
            promote1001.join()

            val after1001Done = feature.state.value.readerState!!
            assertEquals("1002", after1001Done.externalId)
            assertFalse(after1001Done.isPromoting)
            assertEquals(listOf("Starred"), statusMessages)

            // Reopening 1001 after completion starts with isPromoting == false.
            feature.handleUiAction(MainAction.OpenBoardReader("board-hn", "1001", item1))
            assertEquals("1001", feature.state.value.readerState!!.externalId)
            assertFalse(feature.state.value.readerState!!.isPromoting)
            feature.cancelBoardReaderLoad()
        } finally {
            env.close()
        }
    }

    @Test
    fun `Peer mesh rescue count includes active cross-peer board errors and ignores paused ones`() {
        val localPeerId = "android-peer-1"
        val healthyFeed =
            FeedItem(
                id = "f-1",
                title = "Healthy Feed",
                url = "https://example.com/feed.xml",
                siteUrl = null,
                feedType = FeedType.RSS,
                unreadCount = 0,
                lastPolledBy = localPeerId,
            )
        val rescueFeed =
            healthyFeed.copy(
                id = "f-2",
                lastError = "HTTP 403",
                lastErrorBy = "server",
                consecutiveFailures = 1,
            )
        val rescueBoard =
            testBoardSummary(
                id = "b-rescue",
                isActive = true,
                lastError = "HTTP 503",
                lastErrorBy = "server",
                consecutiveFailures = 1,
            )
        val pausedRescueBoard = rescueBoard.copy(id = "b-paused", isActive = false)
        val localErrorBoard = rescueBoard.copy(id = "b-local", lastErrorBy = localPeerId)
        val multiFailureBoard = rescueBoard.copy(id = "b-multi", consecutiveFailures = 2)

        assertTrue(rescueBoard.isCrossPeerRescueError(localPeerId))
        assertFalse(localErrorBoard.isCrossPeerRescueError(localPeerId))
        assertFalse(multiFailureBoard.isCrossPeerRescueError(localPeerId))

        assertEquals(
            2,
            countCrossPeerRescueReady(
                activeFeeds = listOf(healthyFeed, rescueFeed),
                boards = listOf(rescueBoard, pausedRescueBoard, localErrorBoard, multiFailureBoard),
                localPeerId = localPeerId,
            ),
        )
        assertEquals(
            1,
            countCrossPeerRescueReady(
                activeFeeds = emptyList(),
                boards = listOf(rescueBoard, pausedRescueBoard),
                localPeerId = localPeerId,
            ),
        )
        assertEquals(
            "Equal-peer CRDT sync active · 1 peer error rescue ready",
            buildPeerMeshHealthSummary(
                totalFeeds = 0,
                onDevicePolledCount = 0,
                rescueReadyCount = 1,
            ),
        )
        assertEquals(
            "Equal-peer CRDT sync & dynamic cooperative polling active.",
            buildPeerMeshHealthSummary(
                totalFeeds = 0,
                onDevicePolledCount = 0,
                rescueReadyCount = 0,
            ),
        )
    }
}

private suspend fun seedSingleStoryBoard(env: TestRocheEnv, boardId: String, externalId: String) {
    seedStoriesBoard(env, boardId = boardId, externalIds = listOf(externalId))
}

private suspend fun seedStoriesBoard(
    env: TestRocheEnv,
    boardId: String,
    externalIds: List<String>,
) {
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
    dao.replaceBoardItemsInTx(
        boardId = boardId,
        items =
            externalIds.mapIndexed { index, externalId ->
                val rank = index + 1
                BoardItemEntity(
                    boardId = boardId,
                    externalId = externalId,
                    rank = rank,
                    title = "HN Story #$rank",
                    url = "https://blog.example.com/story-$rank",
                    discussionUrl = "https://news.ycombinator.com/item?id=$externalId",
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
            },
        snapshotFetchedAt = "2026-11-23T19:30:00Z",
    )
}

private fun testBoardItem(boardId: String, externalId: String, rank: Int = 1): BoardItemView =
    BoardItemView(
        boardId = boardId,
        externalId = externalId,
        rank = rank,
        title = "HN Story #$rank",
        url = "https://blog.example.com/story-$rank",
        discussionUrl = "https://news.ycombinator.com/item?id=$externalId",
        author = "author$rank",
        domain = "blog.example.com",
        publishedAt = "2026-11-23T18:00:00Z",
        score = 100 + rank,
        commentCount = 20 + rank,
        summary = null,
        selfTextHtml = null,
        fetchedAt = "2026-11-23T19:30:00Z",
    )

private fun testBoardSummary(
    id: String,
    isActive: Boolean,
    lastError: String?,
    lastErrorBy: String?,
    consecutiveFailures: Int,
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
        lastError = lastError,
        lastErrorBy = lastErrorBy,
        consecutiveFailures = consecutiveFailures,
    )
