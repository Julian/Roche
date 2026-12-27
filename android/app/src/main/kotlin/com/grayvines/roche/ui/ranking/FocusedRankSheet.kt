package com.grayvines.roche.ui.ranking

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.ProvisionalFocusRank
import com.grayvines.roche.ranking.EpRankingEngine
import com.grayvines.roche.ranking.RankBoardState
import com.grayvines.roche.ranking.RankClusterCandidate
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheModalBottomSheet
import com.grayvines.roche.ui.components.TierBadgePill
import com.grayvines.roche.ui.components.dashedRoundBorder
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheCornerRadius
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import kotlinx.coroutines.flow.StateFlow

@Composable
internal fun RankSessionOverlayHost(
    sessionFlow: StateFlow<ActiveRankSessionUiState?>,
    onAction: (RankSessionAction) -> Unit,
    onPlayMusicDraw: (CollectionDrawSnapshot) -> Unit = {},
) {
    val activeSession by sessionFlow.collectAsStateWithLifecycle()
    val currentSession = activeSession
    if (currentSession != null) {
        FocusedRankBottomSheet(
            session = currentSession,
            onAction = onAction,
            onPlayMusicDraw = onPlayMusicDraw,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FocusedRankBottomSheet(
    session: ActiveRankSessionUiState,
    onAction: (RankSessionAction) -> Unit,
    onPlayMusicDraw: (CollectionDrawSnapshot) -> Unit = {},
) {
    val sheetState =
        rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        )
    val settlement = session.settlement

    RocheModalBottomSheet(
        onDismissRequest = { onAction(RankSessionAction.Close) },
        sheetState = sheetState,
        sheetGesturesEnabled = settlement != null,
        dragHandle = settlement?.let { { BottomSheetDefaults.DragHandle() } },
    ) {
        if (settlement != null) {
            RankSettlementSheetBody(
                session = session,
                settlement = settlement,
                onAction = onAction,
            )
        } else {
            ActiveClusterRankBody(
                session = session,
                onAction = onAction,
                onPlayMusicDraw = onPlayMusicDraw,
            )
        }
    }
}

private fun rankBoardStateSaver(
    candidates: List<RankClusterCandidate>
): Saver<RankBoardState, ArrayList<ArrayList<String>>> =
    Saver(
        save = { state ->
            val encoded = ArrayList<ArrayList<String>>(state.buckets.size + 2)
            encoded.add(ArrayList(state.excluded.map { it.entryId }))
            encoded.add(ArrayList(state.manuallyExcludedIds))
            for (bucket in state.buckets) {
                encoded.add(ArrayList(bucket.map { it.entryId }))
            }
            encoded
        },
        restore = { saved ->
            val byId = candidates.associateBy { it.entryId }
            if (saved.size < MIN_SAVED_BOARD_SLOTS) {
                RankBoardState.fromCandidates(candidates)
            } else {
                val excluded = saved[0].mapNotNull { byId[it] }
                val manualIds = saved[1].filterTo(HashSet()) { it in byId }
                val restoredBuckets =
                    saved
                        .drop(2)
                        .map { bucketIds -> bucketIds.mapNotNull { byId[it] } }
                        .filter { it.isNotEmpty() }
                val activeIds = restoredBuckets.flatten().map { it.entryId }.toSet()
                val excludedIds = excluded.map { it.entryId }.toSet()
                val allAccounted =
                    activeIds + excludedIds == byId.keys &&
                        (activeIds intersect excludedIds).isEmpty() &&
                        activeIds.size >= EpRankingEngine.MIN_K
                if (allAccounted) {
                    RankBoardState(
                        buckets = restoredBuckets,
                        excluded = excluded,
                        manuallyExcludedIds = manualIds intersect excludedIds,
                    )
                } else {
                    RankBoardState.fromCandidates(candidates)
                }
            }
        },
    )

@Composable
internal fun ActiveClusterRankBody(
    session: ActiveRankSessionUiState,
    onAction: (RankSessionAction) -> Unit,
    onPlayMusicDraw: (CollectionDrawSnapshot) -> Unit = {},
) {
    val (clusterKey, boardState) = rememberRankBoardState(session)
    var board by boardState
    val scrollState = rememberScrollState()
    val commitBoard: (RankBoardState) -> Unit = { next ->
        if (session.inlineNotice != null) {
            onAction(RankSessionAction.DismissInlineNotice)
        }
        applyBoardChangeWithSizeSync(session, board, next, { b -> board = b }, onAction)
    }
    val dragController = rememberRankDragController(board = board, onCommitBoard = commitBoard)
    LaunchedEffect(session.roundIndex, session.skipCount, clusterKey) {
        dragController.resetForBoard(board)
        scrollState.scrollTo(0)
    }
    LaunchedEffect(board) { dragController.pruneStaleBounds(board) }

    ActiveClusterRankScaffold(
        session = session,
        board = board,
        scrollState = scrollState,
        dragController = dragController,
        visibleNotice = session.inlineNotice,
        onDismissNotice = { onAction(RankSessionAction.DismissInlineNotice) },
        onBoardChange = { next ->
            dragController.clearActiveDrag()
            commitBoard(next)
        },
        onSelectClusterSize = { targetK ->
            dragController.clearActiveDrag()
            applyClusterSizeSelection(
                session,
                board,
                targetK,
                { board = board.resizeTo(it, session.focusEntryId) },
                onAction,
            )
        },
        onToggleTieAll = {
            dragController.clearActiveDrag()
            if (session.inlineNotice != null) {
                onAction(RankSessionAction.DismissInlineNotice)
            }
            board = board.toggleTieAll()
        },
        onPlayMusicDraw = onPlayMusicDraw,
        onAction = onAction,
    )
}

@Composable
private fun rememberRankBoardState(
    session: ActiveRankSessionUiState
): Pair<List<String>, MutableState<RankBoardState>> {
    val clusterKey =
        remember(session.roundIndex, session.skipCount, session.cluster) {
            session.cluster.map { it.entryId }
        }
    val boardSaver = remember(session.cluster) { rankBoardStateSaver(session.cluster) }
    val boardState =
        rememberSaveable(
            session.roundIndex,
            session.skipCount,
            clusterKey,
            stateSaver = boardSaver,
        ) {
            val init = RankBoardState.fromCandidates(session.cluster)
            mutableStateOf(init.resizeTo(session.targetClusterSize, session.focusEntryId))
        }
    return clusterKey to boardState
}

@Composable
private fun ActiveClusterRankScaffold(
    session: ActiveRankSessionUiState,
    board: RankBoardState,
    scrollState: ScrollState,
    dragController: RankBoardDragController,
    visibleNotice: String?,
    onDismissNotice: () -> Unit,
    onBoardChange: (RankBoardState) -> Unit,
    onSelectClusterSize: (Int) -> Unit,
    onToggleTieAll: () -> Unit,
    onPlayMusicDraw: (CollectionDrawSnapshot) -> Unit,
    onAction: (RankSessionAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    BoxWithConstraints(modifier = Modifier.fillMaxWidth().testTag("focused_rank_sheet")) {
        val isWide = maxWidth >= RANK_WIDE_BREAKPOINT
        val hPad = if (isWide) 20.dp else 16.dp
        Column(modifier = Modifier.fillMaxWidth()) {
            ClusterRankHeader(session, session.provisionalRank, hPad) {
                dispatchDonePlacingAction(session, onAction)
            }
            HorizontalDivider(color = colors.border, thickness = 1.dp)
            ClusterRankBoardScrollArea(
                session = session,
                board = board,
                scrollState = scrollState,
                dragController = dragController,
                isWide = isWide,
                horizontalPad = hPad,
                onBoardChange = onBoardChange,
                onSelectClusterSize = onSelectClusterSize,
                onPlayCandidate = { candidate ->
                    candidate.musicLaunchSnapshot?.let(onPlayMusicDraw)
                },
                modifier = Modifier.weight(1f, fill = false),
            )
            if (visibleNotice != null) {
                key(session.inlineNoticeSequence) {
                    RankInlineNoticeBanner(
                        message = visibleNotice,
                        horizontalPad = hPad,
                        onDismiss = onDismissNotice,
                    )
                }
            }
            HorizontalDivider(color = colors.border, thickness = 1.dp)
            ClusterRankFooter(
                board = board,
                canUndo = session.history.isNotEmpty(),
                horizontalPad = hPad,
                onToggleTieAll = onToggleTieAll,
                onAction = onAction,
            )
        }
    }
}

@Composable
private fun RankInlineNoticeBanner(
    message: String,
    horizontalPad: Dp,
    onDismiss: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .background(colors.accentEcru.copy(alpha = 0.10f))
                .clickable(
                    role = Role.Button,
                    onClickLabel = "Dismiss notice",
                    onClick = onDismiss,
                )
                .semantics { liveRegion = LiveRegionMode.Polite }
                .padding(horizontal = horizontalPad, vertical = 9.dp)
                .testTag("rank_inline_notice"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = message,
            color = colors.textPrimary,
            fontSize = 12.sp,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "OK",
            color = colors.accentBlue,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

@Composable
private fun ClusterRankBoardScrollArea(
    session: ActiveRankSessionUiState,
    board: RankBoardState,
    scrollState: ScrollState,
    dragController: RankBoardDragController,
    isWide: Boolean,
    horizontalPad: Dp,
    onBoardChange: (RankBoardState) -> Unit,
    onSelectClusterSize: (Int) -> Unit,
    onPlayCandidate: (RankClusterCandidate) -> Unit,
    modifier: Modifier = Modifier,
) {
    val maxSelectableK = session.maxSelectableClusterSize()
    var viewportBoundsInRoot by remember { mutableStateOf(0f to 0f) }
    val allowDirectCardDrag by
        remember(scrollState) {
            derivedStateOf {
                scrollState.maxValue == 0 || scrollState.maxValue == Int.MAX_VALUE
            }
        }
    RankBoardEdgeAutoScroller(
        scrollState = scrollState,
        viewportBoundsInRoot = { viewportBoundsInRoot },
        dragController = dragController,
    )
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .onGloballyPositioned { coords ->
                    val top = coords.positionInRoot().y
                    viewportBoundsInRoot = top to top + coords.size.height
                }
                .verticalScroll(scrollState, enabled = dragController.activeDrag == null)
                .padding(horizontal = horizontalPad, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ClusterRankHint(canExclude = board.size > EpRankingEngine.MIN_K)
        if (maxSelectableK > EpRankingEngine.MIN_K) {
            ClusterSizeSelectorRow(
                activeSize =
                    session.targetClusterSize.coerceIn(EpRankingEngine.MIN_K, maxSelectableK),
                maxSelectableK = maxSelectableK,
                board = board,
                onSelectSize = onSelectClusterSize,
            )
        }
        DraggableRankBoard(
            board = board,
            focusEntryId = session.focusEntryId,
            isWide = isWide,
            allowDirectCardDrag = allowDirectCardDrag,
            dragController = dragController,
            onBoardChange = onBoardChange,
            onPlayCandidate = onPlayCandidate,
        )
        if (board.excluded.isNotEmpty()) {
            ExcludedCandidatesTray(
                excluded = board.excluded,
                manualExcludedIds = board.manuallyExcludedIds,
                onRestore = { id -> onBoardChange(board.restore(id)) },
                onRestoreAll = { onBoardChange(board.restoreAll()) },
            )
        }
    }
}

@Composable
private fun RankBoardEdgeAutoScroller(
    scrollState: ScrollState,
    viewportBoundsInRoot: () -> Pair<Float, Float>,
    dragController: RankBoardDragController,
) {
    val isDragging = dragController.activeDrag != null
    val density = LocalDensity.current
    LaunchedEffect(isDragging, scrollState, dragController) {
        if (isDragging) {
            runEdgeAutoScrollLoop(
                scrollState = scrollState,
                viewportBoundsInRoot = viewportBoundsInRoot,
                dragController = dragController,
                edgeZonePx = with(density) { AUTO_SCROLL_EDGE_DP.dp.toPx() },
                maxSpeedPxPerSec = with(density) { AUTO_SCROLL_MAX_DP_PER_SEC.dp.toPx() },
            )
        }
    }
}

private suspend fun runEdgeAutoScrollLoop(
    scrollState: ScrollState,
    viewportBoundsInRoot: () -> Pair<Float, Float>,
    dragController: RankBoardDragController,
    edgeZonePx: Float,
    maxSpeedPxPerSec: Float,
) {
    var lastFrameNanos = 0L
    while (dragController.activeDrag != null) {
        val frameNanos = withFrameNanos { it }
        val dtSec = computeAutoScrollDeltaSec(lastFrameNanos, frameNanos)
        lastFrameNanos = frameNanos
        val drag = dragController.activeDrag ?: break
        val (vpTop, vpBottom) = viewportBoundsInRoot()
        val speed =
            computeEdgeAutoScrollVelocity(
                cardCenterY = drag.currentCenterY,
                viewportTop = vpTop,
                viewportBottom = vpBottom,
                edgeZonePx = edgeZonePx,
                maxSpeedPxPerSec = maxSpeedPxPerSec,
            )
        if (speed != 0f && dtSec > 0f && scrollState.maxValue in 1 until Int.MAX_VALUE) {
            val consumed = scrollState.scrollBy(speed * dtSec)
            if (consumed != 0f) {
                dragController.onAutoScrolled(consumed)
            }
        }
    }
}

private fun computeAutoScrollDeltaSec(lastFrameNanos: Long, frameNanos: Long): Float =
    if (lastFrameNanos == 0L) {
        0f
    } else {
        ((frameNanos - lastFrameNanos) / NANOS_PER_SECOND).coerceIn(0f, MAX_AUTO_SCROLL_DT_SEC)
    }

private fun applyBoardChangeWithSizeSync(
    session: ActiveRankSessionUiState,
    previous: RankBoardState,
    next: RankBoardState,
    onSetBoard: (RankBoardState) -> Unit,
    onAction: (RankSessionAction) -> Unit,
) {
    val grewAboveTarget = next.size > previous.size && next.size > session.targetClusterSize
    onSetBoard(next)
    if (grewAboveTarget) {
        onAction(
            RankSessionAction.SetClusterSize(
                clusterSize = next.size.coerceAtMost(session.maxSelectableClusterSize()),
                reloadCluster = false,
            )
        )
    }
}

private fun dispatchDonePlacingAction(
    session: ActiveRankSessionUiState,
    onAction: (RankSessionAction) -> Unit,
) {
    if (session.focusEntryId != null && session.roundIndex > 0) {
        onAction(RankSessionAction.FinishEarly)
    } else {
        onAction(RankSessionAction.Close)
    }
}

private fun applyClusterSizeSelection(
    session: ActiveRankSessionUiState,
    board: RankBoardState,
    targetK: Int,
    onResizeInPlace: (Int) -> Unit,
    onAction: (RankSessionAction) -> Unit,
) {
    val maxSelectableK = session.maxSelectableClusterSize()
    val needsReload =
        targetK > board.totalCandidateCount &&
            targetK > session.loadedMaxK &&
            targetK <= maxSelectableK
    if (needsReload) {
        onAction(
            RankSessionAction.SetClusterSize(
                clusterSize = targetK,
                reloadCluster = true,
                manualExcludedIds = board.manuallyExcludedIds,
            )
        )
    } else {
        onResizeInPlace(targetK)
        onAction(RankSessionAction.SetClusterSize(targetK, reloadCluster = false))
    }
}

internal fun clusterSizeCountNote(
    comparingCount: Int,
    totalLoadedCount: Int,
    activeSize: Int,
    manualExcludedCount: Int,
): String {
    val denominator =
        maxOf(comparingCount + manualExcludedCount, minOf(activeSize, totalLoadedCount))
    return when {
        comparingCount >= totalLoadedCount -> "$comparingCount items"
        manualExcludedCount > 0 -> "$comparingCount of $denominator ($manualExcludedCount excluded)"
        else -> "$comparingCount of $totalLoadedCount shown"
    }
}

@Composable
private fun ClusterSizeSelectorRow(
    activeSize: Int,
    maxSelectableK: Int,
    board: RankBoardState,
    onSelectSize: (Int) -> Unit,
) {
    val colors = LocalRocheColors.current
    val countNote =
        clusterSizeCountNote(
            comparingCount = board.size,
            totalLoadedCount = board.totalCandidateCount,
            activeSize = activeSize,
            manualExcludedCount = board.manuallyExcludedIds.size,
        )
    FlowRow(
        modifier = Modifier.fillMaxWidth().testTag("rank_size_selector"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(0.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "COMPARE",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                letterSpacing = 0.7.sp,
                modifier = Modifier.padding(end = 4.dp),
            )
            for (k in EpRankingEngine.MIN_K..maxSelectableK) {
                ClusterSizeOptionPill(
                    sizeOption = k,
                    isActive = k == activeSize,
                    onClick = { onSelectSize(k) },
                )
            }
        }
        Text(
            text = countNote,
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ClusterSizeOptionPill(
    sizeOption: Int,
    isActive: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Control
    val bg = if (isActive) colors.accentBlue.copy(alpha = 0.16f) else colors.background
    val borderColor = if (isActive) colors.accentBlue else colors.border
    val fg = if (isActive) colors.accentBlue else colors.textSecondary
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.minimumInteractiveComponentSize()
                .clip(shape)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    selected = isActive
                    contentDescription = "Compare $sizeOption items"
                }
                .testTag("rank_size_$sizeOption"),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.size(width = 34.dp, height = 28.dp)
                    .clip(shape)
                    .background(bg)
                    .border(1.dp, borderColor, shape),
        ) {
            Text(
                text = sizeOption.toString(),
                color = fg,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

@Composable
private fun ExcludedCandidatesTray(
    excluded: List<RankClusterCandidate>,
    manualExcludedIds: Set<String>,
    onRestore: (String) -> Unit,
    onRestoreAll: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Card
    val manualCount = excluded.count { it.entryId in manualExcludedIds }
    val headingText =
        when {
            manualCount == 0 -> "SET ASIDE AT THIS SIZE (${excluded.size})"
            manualCount == excluded.size -> "EXCLUDED FROM COMPARISON (${excluded.size})"
            else -> "LEFT OUT OF COMPARISON (${excluded.size})"
        }
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .clip(shape)
                .background(colors.background)
                .dashedRoundBorder(colors.border, RocheCornerRadius.Card)
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .testTag("rank_excluded_tray"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ExcludedTrayHeader(
            headingText = headingText,
            showRestoreAll = excluded.size > 1,
            onRestoreAll = onRestoreAll,
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            for (candidate in excluded) {
                ExcludedCandidateChip(
                    candidate = candidate,
                    isManualExcluded = candidate.entryId in manualExcludedIds,
                    onClick = { onRestore(candidate.entryId) },
                )
            }
        }
    }
}

@Composable
private fun ExcludedTrayHeader(
    headingText: String,
    showRestoreAll: Boolean,
    onRestoreAll: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = headingText,
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            letterSpacing = 0.7.sp,
        )
        if (showRestoreAll) {
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                    Modifier.minimumInteractiveComponentSize()
                        .clip(RocheShapes.Small)
                        .clickable(onClick = onRestoreAll)
                        .semantics { role = Role.Button }
                        .testTag("rank_restore_all_btn"),
            ) {
                Text(
                    text = "Restore all",
                    color = colors.accentBlue,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun ExcludedCandidateChip(
    candidate: RankClusterCandidate,
    isManualExcluded: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val chipShape = RocheShapes.Control
    val borderMod =
        if (isManualExcluded) {
            Modifier.dashedRoundBorder(
                colors.accentEcru.copy(alpha = 0.65f),
                RocheCornerRadius.Control,
            )
        } else {
            Modifier.border(1.dp, colors.border, chipShape)
        }
    val deArrow = rememberDeArrowUi(candidate.url, candidate.title, null)
    val cleanTitle =
        remember(deArrow.displayTitle) { stripInlineMathDelimiters(deArrow.displayTitle) }
    val formattedTitle =
        remember(deArrow.displayTitle) { formatInlineMathAnnotated(deArrow.displayTitle) }
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.minimumInteractiveComponentSize()
                .clip(chipShape)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    contentDescription = "Restore $cleanTitle"
                }
                .testTag("rank_restore_${candidate.entryId}"),
    ) {
        Row(
            modifier =
                Modifier.clip(chipShape)
                    .background(colors.surface)
                    .then(borderMod)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "+",
                color = colors.accentBlue,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.clearAndSetSemantics {},
            )
            Text(
                text = formattedTitle,
                color = colors.textPrimary,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

internal fun rankHeaderActionLabel(session: ActiveRankSessionUiState): String =
    if (session.focusEntryId != null && session.roundIndex > 0) "Stop Placing" else "Done"

internal fun rankRoundKickerLabel(session: ActiveRankSessionUiState): String =
    "Round ${session.roundIndex + 1}"

internal fun provisionalRankSummaryText(provisional: ProvisionalFocusRank): String =
    if (provisional.comparedCount < provisional.totalCount) {
        "~#${provisional.rank} of ${provisional.comparedCount} ranked"
    } else {
        "~#${provisional.rank} of ${provisional.totalCount}"
    }

internal fun provisionalRankAccessibilityText(provisional: ProvisionalFocusRank): String {
    val scopePart =
        if (provisional.comparedCount < provisional.totalCount) {
            "${provisional.comparedCount} ranked"
        } else {
            "${provisional.totalCount}"
        }
    val tierPart = provisional.tier?.let { ", Tier $it" }.orEmpty()
    return "Provisional rank about ${provisional.rank} of $scopePart$tierPart"
}

@Composable
private fun ClusterRankHeader(
    session: ActiveRankSessionUiState,
    provisionalRank: ProvisionalFocusRank?,
    horizontalPad: Dp,
    onDonePlacing: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val heading =
        if (session.scopeCollectionId != null) {
            "Order next up to later"
        } else {
            "Order best to worst"
        }
    val doneLabel = rankHeaderActionLabel(session)
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .padding(start = horizontalPad, end = horizontalPad, top = 16.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ClusterRankKickerRow(session = session)
            Text(
                text = heading,
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 20.sp,
                fontWeight = FontWeight.Normal,
            )
            if (provisionalRank != null) {
                ProvisionalRankBadgeRow(provisional = provisionalRank)
            }
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.minimumInteractiveComponentSize()
                    .clip(RocheShapes.Control)
                    .clickable(onClick = onDonePlacing)
                    .semantics { role = Role.Button }
                    .padding(horizontal = 8.dp, vertical = 6.dp)
                    .testTag("rank_done_placing_btn"),
        ) {
            Text(
                text = doneLabel,
                color =
                    if (session.focusEntryId != null && session.roundIndex > 0) {
                        colors.accentBlue
                    } else {
                        colors.textSecondary
                    },
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

@Composable
private fun ProvisionalRankBadgeRow(provisional: ProvisionalFocusRank) {
    val colors = LocalRocheColors.current
    val accessibilityLabel = remember(provisional) { provisionalRankAccessibilityText(provisional) }
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier =
            Modifier.semantics(mergeDescendants = true) { contentDescription = accessibilityLabel }
                .testTag("rank_provisional_badge"),
    ) {
        Text(
            text = provisionalRankSummaryText(provisional),
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
        )
        if (provisional.tier != null) {
            TierBadgePill(tier = provisional.tier)
        }
    }
}

@Composable
private fun ClusterRankKickerRow(session: ActiveRankSessionUiState) {
    val colors = LocalRocheColors.current
    val cleanTitle =
        remember(session.collectionTitle) { stripInlineMathDelimiters(session.collectionTitle) }
    val kicker =
        if (session.scopeCollectionId != null) {
            "PRIORITIZE · ${cleanTitle.uppercase()}"
        } else {
            cleanTitle.uppercase()
        }
    val roundLabel = rankRoundKickerLabel(session)
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = kicker,
            color = colors.accentVerdigris,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            letterSpacing = 0.8.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Box(
            modifier =
                Modifier.clip(RocheShapes.Pill)
                    .background(colors.background.copy(alpha = 0.6f))
                    .border(1.dp, colors.border.copy(alpha = 0.65f), RocheShapes.Pill)
                    .padding(horizontal = 7.dp, vertical = 2.dp)
        ) {
            Text(
                text = roundLabel,
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
            )
        }
    }
}

@Composable
private fun ClusterRankHint(canExclude: Boolean) {
    val colors = LocalRocheColors.current
    val hintText =
        if (canExclude) {
            "Drag cards to reorder — drop onto another card to tie, or tap × to exclude."
        } else {
            "Drag cards to reorder — drop onto another card to tie."
        }
    Text(
        text = hintText,
        color = colors.textMuted,
        fontSize = 12.5.sp,
    )
}

@Composable
private fun ClusterRankFooter(
    board: RankBoardState,
    canUndo: Boolean,
    horizontalPad: Dp,
    onToggleTieAll: () -> Unit,
    onAction: (RankSessionAction) -> Unit,
) {
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .padding(start = horizontalPad, end = horizontalPad, top = 12.dp, bottom = 18.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RankTieAllButton(active = board.isAllTied, onClick = onToggleTieAll)
            if (canUndo) {
                HeaderActionButton(
                    label = "Undo",
                    horizontalPadding = 10.dp,
                    onClick = { onAction(RankSessionAction.UndoLastRound) },
                    modifier = Modifier.testTag("rank_undo_btn"),
                )
            }
            HeaderActionButton(
                label = "Skip",
                horizontalPadding = 10.dp,
                onClick = {
                    onAction(
                        RankSessionAction.SkipCluster(
                            activeEntryIds = board.rows().map { it.candidate.entryId },
                            manualExcludedIds = board.manuallyExcludedIds,
                        )
                    )
                },
                modifier = Modifier.testTag("rank_skip_btn"),
            )
        }
        HeaderActionButton(
            label = "Submit",
            style = RocheButtonStyle.PRIMARY,
            horizontalPadding = 14.dp,
            onClick = {
                onAction(
                    RankSessionAction.SubmitCluster(
                        ordering = board.toOrderingGroups(),
                        excludedEntryIds = board.manuallyExcludedIds,
                    )
                )
            },
            modifier = Modifier.testTag("rank_submit_btn"),
        )
    }
}

@Composable
private fun RankTieAllButton(active: Boolean, onClick: () -> Unit) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Control
    val bg = if (active) colors.accentEcru.copy(alpha = 0.16f) else Color.Transparent
    val border = if (active) colors.accentEcru.copy(alpha = 0.65f) else colors.border
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.minimumInteractiveComponentSize()
                .clip(shape)
                .clickable(role = Role.Button, onClick = onClick)
                .semantics {
                    selected = active
                    contentDescription = if (active) "Untie all items" else "Tie all items"
                    stateDescription = if (active) "Active" else "Off"
                }
                .testTag("rank_tie_all_btn"),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.heightIn(min = 36.dp)
                    .clip(shape)
                    .background(bg)
                    .border(1.dp, border, shape)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
        ) {
            Text(
                text = "= Tie",
                color = if (active) colors.accentEcru else colors.textSecondary,
                fontSize = 12.sp,
                maxLines = 1,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

private const val MIN_SAVED_BOARD_SLOTS = 3
private val RANK_WIDE_BREAKPOINT = 600.dp
private const val AUTO_SCROLL_EDGE_DP = 52f
private const val AUTO_SCROLL_MAX_DP_PER_SEC = 360f
private const val MAX_AUTO_SCROLL_DT_SEC = 0.05f
private const val NANOS_PER_SECOND = 1_000_000_000f
