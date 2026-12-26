@file:Suppress("MagicNumber")

package com.grayvines.roche.ui.boards

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.boards.HackerNewsSection
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.CoverAspectBucket
import com.grayvines.roche.model.DisplayViewMode
import com.grayvines.roche.model.ViewModeConfig
import com.grayvines.roche.model.ViewModeOverride
import com.grayvines.roche.model.boardsViewModeScopeKey
import com.grayvines.roche.model.defaultBoardsViewConfig
import com.grayvines.roche.model.resolveViewModeConfig
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.ui.components.ActiveFilterChipSpec
import com.grayvines.roche.ui.components.AutoLoadMoreEffect
import com.grayvines.roche.ui.components.CommentBubbleIcon
import com.grayvines.roche.ui.components.DeArrowUiResult
import com.grayvines.roche.ui.components.DismissIcon
import com.grayvines.roche.ui.components.FilterChipPill
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.LoadedImageState
import com.grayvines.roche.ui.components.LocalOnOpenVideo
import com.grayvines.roche.ui.components.LocalSmartTubeConnected
import com.grayvines.roche.ui.components.MoreDotsIcon
import com.grayvines.roche.ui.components.RocheActionPillVisual
import com.grayvines.roche.ui.components.RocheActiveFiltersBar
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheEmptyStateCard
import com.grayvines.roche.ui.components.RocheFilterDrawerPanel
import com.grayvines.roche.ui.components.RocheFilterFunnelButton
import com.grayvines.roche.ui.components.RocheFilterSection
import com.grayvines.roche.ui.components.RocheHairlineDivider
import com.grayvines.roche.ui.components.RocheHeaderTitleSwitcher
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheInlineActionCue
import com.grayvines.roche.ui.components.RocheLoadingMoreFooter
import com.grayvines.roche.ui.components.RocheMetaPill
import com.grayvines.roche.ui.components.RocheMetaPillLabel
import com.grayvines.roche.ui.components.RocheOutlinedTextField
import com.grayvines.roche.ui.components.RocheRefreshableTabScaffold
import com.grayvines.roche.ui.components.RocheSelectMenuItem
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.RocheSwipeToDismissRow
import com.grayvines.roche.ui.components.RocheTabLoadingState
import com.grayvines.roche.ui.components.RocheTabTopHeader
import com.grayvines.roche.ui.components.SINGLE_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.SiteFaviconBadge
import com.grayvines.roche.ui.components.StarIcon
import com.grayvines.roche.ui.components.ViewModeMenuButton
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.components.rememberEntryThumbnailState
import com.grayvines.roche.ui.components.rememberImageFadeAlphaState
import com.grayvines.roche.ui.components.rocheAnimateItem
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.isUnpinnedDestination
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

private const val BOARD_FRESHNESS_TICK_MS = 60_000L

private fun countActiveBoardFilters(
    streamFilter: BoardStreamFilter,
    filterQuery: String,
): Int {
    var count = 0
    if (streamFilter != BoardStreamFilter.ACTIVE) {
        count++
    }
    if (filterQuery.isNotBlank()) {
        count++
    }
    return count
}

@Composable
fun BoardsTabContent(
    state: BoardsUiState,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    listState: LazyListState = rememberLazyListState(),
) {
    val activeBoard = state.activeBoard
    val stream = rememberActiveBoardStream(state, activeBoard)
    val isRefreshing =
        state.isManualRefreshing ||
            activeBoard != null && activeBoard.id in state.refreshingBoardIds
    val defaultViewConfig = remember { defaultBoardsViewConfig() }
    val viewConfig =
        rememberBoardViewConfig(
            activeBoard?.id,
            state.settings.viewModeOverrides,
            defaultViewConfig,
        )
    var showFilterDrawer by rememberSaveable(activeBoard?.id) { mutableStateOf(false) }
    val freshnessTick = rememberBoardFreshnessTick(activeBoard?.id)
    val activeFilterCount = countActiveBoardFilters(state.streamFilter, state.filterQuery)
    BoardsTabScaffold(
        state = state,
        activeBoard = activeBoard,
        stream = stream,
        isRefreshing = isRefreshing,
        viewConfig = viewConfig,
        defaultViewConfig = defaultViewConfig,
        showFilterDrawer = showFilterDrawer,
        freshnessTick = freshnessTick,
        activeFilterCount = activeFilterCount,
        listState = listState,
        onToggleFilterDrawer = { showFilterDrawer = !showFilterDrawer },
        onDismissFilterDrawer = { showFilterDrawer = false },
        onAction = onAction,
        onOpenExternalUrl = onOpenExternalUrl,
    )
}

@Composable
private fun BoardsTabScaffold(
    state: BoardsUiState,
    activeBoard: BoardSummary?,
    stream: VisibleBoardStream,
    isRefreshing: Boolean,
    viewConfig: ViewModeConfig,
    defaultViewConfig: ViewModeConfig,
    showFilterDrawer: Boolean,
    freshnessTick: Int,
    activeFilterCount: Int,
    listState: LazyListState,
    onToggleFilterDrawer: () -> Unit,
    onDismissFilterDrawer: () -> Unit,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    RocheRefreshableTabScaffold(
        isRefreshing = isRefreshing,
        onRefresh = { triggerBoardTabRefresh(activeBoard, onAction) },
        pullToRefreshTestTag = "boards_pull_to_refresh",
        header = {
            BoardsTopHeaderBar(
                state,
                activeBoard,
                stream.activeCount,
                freshnessTick,
                showFilterDrawer,
                activeFilterCount,
                viewConfig,
                defaultViewConfig,
                onToggleFilterDrawer = onToggleFilterDrawer,
                onAction = onAction,
            )
        },
        subHeader = activeBoard?.let { { BoardsSubHeaderSlot(showFilterDrawer, state, onAction) } },
        drawer =
            activeBoard?.let {
                {
                    BoardsDrawerSlot(
                        showFilterDrawer,
                        stream,
                        state,
                        activeFilterCount,
                        onDismiss = onDismissFilterDrawer,
                        onAction = onAction,
                    )
                }
            },
    ) {
        BoardsScreenBody(
            state,
            activeBoard,
            stream,
            viewConfig,
            listState,
            onAction,
            onOpenExternalUrl,
        )
    }
}

@Composable
private fun BoardsDrawerSlot(
    visible: Boolean,
    stream: VisibleBoardStream,
    state: BoardsUiState,
    activeFilterCount: Int,
    onDismiss: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    BoardsFilterDrawer(
        visible = visible,
        stream = stream,
        streamFilter = state.streamFilter,
        filterQuery = state.filterQuery,
        hasActiveFilters = activeFilterCount > 0,
        onDismiss = onDismiss,
        onAction = onAction,
    )
}

@Composable
private fun BoardsSubHeaderSlot(
    showFilterDrawer: Boolean,
    state: BoardsUiState,
    onAction: (MainAction) -> Unit,
) {
    if (!showFilterDrawer) {
        BoardsActiveFiltersBar(
            streamFilter = state.streamFilter,
            filterQuery = state.filterQuery,
            onAction = onAction,
        )
    }
}

@Composable
private fun rememberBoardViewConfig(
    boardId: String?,
    overrides: Map<String, ViewModeOverride>,
    defaultConfig: ViewModeConfig,
): ViewModeConfig {
    val scopeKey = remember(boardId) { boardId?.let(::boardsViewModeScopeKey) }
    return remember(scopeKey, overrides, defaultConfig) {
        resolveViewModeConfig(
            defaultConfig = defaultConfig,
            override = scopeKey?.let { overrides[it] },
        )
    }
}

@Composable
private fun rememberBoardFreshnessTick(boardId: String?): Int {
    var tick by remember(boardId) { mutableIntStateOf(0) }
    LaunchedEffect(boardId) {
        if (boardId != null) {
            while (true) {
                delay(BOARD_FRESHNESS_TICK_MS)
                tick++
            }
        }
    }
    return tick
}

@Composable
private fun rememberActiveBoardStream(
    state: BoardsUiState,
    activeBoard: BoardSummary?,
): VisibleBoardStream {
    val boardId = activeBoard?.id
    val bufferedItems =
        remember(state.boardItemsByBoardId, boardId) {
            boardId?.let { state.boardItemsByBoardId[it] }.orEmpty()
        }
    val pagination = boardId?.let { state.paginationByBoardId[it] } ?: BoardPaginationState()
    return remember(bufferedItems, pagination, state.streamFilter, state.filterQuery) {
        computeVisibleBoardStream(
            bufferedItems = bufferedItems,
            pagination = pagination,
            filter = state.streamFilter,
            filterQuery = state.filterQuery,
        )
    }
}

private fun triggerBoardTabRefresh(
    activeBoard: BoardSummary?,
    onAction: (MainAction) -> Unit,
) {
    val action =
        if (activeBoard != null) {
            MainAction.RefreshBoard(activeBoard.id)
        } else {
            MainAction.RefreshAllBoards
        }
    onAction(action)
}

private fun formatBoardSwitcherLabel(board: BoardSummary): String {
    val prefix =
        when {
            board.isPaused -> "⏸ "
            board.hasPollError -> "⚠ "
            else -> ""
        }
    return "$prefix${stripInlineMathDelimiters(board.title)}"
}

private fun formatBoardSwitcherAccessibilityLabel(board: BoardSummary, storyCount: Int): String {
    val cleanTitle = stripInlineMathDelimiters(board.title).ifBlank { "Board" }
    val statusSuffix =
        when {
            board.isPaused -> ", paused"
            board.hasPollError -> ", sync error"
            else -> ""
        }
    val itemWord = if (storyCount == 1) "item" else "items"
    return "Switch board: $cleanTitle$statusSuffix, $storyCount $itemWord"
}

@Composable
private fun rememberBoardTitleSwitcher(
    boards: List<BoardSummary>,
    activeBoard: BoardSummary?,
    activeStoryCount: Int,
    onSelectBoard: (String) -> Unit,
    onAddBoard: () -> Unit,
): RocheHeaderTitleSwitcher? {
    var switcherExpanded by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(activeBoard == null) {
        if (activeBoard == null) {
            switcherExpanded = false
        }
    }
    if (activeBoard == null) return null
    val accessibilityDesc =
        remember(
            activeBoard.title,
            activeBoard.isPaused,
            activeBoard.hasPollError,
            activeStoryCount,
        ) {
            formatBoardSwitcherAccessibilityLabel(activeBoard, activeStoryCount)
        }
    return RocheHeaderTitleSwitcher(
        contentDescription = accessibilityDesc,
        testTag = "board_switcher_btn",
        expanded = switcherExpanded,
        onExpandedChange = { switcherExpanded = it },
        menuContent = {
            boards.forEach { board ->
                val label =
                    remember(board.title, board.isPaused, board.hasPollError) {
                        formatBoardSwitcherLabel(board)
                    }
                RocheSelectMenuItem(
                    label = label,
                    selected = board.id == activeBoard.id,
                    onClick = {
                        switcherExpanded = false
                        onSelectBoard(board.id)
                    },
                    modifier = Modifier.testTag("board_chip_${board.id}"),
                )
            }
            RocheHairlineDivider(modifier = Modifier.padding(vertical = 2.dp))
            RocheSelectMenuItem(
                label = "+ Add Board",
                selected = false,
                onClick = {
                    switcherExpanded = false
                    onAddBoard()
                },
                modifier = Modifier.testTag("board_selector_add_chip"),
            )
        },
    )
}

@Composable
private fun BoardsTopHeaderBar(
    state: BoardsUiState,
    activeBoard: BoardSummary?,
    activeStoryCount: Int,
    freshnessTick: Int,
    showFilterDrawer: Boolean,
    activeFilterCount: Int,
    viewConfig: ViewModeConfig,
    defaultViewConfig: ViewModeConfig,
    onToggleFilterDrawer: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val headerTitle =
        activeBoard?.let { board ->
            remember(board.title, board.isPaused, board.hasPollError) {
                formatBoardSwitcherLabel(board).ifBlank { "Boards" }
            }
        } ?: "Boards"
    val freshnessLabel = activeBoard?.let { board ->
        remember(board.isPaused, board.snapshotFetchedAt, board.lastPolledAt, freshnessTick) {
            formatBoardFreshnessLabel(board)
        }
    }
    val titleSwitcher =
        rememberBoardTitleSwitcher(
            boards = state.boards,
            activeBoard = activeBoard,
            activeStoryCount = activeStoryCount,
            onSelectBoard = { onAction(MainAction.SelectBoard(it)) },
            onAddBoard = { onAction(MainAction.OpenAddBoardSheet) },
        )
    val showBackToHome = state.settings.isUnpinnedDestination(AppTab.BOARDS)
    val onBackToHomeAction: (() -> Unit)? =
        if (showBackToHome) {
            { onAction(MainAction.SelectTab(AppTab.HOME)) }
        } else {
            null
        }
    RocheTabTopHeader(
        title = headerTitle,
        subtitle = freshnessLabel,
        badgeText = activeBoard?.let { activeStoryCount.toString() },
        showCastButton = activeBoard == null,
        onBackToHome = onBackToHomeAction,
        titleSwitcher = titleSwitcher,
    ) {
        BoardsTopHeaderActions(
            activeBoard = activeBoard,
            showFilterDrawer = showFilterDrawer,
            activeFilterCount = activeFilterCount,
            viewConfig = viewConfig,
            defaultViewConfig = defaultViewConfig,
            onToggleFilterDrawer = onToggleFilterDrawer,
            onAction = onAction,
        )
    }
}

@Composable
private fun BoardsTopHeaderActions(
    activeBoard: BoardSummary?,
    showFilterDrawer: Boolean,
    activeFilterCount: Int,
    viewConfig: ViewModeConfig,
    defaultViewConfig: ViewModeConfig,
    onToggleFilterDrawer: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    if (activeBoard != null) {
        RocheFilterFunnelButton(
            expanded = showFilterDrawer,
            activeCount = activeFilterCount,
            contentDescription = "Filter board stories",
            onClick = onToggleFilterDrawer,
            modifier = Modifier.testTag("board_inline_filter_toggle"),
        )
        ViewModeMenuButton(
            config = viewConfig,
            defaultConfig = defaultViewConfig,
            aspectBucket = CoverAspectBucket.LANDSCAPE,
            onViewModeChange = { change ->
                onAction(
                    MainAction.UpdateViewMode(
                        scopeKey = boardsViewModeScopeKey(activeBoard.id),
                        change = change,
                    )
                )
            },
            testTagPrefix = "boards_view_mode",
        )
        RocheIconActionButton(
            contentDescription = "Board settings",
            outlined = false,
            onClick = { onAction(MainAction.OpenEditBoardSheet(activeBoard.id)) },
            modifier = Modifier.testTag("board_settings_btn"),
        ) {
            MoreDotsIcon(tint = colors.textSecondary, size = 18.dp)
        }
    } else {
        HeaderActionButton(
            label = "+ Add",
            horizontalPadding = 10.dp,
            onClick = { onAction(MainAction.OpenAddBoardSheet) },
            modifier = Modifier.testTag("board_selector_add_chip"),
        )
    }
}

@Composable
private fun BoardsActiveFiltersBar(
    streamFilter: BoardStreamFilter,
    filterQuery: String,
    onAction: (MainAction) -> Unit,
) {
    val chips = buildList {
        if (streamFilter != BoardStreamFilter.ACTIVE) {
            add(
                ActiveFilterChipSpec(
                    label = "Dismissed",
                    testTag = "board_active_status_chip",
                    onRemove = {
                        onAction(MainAction.SelectBoardStreamFilter(BoardStreamFilter.ACTIVE))
                    },
                )
            )
        }
        if (filterQuery.isNotBlank()) {
            add(
                ActiveFilterChipSpec(
                    label = "\"${filterQuery.trim()}\"",
                    testTag = "board_active_query_chip",
                    onRemove = { onAction(MainAction.UpdateBoardFilterQuery("")) },
                )
            )
        }
    }
    RocheActiveFiltersBar(
        chips = chips,
        onResetAll = {
            onAction(MainAction.SelectBoardStreamFilter(BoardStreamFilter.ACTIVE))
            onAction(MainAction.UpdateBoardFilterQuery(""))
        },
    )
}

@Composable
private fun BoardsFilterDrawer(
    visible: Boolean,
    stream: VisibleBoardStream,
    streamFilter: BoardStreamFilter,
    filterQuery: String,
    hasActiveFilters: Boolean,
    onDismiss: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val dismissedLabel =
        if (stream.dismissedCount > 0) "Dismissed (${stream.dismissedCount})" else "Dismissed"
    RocheFilterDrawerPanel(
        visible = visible,
        hasActiveFilters = hasActiveFilters,
        onResetFilters = {
            onAction(MainAction.SelectBoardStreamFilter(BoardStreamFilter.ACTIVE))
            onAction(MainAction.UpdateBoardFilterQuery(""))
        },
        onDismiss = onDismiss,
        testTag = "board_filter_drawer",
    ) {
        BoardInlineFilterBar(
            query = filterQuery,
            onQueryChange = { onAction(MainAction.UpdateBoardFilterQuery(it)) },
            onClear = { onAction(MainAction.UpdateBoardFilterQuery("")) },
        )
        RocheFilterSection(title = "Stories") {
            FilterChipPill(
                label = "Active",
                selected = streamFilter == BoardStreamFilter.ACTIVE,
                role = Role.RadioButton,
                onClick = {
                    onAction(MainAction.SelectBoardStreamFilter(BoardStreamFilter.ACTIVE))
                },
                modifier = Modifier.testTag("board_filter_active"),
            )
            FilterChipPill(
                label = dismissedLabel,
                selected = streamFilter == BoardStreamFilter.DISMISSED,
                role = Role.RadioButton,
                onClick = {
                    onAction(MainAction.SelectBoardStreamFilter(BoardStreamFilter.DISMISSED))
                },
                modifier = Modifier.testTag("board_filter_dismissed"),
            )
        }
    }
}

@Composable
private fun BoardInlineFilterBar(
    query: String,
    onQueryChange: (String) -> Unit,
    onClear: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        RocheOutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            placeholder = { Text("Filter loaded stories…", fontSize = 13.sp) },
            singleLine = true,
            modifier = Modifier.weight(1f).testTag("board_filter_input"),
        )
        if (query.isNotEmpty()) {
            HeaderActionButton(
                label = "Clear",
                onClick = onClear,
                modifier = Modifier.testTag("board_filter_clear_btn"),
            )
        }
    }
}

@Composable
private fun BoardsScreenBody(
    state: BoardsUiState,
    activeBoard: BoardSummary?,
    stream: VisibleBoardStream,
    viewConfig: ViewModeConfig,
    listState: LazyListState,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    if (state.isInitialLoading && state.boards.isEmpty()) {
        RocheTabLoadingState(label = "Loading boards…", testTag = "boards_loading_state")
        return
    }
    if (activeBoard == null) {
        BoardsOnboardingEmptyState(
            creatingBoardKeys = state.creatingBoardKeys,
            onAction = onAction,
        )
        return
    }
    if (viewConfig.mode == DisplayViewMode.GRID) {
        BoardsStoryCoverGrid(
            state = state,
            activeBoard = activeBoard,
            stream = stream,
            config = viewConfig,
            onAction = onAction,
        )
    } else {
        BoardsStoryLazyColumn(
            state = state,
            activeBoard = activeBoard,
            stream = stream,
            listState = listState,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
}

@Composable
private fun BoardsStoryLazyColumn(
    state: BoardsUiState,
    activeBoard: BoardSummary,
    stream: VisibleBoardStream,
    listState: LazyListState,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val isSmartTubeConnected = LocalSmartTubeConnected.current
    val onOpenVideo = LocalOnOpenVideo.current
    val isUnfilteredActive =
        state.filterQuery.isBlank() && state.streamFilter == BoardStreamFilter.ACTIVE
    val isInitialBoardLoad =
        stream.items.isEmpty() && isUnfilteredActive && activeBoard.id in state.refreshingBoardIds
    val swipeEnabled =
        state.settings.swipeToArchive && state.streamFilter == BoardStreamFilter.ACTIVE
    val canAutoLoadMore =
        isUnfilteredActive &&
            !isInitialBoardLoad &&
            (stream.hasMoreLocalBuffer || stream.canLoadMoreLive) &&
            stream.loadMoreError.isNullOrBlank()
    AutoLoadMoreEffect(
        listState = listState,
        loadedCount = stream.items.size,
        hasMore = canAutoLoadMore,
        isLoadingMore = stream.isLoadingMore,
        onLoadMore = { onAction(MainAction.LoadMoreBoardItems(activeBoard.id)) },
    )
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize().testTag("boards_story_list"),
        contentPadding = PaddingValues(bottom = SINGLE_FAB_LIST_BOTTOM_PADDING),
    ) {
        boardStatusBannerItems(activeBoard = activeBoard, onAction = onAction)
        boardStoryBodyItems(
            state = state,
            activeBoard = activeBoard,
            stream = stream,
            isInitialBoardLoad = isInitialBoardLoad,
            swipeEnabled = swipeEnabled,
            dividerColor = colors.border,
            isSmartTubeConnected = isSmartTubeConnected,
            onOpenVideo = onOpenVideo,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
        )
        if (isUnfilteredActive && !isInitialBoardLoad) {
            boardLoadMoreFooterItem(
                stream = stream,
                onRetry = { onAction(MainAction.LoadMoreBoardItems(activeBoard.id)) },
            )
        }
    }
}

private fun LazyListScope.boardStoryBodyItems(
    state: BoardsUiState,
    activeBoard: BoardSummary,
    stream: VisibleBoardStream,
    isInitialBoardLoad: Boolean,
    swipeEnabled: Boolean,
    dividerColor: Color,
    isSmartTubeConnected: Boolean,
    onOpenVideo: ((SmartTubeVideoRequest) -> Unit)?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    when {
        isInitialBoardLoad ->
            item(key = "board_initial_loading") {
                BoardInitialLoadingCard(boardTitle = activeBoard.title)
            }
        stream.items.isEmpty() ->
            item(key = "board_stream_empty") {
                BoardStreamEmptyCard(
                    board = activeBoard,
                    streamFilter = state.streamFilter,
                    filterQuery = state.filterQuery,
                    dismissedCount = stream.dismissedCount,
                    onAction = onAction,
                )
            }
        else ->
            boardStoryListItems(
                boardId = activeBoard.id,
                items = stream.items,
                swipeEnabled = swipeEnabled,
                ultraDense = state.settings.ultraDenseRows,
                dividerColor = dividerColor,
                isSmartTubeConnected = isSmartTubeConnected,
                onOpenVideo = onOpenVideo,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
            )
    }
}

private fun LazyListScope.boardStoryListItems(
    boardId: String,
    items: List<BoardItemView>,
    swipeEnabled: Boolean,
    ultraDense: Boolean,
    dividerColor: Color,
    isSmartTubeConnected: Boolean,
    onOpenVideo: ((SmartTubeVideoRequest) -> Unit)?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    items(items = items, key = { item -> "${item.boardId}:${item.externalId}" }) { item ->
        Column(modifier = Modifier.fillMaxWidth().rocheAnimateItem(this)) {
            BoardStoryRowItem(
                item = item,
                swipeToDismissEnabled = swipeEnabled,
                ultraDense = ultraDense,
                onOpenReader = {
                    openBoardStoryItem(
                        boardId = boardId,
                        item = item,
                        onAction = onAction,
                        isSmartTubeConnected = isSmartTubeConnected,
                        onOpenVideo = onOpenVideo,
                    )
                },
                onOpenComments = onOpenExternalUrl,
                onToggleStar = {
                    onAction(MainAction.ToggleBoardItemStar(boardId, item.externalId, item))
                },
                onToggleQueue = {
                    onAction(MainAction.ToggleBoardItemQueue(boardId, item.externalId, item))
                },
                onToggleDismiss = { dispatchBoardDismissToggle(boardId, item, onAction) },
                onOpenContextSheet = {
                    onAction(MainAction.OpenBoardStoryContextSheet(boardId, item.externalId, item))
                },
            )
            RocheHairlineDivider(inset = 14.dp)
        }
    }
}

private fun dispatchBoardDismissToggle(
    boardId: String,
    item: BoardItemView,
    onAction: (MainAction) -> Unit,
) {
    val action =
        if (item.isDismissed) {
            MainAction.UndismissBoardItem(boardId, item.externalId, itemUrl = item.url)
        } else {
            MainAction.DismissBoardItem(boardId, item.externalId, item.title, itemUrl = item.url)
        }
    onAction(action)
}

private fun LazyListScope.boardStatusBannerItems(
    activeBoard: BoardSummary,
    onAction: (MainAction) -> Unit,
) {
    if (activeBoard.isPaused) {
        item(key = "board_paused_banner") {
            BoardPausedBanner(
                board = activeBoard,
                onResume = { onAction(MainAction.UpdateBoard(activeBoard.id, isActive = true)) },
            )
        }
    }
    val err = activeBoard.lastError?.trim()?.takeIf { it.isNotEmpty() }
    if (err != null) {
        item(key = "board_error_banner") {
            BoardErrorBanner(
                errorMessage = err,
                onRetry = { onAction(MainAction.RefreshBoard(activeBoard.id)) },
            )
        }
    }
}

@Composable
internal fun BoardPausedBanner(
    board: BoardSummary,
    onResume: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val cleanTitle = remember(board.title) { stripInlineMathDelimiters(board.title) }
    BoardActionBanner(
        title = "$cleanTitle is paused",
        titleColor = colors.textPrimary,
        subtitle = "Automatic polling is turned off.",
        subtitleColor = colors.textMuted,
        actionLabel = "Resume",
        actionClickLabel = "Resume $cleanTitle",
        testTag = "board_paused_resume_btn",
        verticalPadding = 10.dp,
        onClick = onResume,
    )
}

@Composable
internal fun BoardErrorBanner(
    errorMessage: String,
    onRetry: () -> Unit,
) {
    val colors = LocalRocheColors.current
    BoardActionBanner(
        title = "Last refresh had an error",
        titleColor = colors.accentIndianRed,
        subtitle = errorMessage,
        subtitleColor = colors.textSecondary,
        actionLabel = "↻ Retry",
        actionClickLabel = "Retry board refresh",
        testTag = "board_error_retry_btn",
        verticalPadding = 8.dp,
        subtitleMaxLines = 2,
        onClick = onRetry,
    )
}

@Composable
private fun BoardActionBanner(
    title: String,
    titleColor: Color,
    subtitle: String,
    subtitleColor: Color,
    actionLabel: String,
    actionClickLabel: String,
    testTag: String,
    verticalPadding: Dp,
    onClick: () -> Unit,
    subtitleMaxLines: Int = Int.MAX_VALUE,
) {
    Box(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = verticalPadding)
    ) {
        RocheSurfaceCard {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .clickable(
                            role = Role.Button,
                            onClickLabel = actionClickLabel,
                            onClick = onClick,
                        )
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                        .testTag(testTag),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = title,
                        color = titleColor,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = subtitle,
                        color = subtitleColor,
                        fontSize = 12.sp,
                        maxLines = subtitleMaxLines,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                RocheActionPillVisual(
                    label = actionLabel,
                    style = RocheButtonStyle.SECONDARY,
                    horizontalPadding = 12.dp,
                    clearSemantics = true,
                )
            }
        }
    }
}

@Composable
private fun BoardsOnboardingEmptyState(
    creatingBoardKeys: Set<String>,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val headlineFamily = currentHeadlineFontFamily()
    Column(
        modifier =
            Modifier.fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 20.dp)
                .testTag("boards_empty_state"),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        RocheSurfaceCard {
            Column(
                modifier = Modifier.fillMaxWidth().padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    text = "Live Front Pages",
                    color = colors.textPrimary,
                    fontFamily = headlineFamily,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text =
                        "Browse ranked boards like Hacker News without cluttering your Feed Inbox. Stories stay ephemeral until you star, queue, or finish reading them.",
                    color = colors.textSecondary,
                    fontSize = 13.5.sp,
                    lineHeight = 19.5.sp,
                )
                BoardsQuickAddPresetsBlock(
                    creatingBoardKeys = creatingBoardKeys,
                    onAction = onAction,
                )
                HeaderActionButton(
                    label = "+ Add Board",
                    style = RocheButtonStyle.PRIMARY,
                    fillWidth = true,
                    onClick = { onAction(MainAction.OpenAddBoardSheet) },
                    modifier = Modifier.fillMaxWidth().testTag("boards_empty_add_btn"),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BoardsQuickAddPresetsBlock(
    creatingBoardKeys: Set<String>,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "QUICK-ADD HACKER NEWS",
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            letterSpacing = 0.6.sp,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            QUICK_ADD_HN_PRESETS.forEach { (section, label) ->
                val key = boardCreationKey(BoardAdapterType.HACKER_NEWS, section.sourceKey)
                val isCreating = key in creatingBoardKeys
                BoardQuickAddPresetChip(
                    label = label,
                    isCreating = isCreating,
                    onClick = {
                        if (!isCreating) {
                            onAction(
                                MainAction.CreateBoard(
                                    adapterType = BoardAdapterType.HACKER_NEWS,
                                    sectionOrUrl = section.sourceKey,
                                )
                            )
                        }
                    },
                    modifier = Modifier.testTag("board_quick_add_${section.sourceKey}"),
                )
            }
        }
    }
}

@Composable
private fun BoardQuickAddPresetChip(
    label: String,
    isCreating: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Control
    val bg = if (isCreating) colors.accentBlue.copy(alpha = 0.14f) else colors.surface
    val border = if (isCreating) colors.accentBlue else colors.border
    val textColor = if (isCreating) colors.accentBlue else colors.textSecondary
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .minimumInteractiveComponentSize()
                .clip(shape)
                .clickable(enabled = !isCreating, onClick = onClick)
                .semantics { role = Role.Button },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier =
                Modifier.heightIn(min = 32.dp)
                    .clip(shape)
                    .background(bg)
                    .border(1.dp, border, shape)
                    .padding(horizontal = 11.dp, vertical = 6.dp),
        ) {
            if (isCreating) {
                CircularProgressIndicator(
                    modifier = Modifier.size(12.dp),
                    strokeWidth = 1.8.dp,
                    color = colors.accentBlue,
                )
            }
            Text(
                text = label,
                color = textColor,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

@Composable
internal fun BoardInitialLoadingCard(boardTitle: String) {
    val colors = LocalRocheColors.current
    Box(modifier = Modifier.fillMaxWidth().padding(16.dp).testTag("board_initial_loading_card")) {
        RocheSurfaceCard {
            Row(
                modifier = Modifier.fillMaxWidth().padding(18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = colors.accentBlue,
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text =
                            "Loading ${remember(boardTitle) { stripInlineMathDelimiters(boardTitle) }}…",
                        color = colors.textPrimary,
                        fontFamily = currentHeadlineFontFamily(),
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "Fetching the latest front page stories.",
                        color = colors.textSecondary,
                        fontSize = 12.5.sp,
                    )
                }
            }
        }
    }
}

@Composable
internal fun BoardStreamEmptyCard(
    board: BoardSummary,
    streamFilter: BoardStreamFilter,
    filterQuery: String,
    dismissedCount: Int,
    onAction: (MainAction) -> Unit,
) {
    val (title, subtitle) = resolveBoardEmptyCopy(board, streamFilter, filterQuery, dismissedCount)
    RocheEmptyStateCard(
        title = title,
        body = subtitle,
        outerPadding = 16.dp,
    ) {
        BoardStreamEmptyActionButton(
            board = board,
            streamFilter = streamFilter,
            filterQuery = filterQuery,
            dismissedCount = dismissedCount,
            onAction = onAction,
        )
    }
}

internal fun resolveBoardEmptyCopy(
    board: BoardSummary,
    streamFilter: BoardStreamFilter,
    filterQuery: String,
    dismissedCount: Int = 0,
): Pair<String, String> {
    val cleanBoardTitle = stripInlineMathDelimiters(board.title)
    val noun = if (dismissedCount == 1) "story" else "stories"
    return when {
        filterQuery.isNotBlank() ->
            "No matching stories" to
                "Nothing in $cleanBoardTitle matches \"${filterQuery.trim()}\"."
        streamFilter == BoardStreamFilter.DISMISSED ->
            "No dismissed stories" to
                "Stories you dismiss from $cleanBoardTitle appear here so you can restore them."
        dismissedCount > 0 ->
            "All caught up" to
                "You've dismissed all $dismissedCount loaded $noun in $cleanBoardTitle."
        else ->
            "No stories loaded yet" to
                "Pull down or tap Refresh to load the latest front page from $cleanBoardTitle."
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BoardStreamEmptyActionButton(
    board: BoardSummary,
    streamFilter: BoardStreamFilter,
    filterQuery: String,
    dismissedCount: Int,
    onAction: (MainAction) -> Unit,
) {
    when {
        filterQuery.isNotBlank() ->
            HeaderActionButton(
                label = "Clear Filter",
                onClick = { onAction(MainAction.UpdateBoardFilterQuery("")) },
            )
        streamFilter == BoardStreamFilter.DISMISSED ->
            HeaderActionButton(
                label = "Back to Active",
                onClick = {
                    onAction(MainAction.SelectBoardStreamFilter(BoardStreamFilter.ACTIVE))
                },
            )
        dismissedCount > 0 ->
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HeaderActionButton(
                    label = "View Dismissed ($dismissedCount)",
                    onClick = {
                        onAction(MainAction.SelectBoardStreamFilter(BoardStreamFilter.DISMISSED))
                    },
                    modifier = Modifier.testTag("board_empty_view_dismissed_btn"),
                )
                HeaderActionButton(
                    label = "Refresh",
                    onClick = { onAction(MainAction.RefreshBoard(board.id)) },
                    modifier = Modifier.testTag("board_empty_refresh_btn"),
                )
            }
        else ->
            HeaderActionButton(
                label =
                    "Refresh ${remember(board.title) { stripInlineMathDelimiters(board.title) }}",
                style = RocheButtonStyle.PRIMARY,
                onClick = { onAction(MainAction.RefreshBoard(board.id)) },
                modifier = Modifier.testTag("board_empty_refresh_btn"),
            )
    }
}

@Composable
private fun BoardStoryRowItem(
    item: BoardItemView,
    swipeToDismissEnabled: Boolean,
    ultraDense: Boolean,
    onOpenReader: () -> Unit,
    onOpenComments: (String) -> Unit,
    onToggleStar: () -> Unit,
    onToggleQueue: () -> Unit,
    onToggleDismiss: () -> Unit,
    onOpenContextSheet: () -> Unit,
) {
    val rowContent: @Composable () -> Unit = {
        BoardStoryRowSurface(
            item = item,
            ultraDense = ultraDense,
            onOpenReader = onOpenReader,
            onOpenComments = onOpenComments,
            onToggleStar = onToggleStar,
            onToggleQueue = onToggleQueue,
            onToggleDismiss = onToggleDismiss,
            onOpenContextSheet = onOpenContextSheet,
        )
    }
    RocheSwipeToDismissRow(
        resetKey = item.isDismissed,
        onSwipeDismiss = onToggleDismiss,
        enabled = swipeToDismissEnabled,
        content = rowContent,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BoardStoryRowSurface(
    item: BoardItemView,
    ultraDense: Boolean,
    onOpenReader: () -> Unit,
    onOpenComments: (String) -> Unit,
    onToggleStar: () -> Unit,
    onToggleQueue: () -> Unit,
    onToggleDismiss: () -> Unit,
    onOpenContextSheet: () -> Unit,
) {
    val previewThumb = rememberBoardPreviewThumbnail(item.url, item.thumbnailUrl)
    val deArrow = rememberDeArrowUi(item.url, item.title, previewThumb)
    val thumbState =
        rememberEntryThumbnailState(
            thumbnailUrl = deArrow.primaryThumbnailUrl,
            fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
            preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
        )
    Column(
        modifier =
            Modifier.boardStoryRowContainer(
                item = item,
                ultraDense = ultraDense,
                onOpenReader = onOpenReader,
                onOpenContextSheet = onOpenContextSheet,
            )
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BoardStoryRankGutter(rank = item.rank, isUnseen = !item.isSeen && !item.isFinished)
            if (thumbState.painter != null || thumbState.isLoading) {
                BoardStoryCollapsibleThumbnail(
                    imageState = thumbState,
                    ultraDense = ultraDense,
                    externalId = item.externalId,
                )
            }
            BoardStoryTitleBlock(
                item = item,
                deArrow = deArrow,
                ultraDense = ultraDense,
                modifier = Modifier.weight(1f).padding(end = 4.dp),
            )
        }
        BoardStoryActionsBar(
            item = item,
            onOpenComments = onOpenComments,
            onToggleQueue = onToggleQueue,
            onToggleStar = onToggleStar,
            onToggleDismiss = onToggleDismiss,
            onOpenContextSheet = onOpenContextSheet,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Modifier.boardStoryRowContainer(
    item: BoardItemView,
    ultraDense: Boolean,
    onOpenReader: () -> Unit,
    onOpenContextSheet: () -> Unit,
): Modifier {
    val colors = LocalRocheColors.current
    val topPadding = if (ultraDense) 7.dp else 10.dp
    val feedTint = colors.accentBlue.copy(alpha = 0.06f)
    val feedStripColor = colors.accentBlue.copy(alpha = 0.55f)
    return this.fillMaxWidth()
        .background(colors.background)
        .then(if (item.isInFeed) Modifier.background(feedTint) else Modifier)
        .drawWithContent {
            drawContent()
            if (item.isInFeed) {
                drawRect(
                    color = feedStripColor,
                    topLeft = Offset.Zero,
                    size = Size(3.dp.toPx(), size.height),
                )
            }
        }
        .combinedClickable(
            onClick = onOpenReader,
            onLongClick = onOpenContextSheet,
            onLongClickLabel = "More story actions",
        )
        .padding(start = 12.dp, end = 8.dp, top = topPadding, bottom = 1.dp)
        .testTag("board_story_row_${item.externalId}")
}

@Composable
private fun BoardStoryCollapsibleThumbnail(
    imageState: LoadedImageState,
    ultraDense: Boolean,
    externalId: String,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Small
    val width = if (ultraDense) 68.dp else 84.dp
    val height = if (ultraDense) 46.dp else 56.dp
    val imageAlphaState =
        rememberImageFadeAlphaState(
            key = externalId,
            isLoaded = imageState.painter != null,
            skipFadeIn = imageState.skipFadeIn,
        )
    Box(
        modifier =
            Modifier.padding(top = 2.dp)
                .size(width = width, height = height)
                .clip(shape)
                .background(colors.surfaceElevated)
                .border(0.75.dp, colors.border.copy(alpha = 0.7f), shape)
                .testTag("board_story_thumb_$externalId")
    ) {
        imageState.painter?.let { loadedPainter ->
            Image(
                painter = loadedPainter,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().graphicsLayer { alpha = imageAlphaState.value },
            )
        }
    }
}

@Composable
private fun BoardStoryTitleBlock(
    item: BoardItemView,
    deArrow: DeArrowUiResult,
    ultraDense: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val metadataText = remember(item) { formatBoardStoryMetadata(item) }
    val titleSpacing = if (ultraDense) 3.dp else 4.dp
    val showDomainFavicon =
        !item.isInFeed &&
            !item.isSelfPost &&
            (item.displayDomain.isNotBlank() || item.linkedFeedFaviconCandidates.isNotEmpty())

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(titleSpacing)) {
        BoardStoryHeadlineText(
            title = deArrow.displayTitle,
            isDimmed = item.isSeen || item.isFinished,
            ultraDense = ultraDense,
        )
        BoardStoryStatusBadgesRow(item = item)
        if (metadataText.isNotBlank()) {
            if (showDomainFavicon) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    SiteFaviconBadge(
                        faviconCandidates = item.linkedFeedFaviconCandidates,
                        domain = item.displayDomain,
                        title = item.displayDomain,
                        feedType = item.linkedFeedType,
                        size = 14.dp,
                    )
                    Text(
                        text = metadataText,
                        color = colors.textMuted,
                        fontSize = 11.5.sp,
                        lineHeight = 15.5.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
            } else {
                Text(
                    text = metadataText,
                    color = colors.textMuted,
                    fontSize = 11.5.sp,
                    lineHeight = 15.5.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun BoardStoryHeadlineText(title: String, isDimmed: Boolean, ultraDense: Boolean) {
    val colors = LocalRocheColors.current
    Text(
        text = remember(title) { formatInlineMathAnnotated(title) },
        color = if (isDimmed) colors.textSecondary else colors.textPrimary,
        fontFamily = currentHeadlineFontFamily(),
        fontSize = if (ultraDense) 14.5.sp else 15.5.sp,
        lineHeight = if (ultraDense) 19.sp else 20.sp,
        fontWeight = if (isDimmed) FontWeight.Normal else FontWeight.Medium,
        maxLines = if (ultraDense) 2 else 3,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun BoardStoryRankGutter(
    rank: Int,
    isUnseen: Boolean,
) {
    val colors = LocalRocheColors.current
    Column(
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.widthIn(min = 32.dp).padding(top = 2.dp),
    ) {
        Text(
            text = rank.toString(),
            color = if (isUnseen) colors.textSecondary else colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            fontWeight = if (isUnseen) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
        )
        if (isUnseen) {
            Box(
                modifier =
                    Modifier.size(5.dp)
                        .clip(CircleShape)
                        .background(colors.accentBlue)
                        .clearAndSetSemantics {}
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BoardStoryStatusBadgesRow(item: BoardItemView) {
    val showProgress =
        !item.isFinished && item.linkedReadProgress >= 0.03 && item.linkedReadProgress < 0.98
    if (!item.isInFeed && !item.isFinished && !showProgress) return
    val colors = LocalRocheColors.current
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (item.isInFeed) {
            val feedLabel =
                item.linkedFeedTitle?.let(::stripInlineMathDelimiters)?.trim()?.takeIf {
                    it.isNotEmpty()
                } ?: "In Feed"
            RocheMetaPill(
                textColor = colors.accentBlue,
                modifier = Modifier.testTag("board_badge_feed_${item.externalId}"),
            ) {
                SiteFaviconBadge(
                    faviconCandidates = item.linkedFeedFaviconCandidates,
                    domain = item.displayDomain,
                    title = feedLabel,
                    feedType = item.linkedFeedType,
                    size = 13.dp,
                )
                RocheMetaPillLabel(text = feedLabel, textColor = colors.accentBlue)
            }
        }
        if (item.isFinished) {
            RocheMetaPill(
                text = "✓ Finished",
                textColor = colors.accentVerdigris,
                modifier = Modifier.testTag("board_badge_finished_${item.externalId}"),
            )
        }
        if (showProgress) {
            val pct = (item.linkedReadProgress * 100.0).roundToInt()
            RocheMetaPill(
                text = "$pct% read",
                textColor = colors.textSecondary,
                modifier = Modifier.testTag("board_badge_progress_${item.externalId}"),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BoardStoryActionsBar(
    item: BoardItemView,
    onOpenComments: (String) -> Unit,
    onToggleQueue: () -> Unit,
    onToggleStar: () -> Unit,
    onToggleDismiss: () -> Unit,
    onOpenContextSheet: () -> Unit,
) {
    val discussionUrl = item.discussionUrl?.takeIf { it.isNotBlank() }
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(start = 40.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.Center,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        if (discussionUrl != null) {
            BoardCommentsChip(
                commentCount = item.commentCount,
                onClick = { onOpenComments(discussionUrl) },
                modifier = Modifier.testTag("board_comments_${item.externalId}"),
            )
        } else {
            Spacer(modifier = Modifier.width(1.dp))
        }
        BoardStoryQuickActionButtons(
            item = item,
            onToggleQueue = onToggleQueue,
            onToggleStar = onToggleStar,
            onToggleDismiss = onToggleDismiss,
            onOpenContextSheet = onOpenContextSheet,
        )
    }
}

@Composable
private fun BoardStoryQuickActionButtons(
    item: BoardItemView,
    onToggleQueue: () -> Unit,
    onToggleStar: () -> Unit,
    onToggleDismiss: () -> Unit,
    onOpenContextSheet: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        BoardQueueQuickButton(
            isInQueue = item.isInQueue,
            onClick = onToggleQueue,
            modifier = Modifier.testTag("board_queue_${item.externalId}"),
        )
        RocheIconActionButton(
            contentDescription = if (item.isStarred) "Remove star" else "Star story",
            outlined = false,
            onClick = onToggleStar,
            modifier = Modifier.testTag("board_star_${item.externalId}"),
        ) {
            StarIcon(
                tint = if (item.isStarred) colors.accentEcru else colors.textSecondary,
                isStarred = item.isStarred,
                size = 16.dp,
            )
        }
        if (item.isDismissed) {
            BoardRestoreQuickButton(
                onClick = onToggleDismiss,
                modifier = Modifier.testTag("board_dismiss_${item.externalId}"),
            )
        } else {
            RocheIconActionButton(
                contentDescription = "Dismiss story",
                outlined = false,
                onClick = onToggleDismiss,
                modifier = Modifier.testTag("board_dismiss_${item.externalId}"),
            ) {
                DismissIcon(
                    tint = colors.textSecondary,
                    isDismissed = false,
                    size = 16.dp,
                )
            }
        }
        RocheIconActionButton(
            contentDescription = "More story actions",
            outlined = false,
            onClick = onOpenContextSheet,
            modifier = Modifier.testTag("board_more_${item.externalId}"),
        ) {
            MoreDotsIcon(tint = colors.textSecondary, size = 16.dp)
        }
    }
}

@Composable
private fun BoardCommentsChip(
    commentCount: Int?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Small
    val compactCount = formatBoardCompactComments(commentCount)
    val a11yDesc =
        if (commentCount != null && commentCount > 0) {
            "Open discussion, $commentCount comments"
        } else {
            "Open discussion"
        }
    Box(
        contentAlignment = Alignment.CenterStart,
        modifier =
            modifier
                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .clip(shape)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    contentDescription = a11yDesc
                },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier =
                Modifier.heightIn(min = 28.dp)
                    .clip(shape)
                    .background(colors.surfaceElevated)
                    .border(1.dp, colors.border, shape)
                    .padding(horizontal = 8.dp, vertical = 4.dp)
                    .clearAndSetSemantics {},
        ) {
            CommentBubbleIcon(tint = colors.accentEcru, size = 13.dp)
            if (compactCount != null) {
                Text(
                    text = compactCount,
                    color = colors.textSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun BoardQueueQuickButton(
    isInQueue: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Small
    val bg = if (isInQueue) colors.accentBlue.copy(alpha = 0.16f) else Color.Transparent
    val border = if (isInQueue) colors.accentBlue.copy(alpha = 0.5f) else colors.border
    val fg = if (isInQueue) colors.accentBlue else colors.textSecondary
    val label = if (isInQueue) "✓ Queue" else "+ Queue"
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .minimumInteractiveComponentSize()
                .clip(shape)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    contentDescription = if (isInQueue) "Remove from Queue" else "Add to Queue"
                },
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.heightIn(min = 28.dp)
                    .clip(shape)
                    .background(bg)
                    .border(1.dp, border, shape)
                    .padding(horizontal = 8.dp, vertical = 4.dp)
                    .clearAndSetSemantics {},
        ) {
            Text(
                text = label,
                color = fg,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun BoardRestoreQuickButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Small
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .minimumInteractiveComponentSize()
                .clip(shape)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    contentDescription = "Restore story"
                },
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.heightIn(min = 28.dp)
                    .clip(shape)
                    .background(colors.accentBlue.copy(alpha = 0.12f))
                    .border(1.dp, colors.accentBlue.copy(alpha = 0.45f), shape)
                    .padding(horizontal = 8.dp, vertical = 4.dp)
                    .clearAndSetSemantics {},
        ) {
            Text(
                text = "Restore",
                color = colors.accentBlue,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

private fun LazyListScope.boardLoadMoreFooterItem(
    stream: VisibleBoardStream,
    onRetry: () -> Unit,
) {
    val err = stream.loadMoreError
    when {
        stream.isLoadingMore -> {
            item(key = BOARD_LOAD_MORE_FOOTER_TAG) {
                RocheLoadingMoreFooter(
                    isLoadingMore = true,
                    modifier = Modifier.testTag(BOARD_LOAD_MORE_FOOTER_TAG),
                )
            }
        }
        !err.isNullOrBlank() -> {
            item(key = BOARD_LOAD_MORE_FOOTER_TAG) {
                BoardLoadMoreErrorFooter(errorMessage = err, onRetry = onRetry)
            }
        }
    }
}

@Composable
internal fun BoardLoadMoreErrorFooter(
    errorMessage: String,
    onRetry: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Box(modifier = Modifier.fillMaxWidth().testTag(BOARD_LOAD_MORE_FOOTER_TAG)) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clickable(
                        role = Role.Button,
                        onClickLabel = "Retry loading more",
                        onClick = onRetry,
                    )
                    .padding(horizontal = 16.dp, vertical = 16.dp)
                    .testTag("board_load_more_btn"),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = errorMessage,
                color = colors.accentIndianRed,
                fontSize = 12.sp,
                textAlign = TextAlign.Center,
            )
            RocheInlineActionCue(label = "↻ Tap to retry", clearSemantics = true)
        }
    }
}

private const val BOARD_LOAD_MORE_FOOTER_TAG = "board_load_more_footer"

private val QUICK_ADD_HN_PRESETS: List<Pair<HackerNewsSection, String>> =
    listOf(
        HackerNewsSection.TOP to "+ Hacker News",
        HackerNewsSection.BEST to "+ HN Best",
        HackerNewsSection.ASK to "+ Ask HN",
        HackerNewsSection.SHOW to "+ Show HN",
    )
