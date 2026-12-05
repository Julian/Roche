@file:Suppress("TooManyFunctions")

package com.grayvines.roche.ui.ranking

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.grayvines.roche.ranking.EpRankingEngine
import com.grayvines.roche.ranking.RankBoardState
import com.grayvines.roche.ranking.RankClusterCandidate
import com.grayvines.roche.ranking.RankDropZone
import com.grayvines.roche.ui.components.dashedRoundBorder
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheColors
import com.grayvines.roche.ui.theme.RocheCornerRadius
import com.grayvines.roche.ui.theme.RocheShapes

@Composable
internal fun DraggableRankBoard(
    board: RankBoardState,
    focusEntryId: String?,
    isWide: Boolean,
    allowDirectCardDrag: Boolean,
    dragController: RankBoardDragController,
    onBoardChange: (RankBoardState) -> Unit,
    onPlayCandidate: (RankClusterCandidate) -> Unit = {},
) {
    var boardOrigin by remember { mutableStateOf(Offset.Zero) }
    val activeDrag = dragController.activeDrag

    Box(
        modifier =
            Modifier.fillMaxWidth().onGloballyPositioned { coords ->
                boardOrigin = coords.positionInRoot()
            }
    ) {
        RankBucketsColumn(
            board = board,
            focusEntryId = focusEntryId,
            isWide = isWide,
            allowDirectCardDrag = allowDirectCardDrag,
            activeDrag = activeDrag,
            dragController = dragController,
            onBoardChange = onBoardChange,
            onPlayCandidate = onPlayCandidate,
        )
        if (activeDrag != null) {
            FloatingDraggedRankCard(
                drag = activeDrag,
                boardOriginProvider = { boardOrigin },
                isFocused = activeDrag.candidate.entryId == focusEntryId,
            )
        }
    }
}

@Composable
private fun RankBucketsColumn(
    board: RankBoardState,
    focusEntryId: String?,
    isWide: Boolean,
    allowDirectCardDrag: Boolean,
    activeDrag: ActiveRankDragState?,
    dragController: RankBoardDragController,
    onBoardChange: (RankBoardState) -> Unit,
    onPlayCandidate: (RankClusterCandidate) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        var runningRank = 1
        board.buckets.forEachIndexed { bIdx, bucket ->
            val displayRank = runningRank
            val startFlatIndex = runningRank - 1
            runningRank += bucket.size
            RankBucketRow(
                bucketIndex = bIdx,
                displayRank = displayRank,
                startFlatIndex = startFlatIndex,
                bucket = bucket,
                totalBuckets = board.buckets.size,
                canExcludeAny = board.size > EpRankingEngine.MIN_K,
                focusEntryId = focusEntryId,
                isWide = isWide,
                allowDirectCardDrag = allowDirectCardDrag,
                draggedEntryId = activeDrag?.candidate?.entryId,
                dropZone = activeDrag?.dropTarget?.takeIf { it.bucketIndex == bIdx }?.zone,
                dragController = dragController,
                onMoveUp = { id -> onBoardChange(board.moveUp(id)) },
                onMoveDown = { id -> onBoardChange(board.moveDown(id)) },
                onToggleTie = { id -> onBoardChange(board.toggleTieWithAbove(id)) },
                onExclude = { id -> onBoardChange(board.exclude(id, focusEntryId)) },
                onPlayCandidate = onPlayCandidate,
            )
        }
    }
}

@Composable
private fun RankBucketRow(
    bucketIndex: Int,
    displayRank: Int,
    startFlatIndex: Int,
    bucket: List<RankClusterCandidate>,
    totalBuckets: Int,
    canExcludeAny: Boolean,
    focusEntryId: String?,
    isWide: Boolean,
    allowDirectCardDrag: Boolean,
    draggedEntryId: String?,
    dropZone: RankDropZone?,
    dragController: RankBoardDragController,
    onMoveUp: (String) -> Unit,
    onMoveDown: (String) -> Unit,
    onToggleTie: (String) -> Unit,
    onExclude: (String) -> Unit,
    onPlayCandidate: (RankClusterCandidate) -> Unit,
) {
    val colors = LocalRocheColors.current
    val isTiedBucket = bucket.size > 1
    val isDropTie = dropZone == RankDropZone.TIE
    val showDashed = isTiedBucket || isDropTie
    Box(
        modifier =
            Modifier.fillMaxWidth().onGloballyPositioned { coords ->
                val top = coords.positionInRoot().y
                dragController.reportBucketBounds(bucketIndex, top, top + coords.size.height)
            }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().bucketChrome(isTiedBucket, isDropTie, colors),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RankBucketGutter(displayRank = displayRank, isTied = showDashed)
            RankBucketCardsArea(
                bucketIndex,
                startFlatIndex,
                bucket,
                totalBuckets,
                canExcludeAny,
                focusEntryId,
                isWide,
                allowDirectCardDrag,
                draggedEntryId,
                dragController,
                onMoveUp,
                onMoveDown,
                onToggleTie,
                onExclude,
                onPlayCandidate,
                Modifier.weight(1f),
            )
        }
        if (dropZone == RankDropZone.BEFORE) {
            DropInsertionBar(modifier = Modifier.align(Alignment.TopCenter).zIndex(5f))
        }
        if (isDropTie) {
            DropTieHintBadge(
                modifier =
                    Modifier.align(Alignment.TopEnd).padding(top = 3.dp, end = 6.dp).zIndex(5f)
            )
        }
        if (dropZone == RankDropZone.AFTER) {
            DropInsertionBar(modifier = Modifier.align(Alignment.BottomCenter).zIndex(5f))
        }
    }
}

private fun Modifier.bucketChrome(
    isTiedBucket: Boolean,
    isDropTie: Boolean,
    colors: RocheColors,
): Modifier {
    val showDashed = isTiedBucket || isDropTie
    val bg =
        when {
            isDropTie -> colors.accentEcru.copy(alpha = 0.14f)
            isTiedBucket -> colors.accentEcru.copy(alpha = 0.06f)
            else -> Color.Transparent
        }
    val dashColor = if (isDropTie) colors.accentEcru else colors.accentEcru.copy(alpha = 0.55f)
    return clip(RocheShapes.Card)
        .background(bg)
        .then(
            if (showDashed) {
                Modifier.dashedRoundBorder(dashColor, RocheCornerRadius.Card)
            } else {
                Modifier
            }
        )
        .padding(
            horizontal = if (isTiedBucket) 6.dp else 0.dp,
            vertical = if (isTiedBucket) 7.dp else 0.dp,
        )
}

@Composable
private fun RankBucketCardsArea(
    bucketIndex: Int,
    startFlatIndex: Int,
    bucket: List<RankClusterCandidate>,
    totalBuckets: Int,
    canExcludeAny: Boolean,
    focusEntryId: String?,
    isWide: Boolean,
    allowDirectCardDrag: Boolean,
    draggedEntryId: String?,
    dragController: RankBoardDragController,
    onMoveUp: (String) -> Unit,
    onMoveDown: (String) -> Unit,
    onToggleTie: (String) -> Unit,
    onExclude: (String) -> Unit,
    onPlayCandidate: (RankClusterCandidate) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (isWide && bucket.size > 1) {
        SideBySideBucketCards(
            bucketIndex,
            startFlatIndex,
            bucket,
            totalBuckets,
            canExcludeAny,
            focusEntryId,
            allowDirectCardDrag,
            draggedEntryId,
            dragController,
            onMoveUp,
            onMoveDown,
            onToggleTie,
            onExclude,
            onPlayCandidate,
            modifier,
        )
    } else {
        StackedBucketCards(
            bucketIndex,
            startFlatIndex,
            bucket,
            totalBuckets,
            canExcludeAny,
            focusEntryId,
            allowDirectCardDrag,
            draggedEntryId,
            dragController,
            onMoveUp,
            onMoveDown,
            onToggleTie,
            onExclude,
            onPlayCandidate,
            modifier,
        )
    }
}

@Composable
private fun SideBySideBucketCards(
    bucketIndex: Int,
    startFlatIndex: Int,
    bucket: List<RankClusterCandidate>,
    totalBuckets: Int,
    canExcludeAny: Boolean,
    focusEntryId: String?,
    allowDirectCardDrag: Boolean,
    draggedEntryId: String?,
    dragController: RankBoardDragController,
    onMoveUp: (String) -> Unit,
    onMoveDown: (String) -> Unit,
    onToggleTie: (String) -> Unit,
    onExclude: (String) -> Unit,
    onPlayCandidate: (RankClusterCandidate) -> Unit,
    modifier: Modifier = Modifier,
) {
    val chunked = remember(bucket) { bucket.withIndex().toList().chunked(2) }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        chunked.forEach { rowPair ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rowPair.forEach { (iIdx, candidate) ->
                    key(candidate.entryId) {
                        val isFocus = candidate.entryId == focusEntryId
                        RankCandidateCard(
                            candidate,
                            bucketIndex,
                            iIdx,
                            startFlatIndex + iIdx,
                            bucket.size,
                            totalBuckets,
                            isFocus,
                            canExcludeAny && !isFocus,
                            true,
                            allowDirectCardDrag,
                            candidate.entryId == draggedEntryId,
                            dragController,
                            { onMoveUp(candidate.entryId) },
                            { onMoveDown(candidate.entryId) },
                            { onToggleTie(candidate.entryId) },
                            { onExclude(candidate.entryId) },
                            Modifier.weight(1f),
                            candidate.musicLaunchSnapshot?.let { { onPlayCandidate(candidate) } },
                        )
                    }
                }
                if (rowPair.size == 1) Spacer(modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun StackedBucketCards(
    bucketIndex: Int,
    startFlatIndex: Int,
    bucket: List<RankClusterCandidate>,
    totalBuckets: Int,
    canExcludeAny: Boolean,
    focusEntryId: String?,
    allowDirectCardDrag: Boolean,
    draggedEntryId: String?,
    dragController: RankBoardDragController,
    onMoveUp: (String) -> Unit,
    onMoveDown: (String) -> Unit,
    onToggleTie: (String) -> Unit,
    onExclude: (String) -> Unit,
    onPlayCandidate: (RankClusterCandidate) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        bucket.forEachIndexed { iIdx, candidate ->
            key(candidate.entryId) {
                val isFocus = candidate.entryId == focusEntryId
                RankCandidateCard(
                    candidate,
                    bucketIndex,
                    iIdx,
                    startFlatIndex + iIdx,
                    bucket.size,
                    totalBuckets,
                    isFocus,
                    canExcludeAny && !isFocus,
                    false,
                    allowDirectCardDrag,
                    candidate.entryId == draggedEntryId,
                    dragController,
                    { onMoveUp(candidate.entryId) },
                    { onMoveDown(candidate.entryId) },
                    { onToggleTie(candidate.entryId) },
                    { onExclude(candidate.entryId) },
                    Modifier.fillMaxWidth(),
                    candidate.musicLaunchSnapshot?.let { { onPlayCandidate(candidate) } },
                )
            }
        }
    }
}

@Composable
private fun RankBucketGutter(displayRank: Int, isTied: Boolean) {
    val colors = LocalRocheColors.current
    Column(
        modifier = Modifier.width(30.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = "#$displayRank",
            color = if (isTied) colors.accentEcru else colors.textSecondary,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.5.sp,
        )
        if (isTied) {
            Box(
                modifier =
                    Modifier.clip(RocheShapes.Pill)
                        .background(colors.accentEcru.copy(alpha = 0.14f))
                        .padding(horizontal = 5.dp, vertical = 1.dp)
            ) {
                Text(
                    text = "TIE",
                    color = colors.accentEcru,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 8.5.sp,
                )
            }
        }
    }
}

@Composable
private fun DropInsertionBar(modifier: Modifier = Modifier) {
    val colors = LocalRocheColors.current
    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(start = 38.dp)
                .height(3.dp)
                .clip(CircleShape)
                .background(colors.accentBlue)
    )
}

@Composable
private fun DropTieHintBadge(modifier: Modifier = Modifier) {
    val colors = LocalRocheColors.current
    Box(
        modifier =
            modifier
                .clip(RocheShapes.Pill)
                .background(colors.surface)
                .border(1.dp, colors.accentEcru, RocheShapes.Pill)
                .padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
        Text(
            text = "= Drop to tie",
            color = colors.accentEcru,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
        )
    }
}
