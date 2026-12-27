package com.grayvines.roche

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.grayvines.roche.data.catalog.ProvisionalFocusRank
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ranking.RankClusterCandidate
import com.grayvines.roche.ui.ranking.ActiveClusterRankBody
import com.grayvines.roche.ui.ranking.ActiveRankSessionUiState
import com.grayvines.roche.ui.ranking.FocusedRankBottomSheet
import com.grayvines.roche.ui.ranking.FocusedRankScreen
import com.grayvines.roche.ui.ranking.RankSessionAction
import com.grayvines.roche.ui.theme.RocheTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FocusedRankSheetTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun dragReordersBeforeAndAfterSkipAndInlineNoticeDismissesAndReappears() {
        val skippedCluster = sampleCluster("d", "e", "f")
        val submittedOrderings = mutableListOf<List<List<String>>>()
        var sessionState by mutableStateOf(initialSession(sampleCluster("a", "b", "c")))

        composeRule.setContent {
            RocheTheme {
                FocusedRankBottomSheet(
                    session = sessionState,
                    onAction = { action ->
                        sessionState =
                            handleTestRankAction(
                                current = sessionState,
                                action = action,
                                skippedCluster = skippedCluster,
                                submittedOrderings = submittedOrderings,
                            )
                    },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("focused_rank_sheet").assertIsDisplayed()

        dragCardBelowLast(sourceTag = "rank_candidate_0", lastTag = "rank_candidate_2")
        submitAndAssertOrder(submittedOrderings, listOf(listOf("b"), listOf("c"), listOf("a")))

        composeRule.onNodeWithTag("rank_skip_btn").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Movie D").assertIsDisplayed()

        // Drag AFTER Skip via grip handle (regression for stale drag handler closure).
        dragCardAboveFirst(sourceTag = "rank_drag_handle_f", firstTag = "rank_candidate_0")
        submitAndAssertOrder(submittedOrderings, listOf(listOf("f"), listOf("d"), listOf("e")))

        // Drag card #1 ("f") onto center of card #2 ("d") to tie them -> [[d, f], [e]].
        dragCardOntoCenter(sourceTag = "rank_candidate_0", targetTag = "rank_candidate_1")
        submitAndAssertOrder(submittedOrderings, listOf(listOf("d", "f"), listOf("e")))

        // Trigger inline notice, dismiss it, then trigger it again to verify re-display.
        composeRule.onNodeWithTag("rank_skip_btn").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("rank_inline_notice").assertIsDisplayed()
        composeRule.onNodeWithTag("rank_inline_notice").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("rank_inline_notice").assertDoesNotExist()
        composeRule.onNodeWithTag("rank_skip_btn").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("rank_inline_notice").assertIsDisplayed()
    }

    @Test
    fun fiveCardBoardSupportsRepeatedReordersAndQuickActionTaps() {
        val submittedOrderings = mutableListOf<List<List<String>>>()
        val session = initialSession(sampleCluster("a", "b", "c", "d", "e"))

        composeRule.setContent {
            RocheTheme {
                FocusedRankBottomSheet(
                    session = session,
                    onAction = { action ->
                        if (action is RankSessionAction.SubmitCluster) {
                            submittedOrderings.add(action.ordering)
                        }
                    },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("rank_skip_btn").assertIsDisplayed()
        composeRule.onNodeWithTag("rank_submit_btn").assertIsDisplayed()

        // Quick tie (`=`) and exclude (`×`) buttons remain cleanly tappable with direct card drag.
        composeRule.onNodeWithTag("rank_tie_toggle_1").performClick()
        composeRule.waitForIdle()
        submitAndAssertOrder(
            submittedOrderings,
            listOf(listOf("a", "b"), listOf("c"), listOf("d"), listOf("e")),
        )
        composeRule.onNodeWithTag("rank_tie_toggle_1").performClick()
        composeRule.onNodeWithTag("rank_exclude_4").performClick()
        composeRule.waitForIdle()
        submitAndAssertOrder(
            submittedOrderings,
            listOf(listOf("a"), listOf("b"), listOf("c"), listOf("d")),
        )
        composeRule.onNodeWithTag("rank_restore_e").performClick()
        composeRule.waitForIdle()

        // Repeated grip and card drags reorder accurately.
        dragCardAboveFirst(sourceTag = "rank_drag_handle_e", firstTag = "rank_candidate_0")
        dragCardBelowLast(sourceTag = "rank_drag_handle_e", lastTag = "rank_candidate_4")
        dragCardAboveFirst(sourceTag = "rank_drag_handle_e", firstTag = "rank_candidate_0")

        submitAndAssertOrder(
            submittedOrderings,
            listOf(listOf("e"), listOf("a"), listOf("b"), listOf("c"), listOf("d")),
        )
    }

    @Test
    fun scrollableOverflowBoardSupportsGripDragLongPressDragAndVerticalScroll() {
        val submittedOrderings = mutableListOf<List<List<String>>>()
        val session = initialSession(sampleCluster("a", "b", "c", "d", "e"))

        composeRule.setContent {
            RocheTheme {
                Box(modifier = Modifier.fillMaxWidth().height(440.dp)) {
                    ActiveClusterRankBody(
                        session = session,
                        onAction = { action ->
                            if (action is RankSessionAction.SubmitCluster) {
                                submittedOrderings.add(action.ordering)
                            }
                        },
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("rank_submit_btn").assertIsDisplayed()

        // Grip handle direct drag reorders cleanly even when the board overflows vertically.
        dragCardAboveFirst(sourceTag = "rank_drag_handle_b", firstTag = "rank_candidate_0")
        submitAndAssertOrder(
            submittedOrderings,
            listOf(listOf("b"), listOf("a"), listOf("c"), listOf("d"), listOf("e")),
        )

        // Long-press on card body reorders when allowDirectCardDrag == false.
        longPressDragCardBelow(sourceTag = "rank_candidate_0", targetTag = "rank_candidate_1")
        submitAndAssertOrder(
            submittedOrderings,
            listOf(listOf("a"), listOf("b"), listOf("c"), listOf("d"), listOf("e")),
        )

        // Long-pressing without moving on `=` button does not fire a spurious tie toggle.
        assertLongPressOnTieDoesNotToggle(submittedOrderings)

        // Normal upward swipe on card body scrolls vertically without reordering.
        assertCardSwipeScrollsWithoutReordering(submittedOrderings)
    }

    @Test
    fun focusedSessionShowsStopPlacingSubtleRoundAndNoFixedRoundTotal() {
        val focusedRound1 =
            ActiveRankSessionUiState(
                collectionIdOrSlug = "albums",
                collectionTitle = "Albums",
                focusEntryId = "a",
                roundIndex = 1,
                roundCap = 10,
                targetClusterSize = 3,
                loadedMaxK = 3,
                collectionMemberCount = 20,
                cluster = sampleCluster("a", "b", "c"),
                provisionalRank = ProvisionalFocusRank(rank = 4, totalCount = 20, tier = 'A'),
            )

        composeRule.setContent {
            RocheTheme {
                ActiveClusterRankBody(
                    session = focusedRound1,
                    onAction = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("rank_done_placing_btn").assertIsDisplayed()
        composeRule.onNodeWithText("Stop Placing").assertIsDisplayed()
        composeRule.onNodeWithText("Done Placing").assertDoesNotExist()
        composeRule.onNodeWithText("Round 2").assertIsDisplayed()
        composeRule.onNodeWithText("Round 2 of 10").assertDoesNotExist()
        composeRule.onNodeWithText("Round 2 of 5").assertDoesNotExist()
        composeRule.onNodeWithText("~#4 of 20").assertIsDisplayed()
    }

    @Test
    fun pairwiseHeroDuelShowsSwapButtonAndEnrichingIndicator() {
        val submittedOrderings = mutableListOf<List<List<String>>>()
        val pairSession =
            ActiveRankSessionUiState(
                collectionIdOrSlug = "artists",
                collectionTitle = "Artists",
                roundIndex = 0,
                targetClusterSize = 2,
                loadedMaxK = 2,
                collectionMemberCount = 10,
                cluster =
                    listOf(
                        RankClusterCandidate(
                            entryId = "a",
                            title = "Miles Davis",
                            subtitle = "",
                            thumbnailUrl = null,
                            mean = 0.2,
                            variance = 0.8,
                            kind = EntryKind.ARTIST,
                            summary = "American jazz trumpeter and bandleader.",
                        ),
                        RankClusterCandidate(
                            entryId = "b",
                            title = "John Coltrane",
                            subtitle = "",
                            thumbnailUrl = null,
                            mean = 0.1,
                            variance = 0.8,
                            kind = EntryKind.ARTIST,
                            summary = "American jazz saxophonist and composer.",
                        ),
                    ),
                enrichingEntryIds = setOf("a"),
            )

        composeRule.setContent {
            RocheTheme {
                FocusedRankScreen(
                    session = pairSession,
                    onAction = { action ->
                        if (action is RankSessionAction.SubmitCluster) {
                            submittedOrderings.add(action.ordering)
                        }
                    },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("focused_rank_sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("rank_enriching_pill").assertIsDisplayed()
        composeRule.onNodeWithTag("rank_swap_pair_btn").assertIsDisplayed()

        composeRule.onNodeWithTag("rank_swap_pair_btn").performClick()
        composeRule.waitForIdle()
        submitAndAssertOrder(submittedOrderings, listOf(listOf("b"), listOf("a")))

        // Tapping the second card in HERO_DUEL promotes it back to #1.
        composeRule.onNodeWithText("Miles Davis").performClick()
        composeRule.waitForIdle()
        submitAndAssertOrder(submittedOrderings, listOf(listOf("a"), listOf("b")))
    }

    private fun assertLongPressOnTieDoesNotToggle(submittedOrderings: List<List<List<String>>>) {
        composeRule.onNodeWithTag("rank_tie_toggle_1").performTouchInput {
            down(center)
            advanceEventTime(600L)
            up()
        }
        composeRule.waitForIdle()
        submitAndAssertOrder(
            submittedOrderings,
            listOf(listOf("a"), listOf("b"), listOf("c"), listOf("d"), listOf("e")),
        )
    }

    private fun assertCardSwipeScrollsWithoutReordering(
        submittedOrderings: List<List<List<String>>>
    ) {
        val topBeforeScroll =
            composeRule.onNodeWithTag("rank_candidate_0").fetchSemanticsNode().boundsInRoot.top
        val scrollDistPx = with(composeRule.density) { 100.dp.toPx() }
        composeRule.onNodeWithTag("rank_candidate_1").performTouchInput {
            swipe(
                start = center,
                end = Offset(center.x, center.y - scrollDistPx),
                durationMillis = 250L,
            )
        }
        composeRule.waitForIdle()
        val topAfterScroll =
            composeRule.onNodeWithTag("rank_candidate_0").fetchSemanticsNode().boundsInRoot.top
        assertTrue(topAfterScroll < topBeforeScroll)
        submitAndAssertOrder(
            submittedOrderings,
            listOf(listOf("a"), listOf("b"), listOf("c"), listOf("d"), listOf("e")),
        )
    }

    private fun dragCardOntoCenter(sourceTag: String, targetTag: String) {
        val sourceBounds = composeRule.onNodeWithTag(sourceTag).fetchSemanticsNode().boundsInRoot
        val targetBounds = composeRule.onNodeWithTag(targetTag).fetchSemanticsNode().boundsInRoot
        val deltaY = targetBounds.center.y - sourceBounds.center.y
        composeRule.onNodeWithTag(sourceTag).performTouchInput {
            swipe(
                start = center,
                end = Offset(center.x, center.y + deltaY),
                durationMillis = 300L,
            )
        }
        composeRule.waitForIdle()
    }

    private fun dragCardBelowLast(sourceTag: String, lastTag: String) {
        val marginPx = with(composeRule.density) { 28.dp.toPx() }
        val sourceBounds = composeRule.onNodeWithTag(sourceTag).fetchSemanticsNode().boundsInRoot
        val lastBounds = composeRule.onNodeWithTag(lastTag).fetchSemanticsNode().boundsInRoot
        val distance = lastBounds.bottom - sourceBounds.center.y + marginPx
        composeRule.onNodeWithTag(sourceTag).performTouchInput {
            swipe(
                start = center,
                end = Offset(center.x, center.y + distance),
                durationMillis = 300L,
            )
        }
        composeRule.waitForIdle()
    }

    private fun dragCardAboveFirst(sourceTag: String, firstTag: String) {
        val marginPx = with(composeRule.density) { 28.dp.toPx() }
        val firstBounds = composeRule.onNodeWithTag(firstTag).fetchSemanticsNode().boundsInRoot
        val sourceBounds = composeRule.onNodeWithTag(sourceTag).fetchSemanticsNode().boundsInRoot
        val distance = sourceBounds.center.y - firstBounds.top + marginPx
        composeRule.onNodeWithTag(sourceTag).performTouchInput {
            swipe(
                start = center,
                end = Offset(center.x, center.y - distance),
                durationMillis = 300L,
            )
        }
        composeRule.waitForIdle()
    }

    private fun longPressDragCardBelow(sourceTag: String, targetTag: String) {
        val marginPx = with(composeRule.density) { 12.dp.toPx() }
        val sourceBounds = composeRule.onNodeWithTag(sourceTag).fetchSemanticsNode().boundsInRoot
        val targetBounds = composeRule.onNodeWithTag(targetTag).fetchSemanticsNode().boundsInRoot
        val distance = targetBounds.bottom - sourceBounds.center.y + marginPx
        composeRule.onNodeWithTag(sourceTag).performTouchInput {
            down(center)
            advanceEventTime(600L)
            moveBy(Offset(0f, distance), delayMillis = 120L)
            up()
        }
        composeRule.waitForIdle()
    }

    private fun submitAndAssertOrder(
        submittedOrderings: List<List<List<String>>>,
        expected: List<List<String>>,
    ) {
        composeRule.onNodeWithTag("rank_submit_btn").performClick()
        composeRule.waitForIdle()
        assertEquals(expected, submittedOrderings.last())
    }

    private fun handleTestRankAction(
        current: ActiveRankSessionUiState,
        action: RankSessionAction,
        skippedCluster: List<RankClusterCandidate>,
        submittedOrderings: MutableList<List<List<String>>>,
    ): ActiveRankSessionUiState =
        when (action) {
            is RankSessionAction.SubmitCluster -> {
                submittedOrderings.add(action.ordering)
                current
            }
            RankSessionAction.DismissInlineNotice -> {
                current.copy(inlineNotice = null)
            }
            is RankSessionAction.SkipCluster -> {
                if (current.skipCount == 0) {
                    current.copy(cluster = skippedCluster, skipCount = 1, inlineNotice = null)
                } else {
                    current.copy(
                        inlineNotice = "No other combinations to compare right now",
                        inlineNoticeSequence = current.inlineNoticeSequence + 1L,
                    )
                }
            }
            else -> {
                current
            }
        }

    private fun initialSession(cluster: List<RankClusterCandidate>): ActiveRankSessionUiState =
        ActiveRankSessionUiState(
            collectionIdOrSlug = "movies",
            collectionTitle = "Movies",
            roundIndex = 0,
            targetClusterSize = cluster.size,
            loadedMaxK = cluster.size,
            collectionMemberCount = 6,
            cluster = cluster,
        )

    private fun sampleCluster(vararg ids: String): List<RankClusterCandidate> = ids.map { id ->
        RankClusterCandidate(
            entryId = id,
            title = "Movie ${id.uppercase()}",
            subtitle = "2020",
            thumbnailUrl = null,
            mean = 0.0,
            variance = 1.0,
        )
    }
}
