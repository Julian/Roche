package com.grayvines.roche.ui.ranking

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalHapticFeedback
import com.grayvines.roche.ranking.RankBoardState
import com.grayvines.roche.ranking.RankClusterCandidate
import com.grayvines.roche.ranking.RankDropTarget
import com.grayvines.roche.ranking.findBucketCoords
import com.grayvines.roche.ranking.resolveRankDropTarget

internal data class CardRootBounds(
    val left: Float,
    val top: Float,
    val widthPx: Int,
    val heightPx: Int,
)

internal data class ActiveRankDragState(
    val candidate: RankClusterCandidate,
    val sourceBucketIndex: Int,
    val startLeftInRoot: Float,
    val startTopInRoot: Float,
    val widthPx: Int,
    val heightPx: Int,
    val frozenBucketBounds: List<Pair<Float, Float>> = emptyList(),
    val deltaX: Float = 0f,
    val deltaY: Float = 0f,
    val dropTarget: RankDropTarget? = null,
) {
    val currentCenterY: Float
        get() = startTopInRoot + heightPx * CARD_CENTER_FRACTION + deltaY
}

/**
 * Synchronous drag-and-drop coordinator for the cluster ranking board.
 *
 * Keeps [activeDrag] and layout bounds in-memory so rapid pointer events within a single frame
 * accumulate accurately, concurrent gestures cannot cancel or commit another gesture's drag, and
 * commits always read the live [RankBoardState] across round changes, skips, and resizes.
 */
internal class RankBoardDragController(
    private val getBoard: () -> RankBoardState,
    private val onCommitBoard: (RankBoardState) -> Unit,
    private val onHapticGrab: () -> Unit,
    private val onHapticTargetChange: () -> Unit,
) {
    var activeDrag by mutableStateOf<ActiveRankDragState?>(null)
        private set

    private var nextDragToken: Long = 0L
    private var activeDragToken: Long = 0L
    private val bucketBounds = HashMap<Int, Pair<Float, Float>>()
    private val cardBounds = HashMap<String, CardRootBounds>()

    fun reportBucketBounds(bucketIndex: Int, top: Float, bottom: Float) {
        bucketBounds[bucketIndex] = top to bottom
    }

    fun reportCardBounds(entryId: String, bounds: CardRootBounds) {
        cardBounds[entryId] = bounds
    }

    fun resetForBoard(board: RankBoardState) {
        clearActiveDrag()
        pruneBounds(board)
    }

    fun pruneStaleBounds(board: RankBoardState) {
        if (activeDrag != null) return
        pruneBounds(board)
    }

    fun clearActiveDrag() {
        activeDrag = null
        activeDragToken = 0L
    }

    private fun pruneBounds(board: RankBoardState) {
        val activeIds = board.rows().mapTo(HashSet()) { it.candidate.entryId }
        cardBounds.keys.retainAll(activeIds)
        bucketBounds.keys.retainAll(board.buckets.indices.toSet())
    }

    fun startDrag(entryId: String): Long? {
        if (activeDrag != null) return null
        val board = getBoard()
        val coords = findBucketCoords(board.buckets, entryId) ?: return null
        val candidate = board.buckets[coords.first][coords.second]
        val bounds = cardBounds[entryId] ?: return null
        val frozenBounds = board.buckets.indices.mapNotNull { idx -> bucketBounds[idx] }
        onHapticGrab()
        val token = ++nextDragToken
        activeDragToken = token
        activeDrag =
            ActiveRankDragState(
                candidate = candidate,
                sourceBucketIndex = coords.first,
                startLeftInRoot = bounds.left,
                startTopInRoot = bounds.top,
                widthPx = bounds.widthPx,
                heightPx = bounds.heightPx,
                frozenBucketBounds = frozenBounds,
            )
        return token
    }

    fun dragBy(token: Long, delta: Offset) {
        if (token != activeDragToken) return
        val drag = activeDrag ?: return
        val next = advanceRankDragState(drag, delta, getBoard(), bucketBounds)
        if (next.dropTarget != drag.dropTarget && next.dropTarget != null) {
            onHapticTargetChange()
        }
        activeDrag = next
    }

    fun onAutoScrolled(scrolledPx: Float) {
        val drag = activeDrag ?: return
        if (scrolledPx == 0f) return
        val shiftedFrozen =
            drag.frozenBucketBounds.map { (top, bottom) ->
                top - scrolledPx to bottom - scrolledPx
            }
        val shifted = drag.copy(frozenBucketBounds = shiftedFrozen)
        val next = advanceRankDragState(shifted, Offset.Zero, getBoard(), bucketBounds)
        if (next.dropTarget != drag.dropTarget && next.dropTarget != null) {
            onHapticTargetChange()
        }
        activeDrag = next
    }

    fun endDrag(token: Long) {
        if (token != activeDragToken) return
        val drag = activeDrag ?: return
        clearActiveDrag()
        val target = drag.dropTarget ?: return
        val board = getBoard()
        val updated = board.dropOnto(drag.candidate.entryId, target)
        if (updated != board) {
            onCommitBoard(updated)
        }
    }

    fun cancelDrag(token: Long) {
        if (token != activeDragToken) return
        clearActiveDrag()
    }
}

internal fun advanceRankDragState(
    drag: ActiveRankDragState,
    delta: Offset,
    board: RankBoardState,
    bucketBounds: Map<Int, Pair<Float, Float>>,
): ActiveRankDragState {
    val nextDeltaY = drag.deltaY + delta.y
    val centerY = drag.startTopInRoot + drag.heightPx * CARD_CENTER_FRACTION + nextDeltaY
    val orderedBounds =
        if (drag.frozenBucketBounds.size == board.buckets.size) {
            drag.frozenBucketBounds
        } else {
            board.buckets.indices.mapNotNull { idx -> bucketBounds[idx] }
        }
    val nextTarget =
        if (orderedBounds.size == board.buckets.size) {
            resolveRankDropTarget(centerY, drag.sourceBucketIndex, orderedBounds)
        } else {
            null
        }
    return drag.copy(
        deltaX = drag.deltaX + delta.x,
        deltaY = nextDeltaY,
        dropTarget = nextTarget,
    )
}

internal fun computeEdgeAutoScrollVelocity(
    cardCenterY: Float,
    viewportTop: Float,
    viewportBottom: Float,
    edgeZonePx: Float,
    maxSpeedPxPerSec: Float,
): Float {
    val viewportHeight = viewportBottom - viewportTop
    if (viewportHeight <= 0f || edgeZonePx <= 0f || maxSpeedPxPerSec <= 0f) {
        return 0f
    }
    val effectiveEdge = minOf(edgeZonePx, viewportHeight * CARD_CENTER_FRACTION)
    val topDist = cardCenterY - viewportTop
    val bottomDist = viewportBottom - cardCenterY
    return when {
        topDist < effectiveEdge -> {
            -((effectiveEdge - topDist) / effectiveEdge).coerceIn(0f, 1f) * maxSpeedPxPerSec
        }
        bottomDist < effectiveEdge -> {
            ((effectiveEdge - bottomDist) / effectiveEdge).coerceIn(0f, 1f) * maxSpeedPxPerSec
        }
        else -> {
            0f
        }
    }
}

@Composable
internal fun rememberRankDragController(
    board: RankBoardState,
    onCommitBoard: (RankBoardState) -> Unit,
): RankBoardDragController {
    val haptic = LocalHapticFeedback.current
    val currentBoard by rememberUpdatedState(board)
    val currentCommit by rememberUpdatedState(onCommitBoard)
    val controller =
        remember(haptic) {
            RankBoardDragController(
                getBoard = { currentBoard },
                onCommitBoard = { updated -> currentCommit(updated) },
                onHapticGrab = { haptic.performHapticFeedback(HapticFeedbackType.LongPress) },
                onHapticTargetChange = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                },
            )
        }
    DisposableEffect(controller) { onDispose { controller.clearActiveDrag() } }
    return controller
}

internal fun Modifier.rankDirectDrag(
    entryId: String,
    controller: RankBoardDragController,
): Modifier =
    pointerInput(entryId, controller) {
        awaitEachGesture { handleDirectDragGesture(entryId, controller) }
    }

private suspend fun AwaitPointerEventScope.handleDirectDragGesture(
    entryId: String,
    controller: RankBoardDragController,
) {
    val down = awaitFirstDown(requireUnconsumed = false)
    if (controller.activeDrag != null) return
    var dragToken: Long? = null
    val drag =
        awaitTouchSlopOrCancellation(down.id) { change, overSlop ->
            val token = controller.startDrag(entryId)
            if (token != null) {
                dragToken = token
                change.consume()
                val initialDelta =
                    if (change.id == down.id) {
                        change.position - down.position
                    } else {
                        overSlop
                    }
                controller.dragBy(token, initialDelta)
            }
        }
    val token = dragToken
    if (token != null && drag != null) {
        trackRankDrag(drag.id, token, controller)
    } else if (token != null) {
        controller.cancelDrag(token)
    }
}

internal fun Modifier.rankLongPressDrag(
    entryId: String,
    controller: RankBoardDragController,
): Modifier =
    pointerInput(entryId, controller) {
        awaitEachGesture { handleLongPressDragGesture(entryId, controller) }
    }

private suspend fun AwaitPointerEventScope.handleLongPressDragGesture(
    entryId: String,
    controller: RankBoardDragController,
) {
    val down = awaitFirstDown(requireUnconsumed = false)
    if (controller.activeDrag != null) return
    val longPress = awaitLongPressOrCancellation(down.id)
    if (longPress != null) {
        val token = controller.startDrag(entryId)
        if (token != null) {
            longPress.consume()
            trackRankDrag(longPress.id, token, controller)
        }
    }
}

private suspend fun AwaitPointerEventScope.trackRankDrag(
    pointerId: PointerId,
    token: Long,
    controller: RankBoardDragController,
) {
    var finished = false
    var keepTracking = true
    try {
        while (keepTracking) {
            val change =
                awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull {
                    it.id == pointerId
                }
            when {
                change == null || change.isConsumed -> {
                    keepTracking = false
                }
                change.changedToUp() -> {
                    change.consume()
                    finished = true
                    keepTracking = false
                }
                !change.pressed -> {
                    keepTracking = false
                }
                else -> {
                    val delta = change.positionChange()
                    if (delta != Offset.Zero) {
                        change.consume()
                        controller.dragBy(token, delta)
                    }
                }
            }
        }
    } finally {
        if (finished) controller.endDrag(token) else controller.cancelDrag(token)
    }
}

private const val CARD_CENTER_FRACTION = 0.5f
