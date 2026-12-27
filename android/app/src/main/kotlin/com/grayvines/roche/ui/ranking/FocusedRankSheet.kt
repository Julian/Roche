package com.grayvines.roche.ui.ranking

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.RankSettlementSummary
import com.grayvines.roche.ranking.EpRankingEngine
import com.grayvines.roche.ranking.RankBoardState
import com.grayvines.roche.ranking.RankClusterCandidate
import com.grayvines.roche.ui.components.RocheVerticalRevealVisibility
import com.grayvines.roche.ui.components.rememberLastNonNull
import kotlinx.coroutines.flow.StateFlow

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun RankSessionOverlayHost(
    sessionFlow: StateFlow<ActiveRankSessionUiState?>,
    onAction: (RankSessionAction) -> Unit,
    onPlayMusicDraw: (CollectionDrawSnapshot) -> Unit = {},
) {
    val activeSession by sessionFlow.collectAsStateWithLifecycle()
    val retainedSession = rememberLastNonNull(activeSession)
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(
        visible = activeSession != null,
        enter =
            fadeIn(animationSpec = motion.defaultEffectsSpec()) +
                slideInVertically(
                    animationSpec = motion.defaultSpatialSpec(),
                    initialOffsetY = { it / 16 },
                ),
        exit =
            fadeOut(animationSpec = motion.fastEffectsSpec()) +
                slideOutVertically(
                    animationSpec = motion.fastSpatialSpec(),
                    targetOffsetY = { it / 20 },
                ),
        modifier = Modifier.fillMaxSize(),
    ) {
        val currentSession = activeSession ?: retainedSession
        if (currentSession != null) {
            FocusedRankScreen(
                session = currentSession,
                onAction = onAction,
                onPlayMusicDraw = onPlayMusicDraw,
                isInteractive = activeSession != null,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun FocusedRankScreen(
    session: ActiveRankSessionUiState,
    onAction: (RankSessionAction) -> Unit,
    onPlayMusicDraw: (CollectionDrawSnapshot) -> Unit = {},
    isInteractive: Boolean = true,
) {
    val guardedAction: (RankSessionAction) -> Unit = { action ->
        if (isInteractive) onAction(action)
    }
    BackHandler(enabled = isInteractive) { handleRankScreenBack(session, guardedAction) }
    RankStudioBackdrop(
        isPriorityScope = session.scopeCollectionId != null,
        modifier = Modifier.fillMaxSize().rankStudioOverlayIsolation(),
    ) {
        RankStudioPhaseContent(
            session = session,
            isInteractive = isInteractive,
            onAction = guardedAction,
            onPlayMusicDraw = onPlayMusicDraw,
        )
    }
}

private fun handleRankScreenBack(
    session: ActiveRankSessionUiState,
    onAction: (RankSessionAction) -> Unit,
) {
    if (session.settlement != null) {
        onAction(RankSessionAction.Close)
    } else {
        dispatchDonePlacingAction(session, onAction)
    }
}

private fun Modifier.rankStudioOverlayIsolation(): Modifier = semantics {
    isTraversalGroup = true
}
    .pointerInput(Unit) {}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun RankStudioPhaseContent(
    session: ActiveRankSessionUiState,
    isInteractive: Boolean,
    onAction: (RankSessionAction) -> Unit,
    onPlayMusicDraw: (CollectionDrawSnapshot) -> Unit,
) {
    val motion = MaterialTheme.motionScheme
    val retainedActive = rememberLastNonNull(session.takeIf { it.settlement == null })
    val retainedSettlement = rememberLastNonNull(session.settlement)
    AnimatedContent(
        targetState = session.settlement != null,
        transitionSpec = {
            fadeIn(animationSpec = motion.defaultEffectsSpec()) togetherWith
                fadeOut(animationSpec = motion.fastEffectsSpec())
        },
        label = "rank_studio_phase",
    ) { isSettled ->
        if (isSettled) {
            RankSettledPhaseSlot(
                session = session,
                retainedSettlement = retainedSettlement,
                isInteractive = isInteractive,
                onAction = onAction,
            )
        } else {
            RankActivePhaseSlot(
                session = session,
                retainedActive = retainedActive,
                isInteractive = isInteractive,
                onAction = onAction,
                onPlayMusicDraw = onPlayMusicDraw,
            )
        }
    }
}

@Composable
private fun RankSettledPhaseSlot(
    session: ActiveRankSessionUiState,
    retainedSettlement: RankSettlementSummary?,
    isInteractive: Boolean,
    onAction: (RankSessionAction) -> Unit,
) {
    val settlement = session.settlement ?: retainedSettlement ?: return
    val enabled = isInteractive && session.settlement != null
    RankSettlementSheetBody(
        session = session,
        settlement = settlement,
        onAction = { action -> if (enabled) onAction(action) },
    )
}

@Composable
private fun RankActivePhaseSlot(
    session: ActiveRankSessionUiState,
    retainedActive: ActiveRankSessionUiState?,
    isInteractive: Boolean,
    onAction: (RankSessionAction) -> Unit,
    onPlayMusicDraw: (CollectionDrawSnapshot) -> Unit,
) {
    val boardSession = if (session.settlement == null) session else retainedActive ?: session
    val enabled = isInteractive && session.settlement == null
    ActiveClusterRankBody(
        session = boardSession,
        onAction = { action -> if (enabled) onAction(action) },
        onPlayMusicDraw = { snap -> if (enabled) onPlayMusicDraw(snap) },
        applySystemBarInsets = true,
    )
}

@Composable
internal fun FocusedRankBottomSheet(
    session: ActiveRankSessionUiState,
    onAction: (RankSessionAction) -> Unit,
    onPlayMusicDraw: (CollectionDrawSnapshot) -> Unit = {},
) {
    FocusedRankScreen(
        session = session,
        onAction = onAction,
        onPlayMusicDraw = onPlayMusicDraw,
    )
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
    applySystemBarInsets: Boolean = false,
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
    val isDragging = dragController.activeDrag != null
    LaunchedEffect(session.roundIndex, session.skipCount, clusterKey) {
        dragController.resetForBoard(board)
        scrollState.scrollTo(0)
    }
    // Defer metadata refreshes until any active drag finishes so card heights never shift mid-drag.
    LaunchedEffect(session.cluster, isDragging) {
        if (!isDragging) {
            board = board.refreshCandidates(session.cluster)
        }
    }
    LaunchedEffect(board) { dragController.pruneStaleBounds(board) }

    ActiveClusterRankScaffold(
        session = session,
        clusterKey = clusterKey,
        board = board,
        scrollState = scrollState,
        dragController = dragController,
        visibleNotice = session.inlineNotice,
        applySystemBarInsets = applySystemBarInsets,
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
    clusterKey: List<String>,
    board: RankBoardState,
    scrollState: ScrollState,
    dragController: RankBoardDragController,
    visibleNotice: String?,
    applySystemBarInsets: Boolean,
    onDismissNotice: () -> Unit,
    onBoardChange: (RankBoardState) -> Unit,
    onSelectClusterSize: (Int) -> Unit,
    onToggleTieAll: () -> Unit,
    onPlayMusicDraw: (CollectionDrawSnapshot) -> Unit,
    onAction: (RankSessionAction) -> Unit,
) {
    val retainedNotice = rememberLastNonNull(visibleNotice)
    BoxWithConstraints(modifier = Modifier.fillMaxSize().testTag("focused_rank_sheet")) {
        val isWide = maxWidth >= RANK_WIDE_BREAKPOINT
        val compactHeight = maxHeight < COMPACT_VIEWPORT_HEIGHT
        val hPad = if (isWide) 24.dp else 16.dp
        Column(modifier = Modifier.fillMaxSize()) {
            RankStudioHeader(
                session = session,
                provisionalRank = session.provisionalRank,
                horizontalPad = hPad,
                compactHeader = compactHeight,
                applyStatusBarInset = applySystemBarInsets,
                onDonePlacing = { dispatchDonePlacingAction(session, onAction) },
            )
            ClusterRankBoardScrollArea(
                session = session,
                clusterKey = clusterKey,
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
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
            RocheVerticalRevealVisibility(
                visible = visibleNotice != null,
                edge = Alignment.Bottom,
            ) {
                val message = visibleNotice ?: retainedNotice
                if (message != null) {
                    key(session.inlineNoticeSequence) {
                        RankInlineNoticeBanner(
                            message = message,
                            horizontalPad = hPad,
                            onDismiss = onDismissNotice,
                        )
                    }
                }
            }
            RankStudioBottomDock(
                board = board,
                canUndo = session.history.isNotEmpty(),
                isSubmitting = session.isSubmitting,
                expectedRoundIndex = session.roundIndex,
                horizontalPad = hPad,
                applyNavBarInset = applySystemBarInsets,
                onToggleTieAll = onToggleTieAll,
                onAction = onAction,
            )
        }
    }
}

private fun resolveCardDensity(boardSize: Int, stageHeight: Dp): RankCardDensity =
    when {
        boardSize == EpRankingEngine.MIN_K && stageHeight >= HERO_DUEL_MIN_STAGE_HEIGHT ->
            RankCardDensity.HERO_DUEL
        boardSize == SHOWCASE_CARD_COUNT && stageHeight >= SHOWCASE_MIN_STAGE_HEIGHT ->
            RankCardDensity.SHOWCASE
        else -> RankCardDensity.STACK
    }

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun rememberBoardEntranceProgress(
    roundIndex: Int,
    skipCount: Int,
    clusterKey: List<String>,
): () -> Float {
    val transitionKey = Triple(roundIndex, skipCount, clusterKey)
    val boardEntrance = remember { Animatable(1f) }
    val motion = MaterialTheme.motionScheme
    LaunchedEffect(transitionKey) {
        if (roundIndex > 0 || skipCount > 0) {
            boardEntrance.snapTo(0f)
            boardEntrance.animateTo(1f, animationSpec = motion.fastSpatialSpec())
        } else {
            boardEntrance.snapTo(1f)
        }
    }
    return { boardEntrance.value }
}

@Composable
private fun ClusterRankBoardScrollArea(
    session: ActiveRankSessionUiState,
    clusterKey: List<String>,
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
    val entranceProgressProvider =
        rememberBoardEntranceProgress(session.roundIndex, session.skipCount, clusterKey)
    RankBoardEdgeAutoScroller(
        scrollState = scrollState,
        viewportBoundsInRoot = { viewportBoundsInRoot },
        dragController = dragController,
    )
    BoxWithConstraints(
        modifier =
            modifier.onGloballyPositioned { coords ->
                val top = coords.positionInRoot().y
                viewportBoundsInRoot = top to top + coords.size.height
            }
    ) {
        val stageHeight = maxHeight
        val cardDensity = resolveCardDensity(board.size, stageHeight)
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier =
                Modifier.fillMaxSize()
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
                    )
                    .verticalScroll(scrollState, enabled = dragController.activeDrag == null),
        ) {
            ClusterRankStageContent(
                session = session,
                board = board,
                maxSelectableK = maxSelectableK,
                stageHeight = stageHeight,
                cardDensity = cardDensity,
                isWide = isWide,
                horizontalPad = horizontalPad,
                allowDirectCardDrag = allowDirectCardDrag,
                entranceProgressProvider = entranceProgressProvider,
                dragController = dragController,
                onBoardChange = onBoardChange,
                onSelectClusterSize = onSelectClusterSize,
                onPlayCandidate = onPlayCandidate,
            )
        }
    }
}

@Composable
private fun ClusterRankStageContent(
    session: ActiveRankSessionUiState,
    board: RankBoardState,
    maxSelectableK: Int,
    stageHeight: Dp,
    cardDensity: RankCardDensity,
    isWide: Boolean,
    horizontalPad: Dp,
    allowDirectCardDrag: Boolean,
    entranceProgressProvider: () -> Float,
    dragController: RankBoardDragController,
    onBoardChange: (RankBoardState) -> Unit,
    onSelectClusterSize: (Int) -> Unit,
    onPlayCandidate: (RankClusterCandidate) -> Unit,
) {
    val topCenterBoost =
        when (cardDensity) {
            RankCardDensity.HERO_DUEL -> if (stageHeight >= SPACIOUS_STAGE_HEIGHT) 28.dp else 10.dp
            RankCardDensity.SHOWCASE -> if (stageHeight >= SPACIOUS_STAGE_HEIGHT) 16.dp else 4.dp
            RankCardDensity.STACK -> 0.dp
        }
    val slideOffsetPx = with(LocalDensity.current) { BOARD_ENTRANCE_SLIDE_DP.toPx() }
    Column(
        modifier =
            Modifier.widthIn(max = RANK_STUDIO_MAX_CONTENT_WIDTH)
                .fillMaxWidth()
                .heightIn(min = stageHeight)
                .padding(horizontal = horizontalPad, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ClusterRankStageControls(
            session = session,
            board = board,
            maxSelectableK = maxSelectableK,
            isHeroDuel = cardDensity == RankCardDensity.HERO_DUEL,
            allowDirectCardDrag = allowDirectCardDrag,
            onSelectClusterSize = onSelectClusterSize,
        )
        if (topCenterBoost > 0.dp) {
            Spacer(modifier = Modifier.height(topCenterBoost))
        }
        Box(
            modifier =
                Modifier.fillMaxWidth().graphicsLayer {
                    val progress = entranceProgressProvider().coerceIn(0f, 1f)
                    alpha = ENTRANCE_MIN_ALPHA + (1f - ENTRANCE_MIN_ALPHA) * progress
                    translationY = (1f - progress) * slideOffsetPx
                }
        ) {
            DraggableRankBoard(
                board = board,
                focusEntryId = session.focusEntryId,
                isWide = isWide,
                allowDirectCardDrag = allowDirectCardDrag,
                dragController = dragController,
                onBoardChange = onBoardChange,
                density = cardDensity,
                enrichingEntryIds = session.enrichingEntryIds,
                onPlayCandidate = onPlayCandidate,
            )
        }
        RocheVerticalRevealVisibility(visible = board.excluded.isNotEmpty()) {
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
}

@Composable
private fun ClusterRankStageControls(
    session: ActiveRankSessionUiState,
    board: RankBoardState,
    maxSelectableK: Int,
    isHeroDuel: Boolean,
    allowDirectCardDrag: Boolean,
    onSelectClusterSize: (Int) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (maxSelectableK > EpRankingEngine.MIN_K) {
            ClusterSizeSelectorRow(
                activeSize =
                    session.targetClusterSize.coerceIn(
                        EpRankingEngine.MIN_K,
                        maxSelectableK,
                    ),
                maxSelectableK = maxSelectableK,
                board = board,
                onSelectSize = onSelectClusterSize,
            )
        }
        ClusterRankHint(
            canExclude = board.size > EpRankingEngine.MIN_K,
            isHeroDuel = isHeroDuel,
            allowDirectCardDrag = allowDirectCardDrag,
        )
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
    val needsGrowReload =
        targetK > board.totalCandidateCount &&
            targetK > session.loadedMaxK &&
            targetK <= maxSelectableK
    val resizeExposesSkipped =
        !needsGrowReload &&
            targetK != board.size &&
            wouldResizeExposeSkippedCluster(board, targetK, session)
    if (needsGrowReload || resizeExposesSkipped) {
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

private fun wouldResizeExposeSkippedCluster(
    board: RankBoardState,
    targetK: Int,
    session: ActiveRankSessionUiState,
): Boolean {
    if (session.skippedClusters.isEmpty()) return false
    val resized = board.resizeTo(targetK, session.focusEntryId)
    val activeIds = resized.rows().map { it.candidate.entryId }
    return isClusterSkipped(activeIds, session.skippedClusters)
}

private const val MIN_SAVED_BOARD_SLOTS = 3
private const val SHOWCASE_CARD_COUNT = 3
private const val ENTRANCE_MIN_ALPHA = 0.25f
private val BOARD_ENTRANCE_SLIDE_DP = 10.dp
private val RANK_WIDE_BREAKPOINT = 600.dp
private val COMPACT_VIEWPORT_HEIGHT = 520.dp
private val HERO_DUEL_MIN_STAGE_HEIGHT = 380.dp
private val SHOWCASE_MIN_STAGE_HEIGHT = 420.dp
private val SPACIOUS_STAGE_HEIGHT = 560.dp
private const val AUTO_SCROLL_EDGE_DP = 52f
private const val AUTO_SCROLL_MAX_DP_PER_SEC = 360f
private const val MAX_AUTO_SCROLL_DT_SEC = 0.05f
private const val NANOS_PER_SECOND = 1_000_000_000f
