package com.grayvines.roche.ui.ranking

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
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
    density: RankCardDensity = RankCardDensity.STACK,
    enrichingEntryIds: Set<String> = emptySet(),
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
            density = density,
            enrichingEntryIds = enrichingEntryIds,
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
                density = density,
            )
        }
    }
}

private fun resolveBucketGap(density: RankCardDensity, hasDuelSwapSlot: Boolean) =
    when (density) {
        RankCardDensity.HERO_DUEL -> if (hasDuelSwapSlot) 6.dp else 14.dp
        RankCardDensity.SHOWCASE -> 12.dp
        RankCardDensity.STACK -> 10.dp
    }

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun RankBucketsColumn(
    board: RankBoardState,
    focusEntryId: String?,
    isWide: Boolean,
    allowDirectCardDrag: Boolean,
    density: RankCardDensity,
    enrichingEntryIds: Set<String>,
    activeDrag: ActiveRankDragState?,
    dragController: RankBoardDragController,
    onBoardChange: (RankBoardState) -> Unit,
    onPlayCandidate: (RankClusterCandidate) -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val hasDuelSwapSlot =
        density == RankCardDensity.HERO_DUEL && board.buckets.size == 2 && board.size == 2
    val swapDividerAlpha by
        animateFloatAsState(
            targetValue = if (activeDrag == null) 1f else 0f,
            animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
            label = "rank_duel_swap_alpha",
        )
    val isHeroDuel = density == RankCardDensity.HERO_DUEL && board.size == EpRankingEngine.MIN_K
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(resolveBucketGap(density, hasDuelSwapSlot)),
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
                hidePerCardTie = board.size == EpRankingEngine.MIN_K,
                focusEntryId = focusEntryId,
                isWide = isWide,
                allowDirectCardDrag = allowDirectCardDrag,
                density = density,
                enrichingEntryIds = enrichingEntryIds,
                draggedEntryId = activeDrag?.candidate?.entryId,
                dropZone = activeDrag?.dropTarget?.takeIf { it.bucketIndex == bIdx }?.zone,
                dragController = dragController,
                onMoveUp = { id -> onBoardChange(board.moveUp(id)) },
                onMoveDown = { id -> onBoardChange(board.moveDown(id)) },
                onToggleTie = { id -> onBoardChange(board.toggleTieWithAbove(id)) },
                onExclude = { id -> onBoardChange(board.exclude(id, focusEntryId)) },
                onTapPromote =
                    buildHeroDuelTapHandler(isHeroDuel, board, bIdx) { next ->
                        haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                        onBoardChange(next)
                    },
                onPlayCandidate = onPlayCandidate,
            )
            if (hasDuelSwapSlot && bIdx == 0) {
                RankHeroDuelSwapSlot(
                    board = board,
                    enabled = activeDrag == null,
                    alphaProvider = { swapDividerAlpha },
                    onBoardChange = onBoardChange,
                )
            }
        }
    }
}

@Composable
private fun RankHeroDuelSwapSlot(
    board: RankBoardState,
    enabled: Boolean,
    alphaProvider: () -> Float,
    onBoardChange: (RankBoardState) -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val secondId = board.buckets[1].first().entryId
    RankDuelSwapDivider(
        enabled = enabled,
        alphaProvider = alphaProvider,
        onSwap = {
            haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
            onBoardChange(board.moveUp(secondId))
        },
    )
}

private fun buildHeroDuelTapHandler(
    isHeroDuel: Boolean,
    board: RankBoardState,
    bucketIndex: Int,
    onCommit: (RankBoardState) -> Unit,
): ((String, Int) -> Unit)? =
    if (!isHeroDuel || board.buckets.size == 2 && bucketIndex == 0) {
        null
    } else {
        { id, itemIdx ->
            val nextBoard = resolveHeroDuelTapBoard(board, bucketIndex, itemIdx, id)
            if (nextBoard != null) {
                onCommit(nextBoard)
            }
        }
    }

private fun resolveHeroDuelTapBoard(
    board: RankBoardState,
    bucketIndex: Int,
    itemIndexInBucket: Int,
    entryId: String,
): RankBoardState? =
    when {
        board.buckets.size == 2 && bucketIndex == 1 -> board.moveUp(entryId)
        board.buckets.size == 1 && board.buckets[0].size == 2 ->
            if (itemIndexInBucket == 1) {
                board.moveUp(entryId)
            } else {
                board.toggleTieWithAbove(board.buckets[0][1].entryId)
            }
        else -> null
    }

@Composable
private fun RankDuelSwapDivider(
    enabled: Boolean,
    alphaProvider: () -> Float,
    onSwap: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Pill
    Row(
        modifier =
            Modifier.fillMaxWidth().padding(start = 42.dp).graphicsLayer {
                alpha = alphaProvider()
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        HorizontalDivider(
            color = colors.border.copy(alpha = 0.7f),
            thickness = 1.dp,
            modifier = Modifier.weight(1f),
        )
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.minimumInteractiveComponentSize()
                    .clip(shape)
                    .clickable(enabled = enabled, role = Role.Button, onClick = onSwap)
                    .semantics { contentDescription = "Swap pair order" }
                    .testTag("rank_swap_pair_btn"),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier =
                    Modifier.clip(shape)
                        .background(colors.surface)
                        .border(1.dp, colors.border, shape)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(
                    text = "⇅",
                    color = colors.accentBlue,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.clearAndSetSemantics {},
                )
                Text(
                    text = "SWAP",
                    color = colors.textSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.8.sp,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
        }
        HorizontalDivider(
            color = colors.border.copy(alpha = 0.7f),
            thickness = 1.dp,
            modifier = Modifier.weight(1f),
        )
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
    hidePerCardTie: Boolean,
    focusEntryId: String?,
    isWide: Boolean,
    allowDirectCardDrag: Boolean,
    density: RankCardDensity,
    enrichingEntryIds: Set<String>,
    draggedEntryId: String?,
    dropZone: RankDropZone?,
    dragController: RankBoardDragController,
    onMoveUp: (String) -> Unit,
    onMoveDown: (String) -> Unit,
    onToggleTie: (String) -> Unit,
    onExclude: (String) -> Unit,
    onTapPromote: ((String, Int) -> Unit)?,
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
            RankBucketGutter(
                displayRank = displayRank,
                isTied = showDashed,
                isLeader = bucketIndex == 0 && !showDashed,
            )
            RankBucketCardsArea(
                bucketIndex = bucketIndex,
                startFlatIndex = startFlatIndex,
                bucket = bucket,
                totalBuckets = totalBuckets,
                canExcludeAny = canExcludeAny,
                hidePerCardTie = hidePerCardTie,
                focusEntryId = focusEntryId,
                isWide = isWide,
                allowDirectCardDrag = allowDirectCardDrag,
                density = density,
                enrichingEntryIds = enrichingEntryIds,
                draggedEntryId = draggedEntryId,
                dragController = dragController,
                onMoveUp = onMoveUp,
                onMoveDown = onMoveDown,
                onToggleTie = onToggleTie,
                onExclude = onExclude,
                onTapPromote = onTapPromote,
                onPlayCandidate = onPlayCandidate,
                modifier = Modifier.weight(1f),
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
            isDropTie -> colors.accentEcru.copy(alpha = 0.16f)
            isTiedBucket -> colors.accentEcru.copy(alpha = if (colors.isDark) 0.09f else 0.08f)
            else -> Color.Transparent
        }
    val dashColor = if (isDropTie) colors.accentEcru else colors.accentEcru.copy(alpha = 0.6f)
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
            horizontal = if (isTiedBucket) 8.dp else 0.dp,
            vertical = if (isTiedBucket) 8.dp else 0.dp,
        )
}

@Composable
private fun RankBucketCardsArea(
    bucketIndex: Int,
    startFlatIndex: Int,
    bucket: List<RankClusterCandidate>,
    totalBuckets: Int,
    canExcludeAny: Boolean,
    hidePerCardTie: Boolean,
    focusEntryId: String?,
    isWide: Boolean,
    allowDirectCardDrag: Boolean,
    density: RankCardDensity,
    enrichingEntryIds: Set<String>,
    draggedEntryId: String?,
    dragController: RankBoardDragController,
    onMoveUp: (String) -> Unit,
    onMoveDown: (String) -> Unit,
    onToggleTie: (String) -> Unit,
    onExclude: (String) -> Unit,
    onTapPromote: ((String, Int) -> Unit)?,
    onPlayCandidate: (RankClusterCandidate) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (isWide && bucket.size > 1) {
        SideBySideBucketCards(
            bucketIndex = bucketIndex,
            startFlatIndex = startFlatIndex,
            bucket = bucket,
            totalBuckets = totalBuckets,
            canExcludeAny = canExcludeAny,
            hidePerCardTie = hidePerCardTie,
            focusEntryId = focusEntryId,
            allowDirectCardDrag = allowDirectCardDrag,
            density = density,
            enrichingEntryIds = enrichingEntryIds,
            draggedEntryId = draggedEntryId,
            dragController = dragController,
            onMoveUp = onMoveUp,
            onMoveDown = onMoveDown,
            onToggleTie = onToggleTie,
            onExclude = onExclude,
            onTapPromote = onTapPromote,
            onPlayCandidate = onPlayCandidate,
            modifier = modifier,
        )
    } else {
        StackedBucketCards(
            bucketIndex = bucketIndex,
            startFlatIndex = startFlatIndex,
            bucket = bucket,
            totalBuckets = totalBuckets,
            canExcludeAny = canExcludeAny,
            hidePerCardTie = hidePerCardTie,
            focusEntryId = focusEntryId,
            allowDirectCardDrag = allowDirectCardDrag,
            density = density,
            enrichingEntryIds = enrichingEntryIds,
            draggedEntryId = draggedEntryId,
            dragController = dragController,
            onMoveUp = onMoveUp,
            onMoveDown = onMoveDown,
            onToggleTie = onToggleTie,
            onExclude = onExclude,
            onTapPromote = onTapPromote,
            onPlayCandidate = onPlayCandidate,
            modifier = modifier,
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
    hidePerCardTie: Boolean,
    focusEntryId: String?,
    allowDirectCardDrag: Boolean,
    density: RankCardDensity,
    enrichingEntryIds: Set<String>,
    draggedEntryId: String?,
    dragController: RankBoardDragController,
    onMoveUp: (String) -> Unit,
    onMoveDown: (String) -> Unit,
    onToggleTie: (String) -> Unit,
    onExclude: (String) -> Unit,
    onTapPromote: ((String, Int) -> Unit)?,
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
                            candidate = candidate,
                            bucketIndex = bucketIndex,
                            itemIndexInBucket = iIdx,
                            flatIndex = startFlatIndex + iIdx,
                            bucketSize = bucket.size,
                            totalBuckets = totalBuckets,
                            isFocused = isFocus,
                            canExclude = canExcludeAny && !isFocus,
                            hidePerCardTie = hidePerCardTie,
                            isCompactTied = true,
                            allowDirectCardDrag = allowDirectCardDrag,
                            isDraggingSource = candidate.entryId == draggedEntryId,
                            dragController = dragController,
                            onMoveUp = { onMoveUp(candidate.entryId) },
                            onMoveDown = { onMoveDown(candidate.entryId) },
                            onToggleTie = { onToggleTie(candidate.entryId) },
                            onExclude = { onExclude(candidate.entryId) },
                            onTapPromote =
                                onTapPromote?.let { promote ->
                                    { promote(candidate.entryId, iIdx) }
                                },
                            modifier = Modifier.weight(1f),
                            density = density,
                            preferArtworkPlayTarget = density == RankCardDensity.HERO_DUEL,
                            isEnriching = candidate.entryId in enrichingEntryIds,
                            onPlayMusic =
                                candidate.musicLaunchSnapshot?.let {
                                    { onPlayCandidate(candidate) }
                                },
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
    hidePerCardTie: Boolean,
    focusEntryId: String?,
    allowDirectCardDrag: Boolean,
    density: RankCardDensity,
    enrichingEntryIds: Set<String>,
    draggedEntryId: String?,
    dragController: RankBoardDragController,
    onMoveUp: (String) -> Unit,
    onMoveDown: (String) -> Unit,
    onToggleTie: (String) -> Unit,
    onExclude: (String) -> Unit,
    onTapPromote: ((String, Int) -> Unit)?,
    onPlayCandidate: (RankClusterCandidate) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        bucket.forEachIndexed { iIdx, candidate ->
            key(candidate.entryId) {
                val isFocus = candidate.entryId == focusEntryId
                RankCandidateCard(
                    candidate = candidate,
                    bucketIndex = bucketIndex,
                    itemIndexInBucket = iIdx,
                    flatIndex = startFlatIndex + iIdx,
                    bucketSize = bucket.size,
                    totalBuckets = totalBuckets,
                    isFocused = isFocus,
                    canExclude = canExcludeAny && !isFocus,
                    hidePerCardTie = hidePerCardTie,
                    isCompactTied = false,
                    allowDirectCardDrag = allowDirectCardDrag,
                    isDraggingSource = candidate.entryId == draggedEntryId,
                    dragController = dragController,
                    onMoveUp = { onMoveUp(candidate.entryId) },
                    onMoveDown = { onMoveDown(candidate.entryId) },
                    onToggleTie = { onToggleTie(candidate.entryId) },
                    onExclude = { onExclude(candidate.entryId) },
                    onTapPromote =
                        onTapPromote?.let { promote -> { promote(candidate.entryId, iIdx) } },
                    modifier = Modifier.fillMaxWidth(),
                    density = density,
                    preferArtworkPlayTarget = density == RankCardDensity.HERO_DUEL,
                    isEnriching = candidate.entryId in enrichingEntryIds,
                    onPlayMusic =
                        candidate.musicLaunchSnapshot?.let { { onPlayCandidate(candidate) } },
                )
            }
        }
    }
}

private data class RankGutterStyle(val bg: Color, val border: Color, val label: Color)

private fun resolveRankGutterStyle(
    colors: RocheColors,
    isTied: Boolean,
    isLeader: Boolean,
): RankGutterStyle =
    when {
        isTied ->
            RankGutterStyle(
                bg = colors.accentEcru.copy(alpha = 0.16f),
                border = colors.accentEcru.copy(alpha = 0.55f),
                label = colors.accentEcru,
            )
        isLeader ->
            RankGutterStyle(
                bg = colors.accentVerdigris.copy(alpha = 0.16f),
                border = colors.accentVerdigris.copy(alpha = 0.55f),
                label = colors.accentVerdigris,
            )
        else ->
            RankGutterStyle(
                bg = colors.surface,
                border = colors.border,
                label = colors.textSecondary,
            )
    }

@Composable
private fun RankBucketGutter(displayRank: Int, isTied: Boolean, isLeader: Boolean) {
    val colors = LocalRocheColors.current
    val style = resolveRankGutterStyle(colors, isTied, isLeader)
    Column(
        modifier = Modifier.widthIn(min = 34.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.clip(RocheShapes.Small)
                    .background(style.bg)
                    .border(1.dp, style.border, RocheShapes.Small)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
        ) {
            Text(
                text = "#$displayRank",
                color = style.label,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                fontWeight = if (isLeader || isTied) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
            )
        }
        if (isTied) {
            Box(
                modifier =
                    Modifier.clip(RocheShapes.Pill)
                        .background(colors.accentEcru.copy(alpha = 0.16f))
                        .padding(horizontal = 5.dp, vertical = 1.dp)
            ) {
                Text(
                    text = "TIE",
                    color = colors.accentEcru,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 8.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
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
                .padding(start = 42.dp)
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
