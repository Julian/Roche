package com.grayvines.roche.ui

import androidx.compose.ui.geometry.Offset
import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.collectInBackground
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ranking.RankBoardState
import com.grayvines.roche.ranking.RankClusterCandidate
import com.grayvines.roche.ranking.RankDropTarget
import com.grayvines.roche.ranking.RankDropZone
import com.grayvines.roche.ui.ranking.CardRootBounds
import com.grayvines.roche.ui.ranking.RankBoardDragController
import com.grayvines.roche.ui.ranking.computeEdgeAutoScrollVelocity
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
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
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class RankDragAndSkipFixesTest {
    @TempDir lateinit var tempDir: File

    private var envOrNull: TestRocheEnv? = null
    private var viewModelOrNull: MainViewModel? = null

    private val env: TestRocheEnv
        get() =
            envOrNull
                ?: TestRocheEnv(tempDir, "rank_drag_skip_fixes.preferences_pb").also {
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
    fun `RankBoardDragController accumulates rapid deltas synchronously and stays live across board swaps`() {
        var liveBoard = RankBoardState.fromCandidates(candidatesOf("a", "b", "c", "d"))
        var grabHaptics = 0
        var targetHaptics = 0
        val controller =
            RankBoardDragController(
                getBoard = { liveBoard },
                onCommitBoard = { liveBoard = it },
                onHapticGrab = { grabHaptics += 1 },
                onHapticTargetChange = { targetHaptics += 1 },
            )
        reportFourRowBounds(controller, listOf("a", "b", "c", "d"))

        val token1 = requireNotNull(controller.startDrag("a"))
        // Rapid same-frame deltas before recomposition: move "a" (center y=50) to bottom third
        // of "c" (y=290 -> AFTER bucket 2).
        controller.dragBy(token1, Offset(0f, 80f))
        controller.dragBy(token1, Offset(0f, 80f))
        controller.dragBy(token1, Offset(0f, 80f))
        assertNotNull(controller.activeDrag?.dropTarget)
        controller.endDrag(token1)

        assertNull(controller.activeDrag)
        assertEquals(
            listOf(listOf("b"), listOf("c"), listOf("a"), listOf("d")),
            liveBoard.toOrderingGroups(),
        )
        assertEquals(1, grabHaptics)
        assertTrue(targetHaptics >= 1)

        // Simulate a Skip or Round 2 replacing the board with completely new candidates.
        liveBoard = RankBoardState.fromCandidates(candidatesOf("e", "f", "g", "h"))
        controller.resetForBoard(liveBoard)
        reportFourRowBounds(controller, listOf("e", "f", "g", "h"))

        // Drag "h" (center y=380) up to top third of "e" (y=15 -> BEFORE bucket 0).
        val token2 = requireNotNull(controller.startDrag("h"))
        controller.dragBy(token2, Offset(0f, -365f))
        controller.endDrag(token2)

        assertEquals(
            listOf(listOf("h"), listOf("e"), listOf("f"), listOf("g")),
            liveBoard.toOrderingGroups(),
        )
    }

    @Test
    fun `RankBoardDragController enforces token ownership, cancellation, tie drops, and edge auto-scroll`() {
        var liveBoard = RankBoardState.fromCandidates(candidatesOf("a", "b", "c", "d"))
        val controller =
            RankBoardDragController(
                getBoard = { liveBoard },
                onCommitBoard = { liveBoard = it },
                onHapticGrab = {},
                onHapticTargetChange = {},
            )
        assertNull(controller.startDrag("a")) // Missing bounds -> rejected.
        reportFourRowBounds(controller, listOf("a", "b", "c", "d"))
        assertNull(controller.startDrag("missing"))

        val tokenA = requireNotNull(controller.startDrag("a"))
        assertNull(controller.startDrag("b")) // Concurrent start rejected.

        // Cancel clears drag without modifying board.
        controller.dragBy(tokenA, Offset(0f, 240f))
        controller.cancelDrag(tokenA)
        assertNull(controller.activeDrag)
        assertEquals(
            listOf(listOf("a"), listOf("b"), listOf("c"), listOf("d")),
            liveBoard.toOrderingGroups(),
        )

        // Start drag B, then verify stale tokenA cannot drag, cancel, or end drag B.
        val tokenB = requireNotNull(controller.startDrag("b"))
        controller.dragBy(tokenA, Offset(0f, 500f))
        controller.cancelDrag(tokenA)
        controller.endDrag(tokenA)
        assertEquals("b", controller.activeDrag?.candidate?.entryId)

        // Auto-scrolling down shifts frozen bucket bounds up in root coordinates.
        controller.onAutoScrolled(scrolledPx = 110f)
        // "b" center is still y=160; after scrolling down 110px, bucket 2 ("c") shifted from
        // [220, 320] to [110, 210] -> center y=160 lands squarely in TIE zone of bucket 2.
        assertEquals(RankDropTarget(2, RankDropZone.TIE), controller.activeDrag?.dropTarget)
        controller.endDrag(tokenB)
        assertEquals(
            listOf(listOf("a"), listOf("c", "b"), listOf("d")),
            liveBoard.toOrderingGroups(),
        )

        // Edge auto-scroll velocity sign and deadzone checks.
        assertTrue(computeEdgeAutoScrollVelocity(110f, 100f, 500f, 50f, 300f) < 0f)
        assertTrue(computeEdgeAutoScrollVelocity(490f, 100f, 500f, 50f, 300f) > 0f)
        assertEquals(0f, computeEdgeAutoScrollVelocity(300f, 100f, 500f, 50f, 300f))
    }

    @Test
    fun `focused skip relaxes confusability floor when only current opponents exceed 0_15`() =
        runTest {
            val ids = seedMovies(6)
            // Tie ids[0] and ids[1] far above ids[2..5] so ONLY ids[1] has confusability >= 0.15
            // with ids[0], while ids[2..5] all fall below MIN_CONFUSABILITY.
            repeat(6) {
                env.repository.catalog.recordComparison(
                    listOf(
                        listOf(ids[0], ids[1]),
                        listOf(ids[2]),
                        listOf(ids[3]),
                        listOf(ids[4]),
                        listOf(ids[5]),
                    )
                )
            }
            val uiJob = collectInBackground(viewModel.modalState)
            viewModel.modalState.first { it.catalog.lists.any { list -> list.entryCount >= 6 } }

            viewModel.dispatch(MainAction.StartRankingSession("movies", ids[0]))
            val initial =
                viewModel.modalState.first { it.rankSession?.cluster?.isNotEmpty() == true }
            val session0 = requireNotNull(initial.rankSession)
            val initialIds = session0.cluster.map { it.entryId }.toSet()
            assertEquals(setOf(ids[0], ids[1]), initialIds)

            viewModel.dispatch(MainAction.SkipRankCluster())
            val afterSkip = viewModel.modalState.first { it.rankSession?.skipCount == 1 }
            val skipped = requireNotNull(afterSkip.rankSession)
            val skippedIds = skipped.cluster.map { it.entryId }.toSet()

            assertTrue(ids[0] in skippedIds)
            assertFalse(ids[1] in skippedIds)
            assertNotEquals(initialIds, skippedIds)
            assertNull(skipped.inlineNotice)
            uiJob.cancel()
        }

    @Test
    fun `general skip on 6-item list at k5 cycles all six subsets without ping-pong`() = runTest {
        val ids = seedMovies(6)
        // Lower variance/mean of ids[5] so ids[0..4] retain full cold-start variance (1.0).
        val anchorAlbum =
            env.repository.catalog.logEntry(
                input = UpsertCatalogEntryInput(kind = EntryKind.ALBUM, title = "Anchor Album"),
                status = ConsumptionStatus.CONSUMED,
            )
        repeat(4) {
            env.repository.catalog.recordComparison(listOf(listOf(anchorAlbum), listOf(ids[5])))
        }
        val uiJob = collectInBackground(viewModel.modalState)
        viewModel.modalState.first { it.catalog.lists.any { list -> list.entryCount >= 6 } }

        viewModel.dispatch(MainAction.StartRankingSession("movies", null))
        val initial = viewModel.modalState.first { it.rankSession?.cluster?.size == 5 }
        val seenSubsets =
            mutableListOf(requireNotNull(initial.rankSession).cluster.map { it.entryId }.toSet())

        // All 6 subsets of size 5 from 6 items must appear before any subset repeats.
        for (step in 1..5) {
            viewModel.dispatch(MainAction.SkipRankCluster())
            val state = viewModel.modalState.first { it.rankSession?.skipCount == step }
            val session = requireNotNull(state.rankSession)
            val subset = session.cluster.map { it.entryId }.toSet()
            assertEquals(5, subset.size)
            assertFalse(subset in seenSubsets)
            assertNull(session.inlineNotice)
            seenSubsets.add(subset)
        }
        assertEquals(6, seenSubsets.toSet().size)

        // Skip #6 wraps cleanly without repeating Skip #5's board.
        viewModel.dispatch(MainAction.SkipRankCluster())
        val wrapped = viewModel.modalState.first { it.rankSession?.skipCount == 6 }
        val wrappedIds = requireNotNull(wrapped.rankSession).cluster.map { it.entryId }.toSet()
        assertNotEquals(seenSubsets.last(), wrappedIds)
        uiJob.cancel()
    }

    @Test
    fun `skip after manual exclusion on 5-item list keeps item excluded and shows notice`() =
        runTest {
            seedMovies(5)
            val uiJob = collectInBackground(viewModel.modalState)
            viewModel.modalState.first { it.catalog.lists.any { list -> list.entryCount >= 5 } }

            viewModel.dispatch(MainAction.StartRankingSession("movies", null))
            val started = viewModel.modalState.first { it.rankSession?.cluster?.size == 5 }
            val allIds = requireNotNull(started.rankSession).cluster.map { it.entryId }
            val activeFour = allIds.take(4)
            val excludedOne = allIds.last()

            viewModel.dispatch(
                MainAction.SkipRankCluster(
                    activeEntryIds = activeFour,
                    manualExcludedIds = setOf(excludedOne),
                )
            )
            val noticed = viewModel.modalState.first { it.rankSession?.inlineNotice != null }
            val session = requireNotNull(noticed.rankSession)
            assertEquals(0, session.skipCount)
            assertTrue(session.inlineNotice!!.contains("excluded", ignoreCase = true))
            uiJob.cancel()
        }

    @Test
    fun `skip after manual exclusion on 6-item list swaps in unseen item while keeping excluded out`() =
        runTest {
            seedMovies(6)
            val uiJob = collectInBackground(viewModel.modalState)
            viewModel.modalState.first { it.catalog.lists.any { list -> list.entryCount >= 6 } }

            viewModel.dispatch(MainAction.StartRankingSession("movies", null))
            val started = viewModel.modalState.first { it.rankSession?.cluster?.size == 5 }
            val initialIds = requireNotNull(started.rankSession).cluster.map { it.entryId }
            val activeFour = initialIds.take(4)
            val excludedOne = initialIds.last()

            viewModel.dispatch(
                MainAction.SkipRankCluster(
                    activeEntryIds = activeFour,
                    manualExcludedIds = setOf(excludedOne),
                )
            )
            val skipped = viewModel.modalState.first { it.rankSession?.skipCount == 1 }
            val nextSession = requireNotNull(skipped.rankSession)
            val nextIds = nextSession.cluster.map { it.entryId }.toSet()

            assertFalse(excludedOne in nextIds)
            assertTrue(excludedOne in nextSession.excludedOpponents)
            assertTrue(nextIds.any { it !in initialIds })
            assertNull(nextSession.inlineNotice)
            uiJob.cancel()
        }

    @Test
    fun `skip on 2-item list shows generic notice and DismissRankInlineNotice clears it cleanly`() =
        runTest {
            seedMovies(2)
            val uiJob = collectInBackground(viewModel.modalState)
            viewModel.modalState.first { it.catalog.lists.any { list -> list.entryCount >= 2 } }

            viewModel.dispatch(MainAction.StartRankingSession("movies", null))
            viewModel.modalState.first { it.rankSession?.cluster?.size == 2 }

            viewModel.dispatch(MainAction.SkipRankCluster())
            val noticed = viewModel.modalState.first { it.rankSession?.inlineNotice != null }
            val firstNotice = requireNotNull(noticed.rankSession)
            assertEquals("No other combinations to compare right now", firstNotice.inlineNotice)
            assertEquals(1L, firstNotice.inlineNoticeSequence)

            viewModel.dispatch(MainAction.DismissRankInlineNotice)
            val dismissed = viewModel.modalState.first { it.rankSession?.inlineNotice == null }
            assertNull(dismissed.rankSession?.inlineNotice)

            // A second failed Skip re-displays the banner with a fresh sequence.
            viewModel.dispatch(MainAction.SkipRankCluster())
            val reNoticed = viewModel.modalState.first { it.rankSession?.inlineNotice != null }
            assertEquals(2L, reNoticed.rankSession?.inlineNoticeSequence)
            uiJob.cancel()
        }

    @Test
    fun `skip deprioritizes already-judged pair on 4-item list at k2`() = runTest {
        seedMovies(4)
        val uiJob = collectInBackground(viewModel.modalState)
        viewModel.modalState.first { it.catalog.lists.any { list -> list.entryCount >= 4 } }

        viewModel.dispatch(MainAction.StartRankingSession("movies", null))
        val started = viewModel.modalState.first { it.rankSession?.cluster?.size == 4 }
        val allFour = requireNotNull(started.rankSession).cluster.map { it.entryId }
        val judgedPair = allFour.take(2)

        viewModel.dispatch(MainAction.SetRankClusterSize(2, reloadCluster = false))
        viewModel.modalState.first { it.rankSession?.targetClusterSize == 2 }

        viewModel.dispatch(MainAction.SubmitRankCluster(ordering = judgedPair.map(::listOf)))
        val round1 = viewModel.modalState.first { it.rankSession?.roundIndex == 1 }
        val round1Ids = requireNotNull(round1.rankSession).cluster.map { it.entryId }.toSet()

        viewModel.dispatch(MainAction.SkipRankCluster())
        val skipped = viewModel.modalState.first { it.rankSession?.skipCount == 1 }
        val skippedIds = requireNotNull(skipped.rankSession).cluster.map { it.entryId }.toSet()

        assertNotEquals(round1Ids, skippedIds)
        assertNotEquals(judgedPair.toSet(), skippedIds)
        uiJob.cancel()
    }

    @Test
    fun `skip on list where all items are already shown sets inline notice inside sheet`() =
        runTest {
            seedMovies(4)
            val uiJob = collectInBackground(viewModel.modalState)
            viewModel.modalState.first { it.catalog.lists.any { list -> list.entryCount >= 4 } }

            viewModel.dispatch(MainAction.StartRankingSession("movies", null))
            val initial = viewModel.modalState.first { it.rankSession?.cluster?.size == 4 }
            assertNull(initial.rankSession?.inlineNotice)

            viewModel.dispatch(MainAction.SkipRankCluster())
            val noticed = viewModel.modalState.first { it.rankSession?.inlineNotice != null }
            val noticeSession = requireNotNull(noticed.rankSession)
            assertEquals(0, noticeSession.skipCount)
            assertTrue(noticeSession.inlineNotice!!.contains("Compare size"))
            assertFalse(noticeSession.inlineNoticeSequence == 0L)

            // Lowering Compare size clears the inline notice and lets Skip draw a new pair.
            viewModel.dispatch(MainAction.SetRankClusterSize(2, reloadCluster = false))
            val resized = viewModel.modalState.first { it.rankSession?.targetClusterSize == 2 }
            assertNull(resized.rankSession?.inlineNotice)

            val firstPair = requireNotNull(resized.rankSession).cluster.take(2).map { it.entryId }
            viewModel.dispatch(MainAction.SkipRankCluster(activeEntryIds = firstPair))
            val skipped = viewModel.modalState.first { it.rankSession?.skipCount == 1 }
            assertNotEquals(
                firstPair.toSet(),
                requireNotNull(skipped.rankSession).cluster.map { it.entryId }.toSet(),
            )
            uiJob.cancel()
        }

    private suspend fun seedMovies(count: Int): List<String> =
        (1..count).map { idx ->
            env.repository.catalog.logEntry(
                input =
                    UpsertCatalogEntryInput(
                        kind = EntryKind.MOVIE,
                        title = "Movie $idx",
                        creators = listOf("Director $idx"),
                        releaseYear = 1990 + idx,
                    ),
                status = ConsumptionStatus.CONSUMED,
            )
        }

    private fun candidatesOf(vararg ids: String): List<RankClusterCandidate> = ids.map { id ->
        RankClusterCandidate(
            entryId = id,
            title = "Work ${id.uppercase()}",
            subtitle = "",
            thumbnailUrl = null,
            mean = 0.0,
            variance = 1.0,
        )
    }

    private fun reportFourRowBounds(
        controller: RankBoardDragController,
        ids: List<String>,
    ) {
        ids.forEachIndexed { idx, id ->
            val top = idx * 110f
            controller.reportBucketBounds(idx, top, top + 100f)
            controller.reportCardBounds(
                id,
                CardRootBounds(left = 40f, top = top, widthPx = 800, heightPx = 100),
            )
        }
    }
}
