package com.grayvines.roche.ui.feeds

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.CoverAspectBucket
import com.grayvines.roche.model.DisplayViewMode
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedSortOrder
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.TagItem
import com.grayvines.roche.model.ViewModeChange
import com.grayvines.roche.model.ViewModeConfig
import com.grayvines.roche.model.ViewModeOverride
import com.grayvines.roche.model.feedsViewModeScopeKey
import com.grayvines.roche.model.resolveFeedsDefaultViewConfig
import com.grayvines.roche.model.resolveViewModeConfig
import com.grayvines.roche.ui.components.ActiveFilterChipSpec
import com.grayvines.roche.ui.components.FeedListAvatar
import com.grayvines.roche.ui.components.FilterChipPill
import com.grayvines.roche.ui.components.FinishedFeedBadge
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.HiddenFromInboxBadge
import com.grayvines.roche.ui.components.MoreDotsIcon
import com.grayvines.roche.ui.components.PausedFeedBadge
import com.grayvines.roche.ui.components.RefreshIcon
import com.grayvines.roche.ui.components.RocheActiveFiltersBar
import com.grayvines.roche.ui.components.RocheDropdownMenu
import com.grayvines.roche.ui.components.RocheFilterDrawerPanel
import com.grayvines.roche.ui.components.RocheFilterFunnelButton
import com.grayvines.roche.ui.components.RocheFilterSection
import com.grayvines.roche.ui.components.RocheHairlineDivider
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheInlineFilterBar
import com.grayvines.roche.ui.components.RocheRefreshableTabScaffold
import com.grayvines.roche.ui.components.RocheSelectMenuItem
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.RocheTabLoadingState
import com.grayvines.roche.ui.components.RocheTabTopHeader
import com.grayvines.roche.ui.components.STACKED_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.SortArrowsIcon
import com.grayvines.roche.ui.components.ViewModeMenuButton
import com.grayvines.roche.ui.components.ViewModePresentation
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.shell.FeedsUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.isUnpinnedDestination
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

private const val LABEL_SHOW_FINISHED = "Show finished"

internal data class FeedsListDerived(
    val failingCount: Int,
    val finishedPodcastCount: Int,
    val hiddenFinishedMatchCount: Int,
    val availableStatusFilters: List<FeedStatusFilter>,
    val effectiveStatusFilter: FeedStatusFilter,
    val availableTypeFilters: List<FeedTypeFilter>,
    val effectiveTypeFilter: FeedTypeFilter,
    val visibleFeeds: List<FeedItem>,
)

internal fun computeFeedsListDerived(
    activeFeeds: List<FeedItem>,
    archivedFeeds: List<FeedItem>,
    statusFilter: FeedStatusFilter,
    typeFilter: FeedTypeFilter,
    searchQuery: String,
    sortOrder: FeedSortOrder,
    showArchived: Boolean,
    showFinished: Boolean,
): FeedsListDerived {
    val failingCount = activeFeeds.count { it.hasPollError }
    val finishedPodcastCount = activeFeeds.count { it.isFinishedPodcast }
    val pool = if (showArchived) activeFeeds + archivedFeeds else activeFeeds
    val availableStatuses = resolveFeedStatusFilters(failingCount = failingCount)
    val effectiveStatus =
        if (statusFilter in availableStatuses) statusFilter else FeedStatusFilter.ALL
    val availableTypes = resolveFeedTypeFilters(feeds = pool)
    val effectiveType = if (typeFilter in availableTypes) typeFilter else FeedTypeFilter.ALL
    val visible =
        filterAndSortFeeds(
            activeFeeds = activeFeeds,
            archivedFeeds = archivedFeeds,
            statusFilter = effectiveStatus,
            typeFilter = effectiveType,
            searchQuery = searchQuery,
            sortOrder = sortOrder,
            showArchived = showArchived,
            showFinished = showFinished,
        )
    val hiddenFinishedMatchCount =
        countHiddenFinishedPodcastMatches(
            activeFeeds = activeFeeds,
            statusFilter = effectiveStatus,
            typeFilter = effectiveType,
            searchQuery = searchQuery,
            showFinished = showFinished,
        )
    return FeedsListDerived(
        failingCount = failingCount,
        finishedPodcastCount = finishedPodcastCount,
        hiddenFinishedMatchCount = hiddenFinishedMatchCount,
        availableStatusFilters = availableStatuses,
        effectiveStatusFilter = effectiveStatus,
        availableTypeFilters = availableTypes,
        effectiveTypeFilter = effectiveType,
        visibleFeeds = visible,
    )
}

@Composable
private fun rememberFeedsListDerived(
    activeFeeds: List<FeedItem>,
    archivedFeeds: List<FeedItem>,
    filterState: FeedsFilterState,
    sortOrder: FeedSortOrder,
): FeedsListDerived =
    remember(activeFeeds, archivedFeeds, filterState, sortOrder) {
        computeFeedsListDerived(
            activeFeeds = activeFeeds,
            archivedFeeds = archivedFeeds,
            statusFilter = filterState.statusFilter,
            typeFilter = filterState.typeFilter,
            searchQuery = filterState.searchQuery,
            sortOrder = sortOrder,
            showArchived = filterState.showArchived,
            showFinished = filterState.showFinished,
        )
    }

@Composable
private fun rememberFeedsViewModePresentation(
    effectiveTypeFilter: FeedTypeFilter,
    overrides: Map<String, ViewModeOverride>,
): ViewModePresentation =
    remember(effectiveTypeFilter, overrides) {
        val feedType = effectiveTypeFilter.toFeedTypeOrNull()
        val scopeKey = feedsViewModeScopeKey(feedType)
        val defaultConfig = resolveFeedsDefaultViewConfig(feedType)
        ViewModePresentation(
            scopeKey = scopeKey,
            aspectBucket = CoverAspectBucket.SQUARE,
            defaultConfig = defaultConfig,
            config = resolveViewModeConfig(defaultConfig, overrides[scopeKey]),
        )
    }

private data class FeedsFilterController(
    val sortOrder: FeedSortOrder,
    val filterState: FeedsFilterState,
    val showFilterDrawer: Boolean,
    val onSelectSortOrder: (FeedSortOrder) -> Unit,
    val onSelectStatusFilter: (FeedStatusFilter) -> Unit,
    val onSelectTypeFilter: (FeedTypeFilter) -> Unit,
    val onSearchQueryChange: (String) -> Unit,
    val onToggleFilterDrawer: () -> Unit,
    val onDismissFilterDrawer: () -> Unit,
    val onToggleShowArchived: () -> Unit,
    val onShowArchived: () -> Unit,
    val onToggleShowFinished: () -> Unit,
    val onShowFinished: () -> Unit,
    val onClearFilters: () -> Unit,
) {
    val searchQuery: String
        get() = filterState.searchQuery

    val showArchived: Boolean
        get() = filterState.showArchived

    val showFinished: Boolean
        get() = filterState.showFinished
}

@Composable
private fun rememberFeedsFilterController(
    state: FeedsUiState,
    onAction: (MainAction) -> Unit,
): FeedsFilterController {
    var showFilterDrawer by rememberSaveable { mutableStateOf(false) }
    val filterState = state.filterState
    return FeedsFilterController(
        sortOrder = state.settings.feedSortOrder,
        filterState = filterState,
        showFilterDrawer = showFilterDrawer,
        onSelectSortOrder = { onAction(MainAction.SetFeedSortOrder(it)) },
        onSelectStatusFilter = { onAction(MainAction.SelectFeedStatusFilter(it)) },
        onSelectTypeFilter = { onAction(MainAction.SelectFeedTypeFilter(it)) },
        onSearchQueryChange = { onAction(MainAction.UpdateFeedsSearchQuery(it)) },
        onToggleFilterDrawer = { showFilterDrawer = !showFilterDrawer },
        onDismissFilterDrawer = { showFilterDrawer = false },
        onToggleShowArchived = {
            onAction(MainAction.SetShowArchivedFeeds(!filterState.showArchived))
        },
        onShowArchived = { onAction(MainAction.SetShowArchivedFeeds(true)) },
        onToggleShowFinished = {
            onAction(MainAction.SetShowFinishedPodcasts(!filterState.showFinished))
        },
        onShowFinished = { onAction(MainAction.SetShowFinishedPodcasts(true)) },
        onClearFilters = { onAction(MainAction.ClearFeedsFilters) },
    )
}

@Composable
fun FeedsAndTagsTabContent(
    state: FeedsUiState,
    onAction: (MainAction) -> Unit,
    scrollState: ScrollState = rememberScrollState(),
    gridStateProvider: @Composable (FeedTypeFilter) -> LazyGridState = { filter ->
        key(filter) { rememberLazyGridState() }
    },
) {
    val filters = rememberFeedsFilterController(state = state, onAction = onAction)
    val derived =
        rememberFeedsListDerived(
            activeFeeds = state.activeFeeds,
            archivedFeeds = state.archivedFeeds,
            filterState = filters.filterState,
            sortOrder = filters.sortOrder,
        )
    val viewModePresentation =
        rememberFeedsViewModePresentation(
            derived.effectiveTypeFilter,
            state.settings.viewModeOverrides,
        )
    val activeGridState = gridStateProvider(derived.effectiveTypeFilter)
    val activeFilterCount =
        resolveFeedsActiveFilterCount(
            status = derived.effectiveStatusFilter,
            type = derived.effectiveTypeFilter,
            showArchived = filters.showArchived,
            showFinished = filters.showFinished,
            searchQuery = filters.searchQuery,
        )
    FeedsTabScaffold(
        state = state,
        derived = derived,
        filters = filters,
        viewModePresentation = viewModePresentation,
        activeFilterCount = activeFilterCount,
        scrollState = scrollState,
        gridState = activeGridState,
        onAction = onAction,
    )
}

internal fun resolveFeedsActiveFilterCount(
    status: FeedStatusFilter,
    type: FeedTypeFilter,
    showArchived: Boolean,
    searchQuery: String,
    showFinished: Boolean = false,
): Int {
    var count = 0
    if (status != FeedStatusFilter.ALL) count += 1
    if (type != FeedTypeFilter.ALL) count += 1
    if (showArchived) count += 1
    if (showFinished) count += 1
    if (searchQuery.isNotBlank()) count += 1
    return count
}

@Composable
private fun FeedsTabScaffold(
    state: FeedsUiState,
    derived: FeedsListDerived,
    filters: FeedsFilterController,
    viewModePresentation: ViewModePresentation,
    activeFilterCount: Int,
    scrollState: ScrollState,
    gridState: LazyGridState,
    onAction: (MainAction) -> Unit,
) {
    RocheRefreshableTabScaffold(
        isRefreshing = state.isManualRefreshing,
        onRefresh = { onAction(MainAction.ManualRefresh) },
        pullToRefreshTestTag = "feeds_pull_to_refresh",
        header = {
            FeedsTopHeaderBar(
                countBadgeText =
                    resolveFeedsHeaderCountText(
                        state = state,
                        derived = derived,
                        showArchived = filters.showArchived,
                        showFinished = filters.showFinished,
                        searchQuery = filters.searchQuery,
                    ),
                sortOrder = filters.sortOrder,
                showFilterDrawer = filters.showFilterDrawer,
                activeFilterCount = activeFilterCount,
                viewModePresentation = viewModePresentation,
                showBackToHome = state.settings.isUnpinnedDestination(AppTab.FEEDS),
                onBackToHome = { onAction(MainAction.SelectTab(AppTab.HOME)) },
                onSelectSortOrder = filters.onSelectSortOrder,
                onToggleFilterDrawer = filters.onToggleFilterDrawer,
                onSelectViewMode = {
                    onAction(MainAction.UpdateViewMode(viewModePresentation.scopeKey, it))
                },
                onOpenFeedLinks = { onAction(MainAction.OpenFeedLinksSheet()) },
            )
        },
        subHeader = { FeedsSubHeaderSlot(derived, filters) },
        drawer = {
            FeedsFilterDrawerSlot(
                state,
                derived,
                filters,
                activeFilterCount,
                onAction,
            )
        },
    ) {
        FeedsTabBodyContent(
            state = state,
            derived = derived,
            viewConfig = viewModePresentation.config,
            filters = filters,
            scrollState = scrollState,
            gridState = gridState,
            onAction = onAction,
        )
    }
}

@Composable
private fun FeedsSubHeaderSlot(
    derived: FeedsListDerived,
    filters: FeedsFilterController,
) {
    if (!filters.showFilterDrawer) {
        FeedsActiveFiltersBar(
            status = derived.effectiveStatusFilter,
            type = derived.effectiveTypeFilter,
            showArchived = filters.showArchived,
            showFinished = filters.showFinished,
            searchQuery = filters.searchQuery,
            onClearStatus = { filters.onSelectStatusFilter(FeedStatusFilter.ALL) },
            onClearType = { filters.onSelectTypeFilter(FeedTypeFilter.ALL) },
            onClearShowArchived = filters.onToggleShowArchived,
            onClearShowFinished = filters.onToggleShowFinished,
            onClearSearch = { filters.onSearchQueryChange("") },
            onResetAll = filters.onClearFilters,
        )
    }
}

@Composable
private fun FeedsFilterDrawerSlot(
    state: FeedsUiState,
    derived: FeedsListDerived,
    filters: FeedsFilterController,
    activeFilterCount: Int,
    onAction: (MainAction) -> Unit,
) {
    FeedsFilterDrawerSection(
        visible = filters.showFilterDrawer,
        state = state,
        derived = derived,
        archivedCount = state.archivedFeeds.size,
        showArchived = filters.showArchived,
        showFinished = filters.showFinished,
        searchQuery = filters.searchQuery,
        hasActiveFilters = activeFilterCount > 0,
        onSearchQueryChange = filters.onSearchQueryChange,
        onSelectStatus = filters.onSelectStatusFilter,
        onSelectType = filters.onSelectTypeFilter,
        onDismiss = filters.onDismissFilterDrawer,
        onToggleShowArchived = filters.onToggleShowArchived,
        onToggleShowFinished = filters.onToggleShowFinished,
        onResetFilters = filters.onClearFilters,
        onSelectTag = { tagName ->
            filters.onDismissFilterDrawer()
            onAction(MainAction.FilterByTag(tagName))
        },
    )
}

@Composable
private fun FeedsTabBodyContent(
    state: FeedsUiState,
    derived: FeedsListDerived,
    viewConfig: ViewModeConfig,
    filters: FeedsFilterController,
    scrollState: ScrollState,
    gridState: LazyGridState,
    onAction: (MainAction) -> Unit,
) {
    when {
        state.isInitialLoading && derived.visibleFeeds.isEmpty() ->
            RocheTabLoadingState(label = "Loading feeds…", testTag = "feeds_loading_state")
        derived.visibleFeeds.isEmpty() || viewConfig.mode == DisplayViewMode.LIST ->
            SubscribedFeedsCardList(
                feeds = derived.visibleFeeds,
                refreshingFeedIds = state.refreshingFeedIds,
                hasActiveFeeds = state.activeFeeds.isNotEmpty(),
                hasOngoingActiveFeeds = state.activeFeeds.size > derived.finishedPodcastCount,
                archivedCount = state.archivedFeeds.size,
                finishedPodcastCount = derived.finishedPodcastCount,
                hiddenFinishedMatchCount = derived.hiddenFinishedMatchCount,
                showArchived = filters.showArchived,
                showFinished = filters.showFinished,
                statusFilter = derived.effectiveStatusFilter,
                typeFilter = derived.effectiveTypeFilter,
                searchQuery = filters.searchQuery,
                onShowArchived = filters.onShowArchived,
                onShowFinished = filters.onShowFinished,
                onClearFilters = filters.onClearFilters,
                onAction = onAction,
                scrollState = scrollState,
            )
        else ->
            SubscribedFeedsCoverGrid(
                feeds = derived.visibleFeeds,
                refreshingFeedIds = state.refreshingFeedIds,
                config = viewConfig,
                gridState = gridState,
                hiddenFinishedMatchCount = derived.hiddenFinishedMatchCount,
                showSearchFinishedHint = filters.searchQuery.isNotBlank(),
                onShowFinished = filters.onShowFinished,
                onAction = onAction,
            )
    }
}

@Composable
private fun FeedsActiveFiltersBar(
    status: FeedStatusFilter,
    type: FeedTypeFilter,
    showArchived: Boolean,
    showFinished: Boolean,
    searchQuery: String,
    onClearStatus: () -> Unit,
    onClearType: () -> Unit,
    onClearShowArchived: () -> Unit,
    onClearShowFinished: () -> Unit,
    onClearSearch: () -> Unit,
    onResetAll: () -> Unit,
) {
    val chips = buildList {
        if (status != FeedStatusFilter.ALL) {
            add(
                ActiveFilterChipSpec(
                    label = status.label,
                    testTag = "feeds_active_status_chip",
                    onRemove = onClearStatus,
                )
            )
        }
        if (type != FeedTypeFilter.ALL) {
            add(
                ActiveFilterChipSpec(
                    label = type.label,
                    testTag = "feeds_active_type_chip",
                    onRemove = onClearType,
                )
            )
        }
        if (showFinished) {
            add(
                ActiveFilterChipSpec(
                    label = "Finished included",
                    testTag = "feeds_active_finished_chip",
                    onRemove = onClearShowFinished,
                )
            )
        }
        if (showArchived) {
            add(
                ActiveFilterChipSpec(
                    label = "Paused included",
                    testTag = "feeds_active_archived_chip",
                    onRemove = onClearShowArchived,
                )
            )
        }
        if (searchQuery.isNotBlank()) {
            add(
                ActiveFilterChipSpec(
                    label = "\"${searchQuery.trim()}\"",
                    testTag = "feeds_active_search_chip",
                    onRemove = onClearSearch,
                )
            )
        }
    }
    RocheActiveFiltersBar(chips = chips, onResetAll = onResetAll)
}

internal fun resolveFeedsHeaderCountText(
    state: FeedsUiState,
    derived: FeedsListDerived,
    showArchived: Boolean,
    showFinished: Boolean,
    searchQuery: String,
): String? {
    if (state.isInitialLoading && state.feeds.isEmpty()) return null
    val ongoingActiveCount =
        (state.activeFeeds.size - derived.finishedPodcastCount).coerceAtLeast(0)
    val finishedAllowance = if (showFinished) derived.finishedPodcastCount else 0
    val archivedAllowance = if (showArchived) state.archivedFeeds.size else 0
    val totalCount =
        if (derived.effectiveStatusFilter == FeedStatusFilter.ERRORS) {
            state.activeFeeds.size
        } else {
            ongoingActiveCount + finishedAllowance + archivedAllowance
        }
    val isFiltered =
        derived.effectiveStatusFilter != FeedStatusFilter.ALL ||
            derived.effectiveTypeFilter != FeedTypeFilter.ALL ||
            searchQuery.isNotBlank()
    return formatFeedsHeaderCount(derived.visibleFeeds.size, totalCount, isFiltered)
}

internal fun formatFeedsHeaderCount(
    visibleCount: Int,
    totalCount: Int,
    isFiltered: Boolean,
): String =
    if (isFiltered) {
        "${formatIntegerCount(visibleCount)} / ${formatIntegerCount(totalCount)}"
    } else {
        formatIntegerCount(totalCount)
    }

@Composable
private fun FeedsTopHeaderBar(
    countBadgeText: String?,
    sortOrder: FeedSortOrder,
    showFilterDrawer: Boolean,
    activeFilterCount: Int,
    viewModePresentation: ViewModePresentation,
    showBackToHome: Boolean = false,
    onBackToHome: () -> Unit = {},
    onSelectSortOrder: (FeedSortOrder) -> Unit,
    onToggleFilterDrawer: () -> Unit,
    onSelectViewMode: (ViewModeChange) -> Unit,
    onOpenFeedLinks: () -> Unit = {},
) {
    RocheTabTopHeader(
        title = "Feeds",
        badgeText = countBadgeText,
        showCastButton = false,
        onBackToHome = onBackToHome.takeIf { showBackToHome },
    ) {
        FeedsSortMenuButton(sortOrder = sortOrder, onSelectSortOrder = onSelectSortOrder)
        RocheFilterFunnelButton(
            expanded = showFilterDrawer,
            activeCount = activeFilterCount,
            contentDescription = "Filter Feeds & Tags",
            onClick = onToggleFilterDrawer,
            modifier = Modifier.testTag("feeds_filter_btn"),
        )
        ViewModeMenuButton(
            config = viewModePresentation.config,
            defaultConfig = viewModePresentation.defaultConfig,
            aspectBucket = viewModePresentation.aspectBucket,
            onViewModeChange = onSelectViewMode,
            testTagPrefix = "feeds_view_mode",
        )
        FeedsOverflowMenuButton(onOpenFeedLinks = onOpenFeedLinks)
    }
}

@Composable
private fun FeedsOverflowMenuButton(onOpenFeedLinks: () -> Unit) {
    val colors = LocalRocheColors.current
    var expanded by rememberSaveable { mutableStateOf(false) }
    Box {
        FeedsBarToolButton(
            contentDescription = "More feed options",
            active = expanded,
            onClick = { expanded = true },
            modifier = Modifier.testTag("feeds_overflow_btn"),
        ) {
            MoreDotsIcon(
                tint = if (expanded) colors.accentBlue else colors.textSecondary,
                size = 16.dp,
            )
        }
        RocheDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            RocheSelectMenuItem(
                label = "Linked Feeds",
                selected = false,
                fontSize = 13.sp,
                onClick = {
                    expanded = false
                    onOpenFeedLinks()
                },
                modifier = Modifier.testTag("feeds_linked_feeds_menu_item"),
            )
        }
    }
}

@Composable
private fun FeedsSortMenuButton(
    sortOrder: FeedSortOrder,
    onSelectSortOrder: (FeedSortOrder) -> Unit,
) {
    val colors = LocalRocheColors.current
    var expanded by rememberSaveable { mutableStateOf(false) }
    val active = expanded || sortOrder != FeedSortOrder.MOST_CONSUMED

    Box {
        FeedsBarToolButton(
            contentDescription = "Sort Feeds (${sortOrder.label})",
            active = active,
            onClick = { expanded = true },
            modifier = Modifier.testTag("feeds_sort_btn"),
        ) {
            SortArrowsIcon(
                tint = if (active) colors.accentBlue else colors.textSecondary,
                size = 16.dp,
            )
        }
        RocheDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            FeedSortOrder.entries.forEach { option ->
                RocheSelectMenuItem(
                    label = option.label,
                    selected = sortOrder == option,
                    fontSize = 13.sp,
                    onClick = {
                        expanded = false
                        onSelectSortOrder(option)
                    },
                    modifier = Modifier.testTag(option.menuTag),
                )
            }
        }
    }
}

@Composable
private fun FeedsBarToolButton(
    contentDescription: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Control
    val bg = if (active) colors.accentBlue.copy(alpha = 0.16f) else Color.Transparent

    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .clip(shape)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    this.contentDescription = contentDescription
                },
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(32.dp).clip(shape).background(bg).clearAndSetSemantics {},
        ) {
            content()
        }
    }
}

@Composable
private fun FeedsFilterDrawerSection(
    visible: Boolean,
    state: FeedsUiState,
    derived: FeedsListDerived,
    archivedCount: Int,
    showArchived: Boolean,
    showFinished: Boolean,
    searchQuery: String,
    hasActiveFilters: Boolean,
    onSearchQueryChange: (String) -> Unit,
    onSelectStatus: (FeedStatusFilter) -> Unit,
    onSelectType: (FeedTypeFilter) -> Unit,
    onDismiss: () -> Unit,
    onToggleShowArchived: () -> Unit,
    onToggleShowFinished: () -> Unit,
    onResetFilters: () -> Unit,
    onSelectTag: (String?) -> Unit,
) {
    RocheFilterDrawerPanel(
        visible = visible,
        hasActiveFilters = hasActiveFilters,
        onResetFilters = onResetFilters,
        onDismiss = onDismiss,
        testTag = "feeds_filter_drawer",
    ) {
        RocheInlineFilterBar(
            query = searchQuery,
            placeholder = "Filter feeds by title or URL…",
            inputTestTag = "feeds_search_input",
            clearTestTag = "feeds_search_clear_btn",
            onQueryChange = onSearchQueryChange,
        )
        FeedsDrawerStatusAndTypeSections(
            derived = derived,
            onSelectStatus = onSelectStatus,
            onSelectType = onSelectType,
        )
        val showFinishedChip = derived.finishedPodcastCount > 0 || showFinished
        val showArchivedChip = archivedCount > 0 || showArchived
        if (showFinishedChip || showArchivedChip) {
            RocheFilterSection(title = "Visibility") {
                if (showFinishedChip) {
                    FilterChipPill(
                        label =
                            "$LABEL_SHOW_FINISHED (${formatIntegerCount(derived.finishedPodcastCount)})",
                        selected = showFinished,
                        onClick = onToggleShowFinished,
                        role = Role.Checkbox,
                        modifier = Modifier.testTag("feeds_show_finished_chip"),
                    )
                }
                if (showArchivedChip) {
                    FilterChipPill(
                        label = "Show paused (${formatIntegerCount(archivedCount)})",
                        selected = showArchived,
                        onClick = onToggleShowArchived,
                        role = Role.Checkbox,
                        modifier = Modifier.testTag("feeds_show_archived_chip"),
                    )
                }
            }
        }
        if (state.tags.isNotEmpty()) {
            FeedsDrawerTagFilterSection(
                tags = state.tags,
                selectedTag = state.selectedTag,
                onSelectTag = onSelectTag,
            )
        }
    }
}

@Composable
private fun FeedsDrawerStatusAndTypeSections(
    derived: FeedsListDerived,
    onSelectStatus: (FeedStatusFilter) -> Unit,
    onSelectType: (FeedTypeFilter) -> Unit,
) {
    RocheFilterSection(title = "Status") {
        derived.availableStatusFilters.forEach { filter ->
            val label =
                if (filter == FeedStatusFilter.ERRORS) {
                    "${filter.label} (${derived.failingCount})"
                } else {
                    filter.label
                }
            FilterChipPill(
                label = label,
                selected = derived.effectiveStatusFilter == filter,
                role = Role.RadioButton,
                onClick = { onSelectStatus(filter) },
                modifier = Modifier.testTag("feeds_filter_tab_${filter.name.lowercase()}"),
            )
        }
    }
    if (
        derived.availableTypeFilters.size > 2 || derived.effectiveTypeFilter != FeedTypeFilter.ALL
    ) {
        RocheFilterSection(title = "Type") {
            derived.availableTypeFilters.forEach { typeFilter ->
                FilterChipPill(
                    label = typeFilter.label,
                    selected = derived.effectiveTypeFilter == typeFilter,
                    role = Role.RadioButton,
                    onClick = { onSelectType(typeFilter) },
                    modifier = Modifier.testTag("feeds_type_tab_${typeFilter.name.lowercase()}"),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FeedsDrawerTagFilterSection(
    tags: List<TagItem>,
    selectedTag: String?,
    onSelectTag: (String?) -> Unit,
) {
    val colors = LocalRocheColors.current
    Spacer(modifier = Modifier.height(2.dp))
    Text(
        text = "FILTER INBOX BY TAG",
        color = colors.textMuted,
        fontWeight = FontWeight.Medium,
        fontSize = 10.5.sp,
        letterSpacing = 0.8.sp,
    )
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        tags.forEach { tag ->
            val isSelected = selectedTag == tag.name
            FilterChipPill(
                label = "#${tag.name} (${tag.unreadCount})",
                selected = isSelected,
                onClick = { onSelectTag(if (isSelected) null else tag.name) },
            )
        }
    }
}

internal fun resolveFeedStatusFilters(failingCount: Int): List<FeedStatusFilter> = buildList {
    add(FeedStatusFilter.ALL)
    add(FeedStatusFilter.UNREAD)
    if (failingCount > 0) add(FeedStatusFilter.ERRORS)
}

internal fun resolveFeedTypeFilters(feeds: List<FeedItem>): List<FeedTypeFilter> = buildList {
    add(FeedTypeFilter.ALL)
    val types = feeds.mapTo(mutableSetOf()) { it.feedType }
    if (FeedType.RSS in types) add(FeedTypeFilter.RSS)
    if (FeedType.PODCAST in types) add(FeedTypeFilter.PODCAST)
    if (FeedType.YOUTUBE in types) add(FeedTypeFilter.YOUTUBE)
    if (FeedType.ARXIV in types) add(FeedTypeFilter.ARXIV)
}

@Composable
private fun SubscribedFeedsCardList(
    feeds: List<FeedItem>,
    refreshingFeedIds: Set<String>,
    hasActiveFeeds: Boolean,
    hasOngoingActiveFeeds: Boolean,
    archivedCount: Int,
    finishedPodcastCount: Int,
    hiddenFinishedMatchCount: Int,
    showArchived: Boolean,
    showFinished: Boolean,
    statusFilter: FeedStatusFilter,
    typeFilter: FeedTypeFilter,
    searchQuery: String,
    onShowArchived: () -> Unit,
    onShowFinished: () -> Unit,
    onClearFilters: () -> Unit,
    onAction: (MainAction) -> Unit,
    scrollState: ScrollState = rememberScrollState(),
) {
    val sections = remember(feeds) { partitionFeedSections(feeds) }
    Column(
        modifier =
            Modifier.fillMaxSize()
                .verticalScroll(scrollState)
                .padding(
                    start = 14.dp,
                    end = 14.dp,
                    top = 14.dp,
                    bottom = STACKED_FAB_LIST_BOTTOM_PADDING,
                ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (feeds.isEmpty()) {
            FeedsEmptyState(
                hasActiveFeeds = hasActiveFeeds,
                hasOngoingActiveFeeds = hasOngoingActiveFeeds,
                archivedCount = archivedCount,
                finishedPodcastCount = finishedPodcastCount,
                hiddenFinishedMatchCount = hiddenFinishedMatchCount,
                showArchived = showArchived,
                showFinished = showFinished,
                statusFilter = statusFilter,
                typeFilter = typeFilter,
                searchQuery = searchQuery,
                onShowArchived = onShowArchived,
                onShowFinished = onShowFinished,
                onClearFilters = onClearFilters,
            )
        } else {
            SubscribedFeedsCardSections(
                sections = sections,
                refreshingFeedIds = refreshingFeedIds,
                showSearchFinishedHint = searchQuery.isNotBlank() && hiddenFinishedMatchCount > 0,
                hiddenFinishedMatchCount = hiddenFinishedMatchCount,
                onShowFinished = onShowFinished,
                onAction = onAction,
            )
        }
    }
}

@Composable
private fun SubscribedFeedsCardSections(
    sections: FeedSections,
    refreshingFeedIds: Set<String>,
    showSearchFinishedHint: Boolean,
    hiddenFinishedMatchCount: Int,
    onShowFinished: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    if (sections.ongoing.isNotEmpty()) {
        ActiveFeedsCardSection(
            feeds = sections.ongoing,
            refreshingFeedIds = refreshingFeedIds,
            onAction = onAction,
        )
    }
    if (sections.finished.isNotEmpty()) {
        FinishedPodcastsCardSection(
            feeds = sections.finished,
            refreshingFeedIds = refreshingFeedIds,
            onAction = onAction,
        )
    }
    if (sections.archived.isNotEmpty()) {
        ArchivedFeedsCardSection(feeds = sections.archived, onAction = onAction)
    }
    if (showSearchFinishedHint) {
        FeedsHiddenFinishedSearchHint(
            hiddenCount = hiddenFinishedMatchCount,
            onShowFinished = onShowFinished,
        )
    }
}

@Composable
private fun ActiveFeedsCardSection(
    feeds: List<FeedItem>,
    refreshingFeedIds: Set<String>,
    onAction: (MainAction) -> Unit,
) {
    RocheSurfaceCard {
        feeds.forEachIndexed { index, feed ->
            if (index > 0) {
                RocheHairlineDivider(modifier = Modifier.padding(start = 52.dp))
            }
            SubscribedFeedRow(
                feed = feed,
                isRefreshing = feed.id in refreshingFeedIds,
                onClick = { onAction(MainAction.FilterByFeed(feed.id)) },
                onOpenMenu = { onAction(MainAction.OpenFeedContextSheet(feed.id)) },
                onRefresh = { onAction(MainAction.RefreshFeed(feed.id)) },
            )
        }
    }
}

@Composable
private fun FeedsListSectionHeader(
    title: String,
    count: Int,
    testTag: String,
) {
    val colors = LocalRocheColors.current
    Text(
        text = "$title (${formatIntegerCount(count)})",
        color = colors.textMuted,
        fontSize = 10.5.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.8.sp,
        modifier = Modifier.padding(horizontal = 4.dp).semantics { heading() }.testTag(testTag),
    )
}

@Composable
private fun FinishedPodcastsCardSection(
    feeds: List<FeedItem>,
    refreshingFeedIds: Set<String>,
    onAction: (MainAction) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FeedsListSectionHeader(
            title = "FINISHED PODCASTS",
            count = feeds.size,
            testTag = "finished_podcasts_section_header",
        )
        ActiveFeedsCardSection(
            feeds = feeds,
            refreshingFeedIds = refreshingFeedIds,
            onAction = onAction,
        )
    }
}

@Composable
internal fun FeedsHiddenFinishedSearchHint(
    hiddenCount: Int,
    onShowFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val hintText =
        if (hiddenCount == 1) {
            "1 finished podcast also matches"
        } else {
            "${formatIntegerCount(hiddenCount)} finished podcasts also match"
        }
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = hintText,
            color = colors.textMuted,
            fontSize = 12.sp,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
        )
        HeaderActionButton(
            label = LABEL_SHOW_FINISHED,
            onClick = onShowFinished,
            modifier = Modifier.testTag("feeds_search_show_finished_btn"),
        )
    }
}

@Composable
private fun ArchivedFeedsCardSection(
    feeds: List<FeedItem>,
    onAction: (MainAction) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FeedsListSectionHeader(
            title = "PAUSED FEEDS",
            count = feeds.size,
            testTag = "archived_feeds_section_header",
        )
        RocheSurfaceCard {
            feeds.forEachIndexed { index, feed ->
                if (index > 0) {
                    RocheHairlineDivider(modifier = Modifier.padding(start = 52.dp))
                }
                ArchivedFeedRow(
                    feed = feed,
                    onClick = { onAction(MainAction.FilterByFeed(feed.id)) },
                    onOpenMenu = { onAction(MainAction.OpenFeedContextSheet(feed.id)) },
                    onUnarchive = { onAction(MainAction.ToggleFeedArchive(feed.id)) },
                )
            }
        }
    }
}

internal fun resolveFeedsEmptyMessage(
    hasActiveFeeds: Boolean,
    archivedCount: Int,
    showArchived: Boolean,
    statusFilter: FeedStatusFilter,
    typeFilter: FeedTypeFilter,
    searchQuery: String,
    finishedPodcastCount: Int = 0,
    hiddenFinishedMatchCount: Int = 0,
    showFinished: Boolean = false,
    hasOngoingActiveFeeds: Boolean = hasActiveFeeds,
): String =
    when {
        !hasActiveFeeds && archivedCount == 0 ->
            "No subscribed feeds yet. Tap + to subscribe to RSS, Podcasts, YouTube, or arXiv."
        searchQuery.isNotBlank() ->
            resolveFeedsEmptySearchMessage(
                searchQuery = searchQuery,
                hiddenFinishedMatchCount = hiddenFinishedMatchCount,
                showArchived = showArchived,
            )
        statusFilter != FeedStatusFilter.ALL ->
            resolveFeedsEmptyStatusMessage(statusFilter, typeFilter)
        else ->
            resolveFeedsEmptyDefaultMessage(
                hasActiveFeeds = hasActiveFeeds,
                hasOngoingActiveFeeds = hasOngoingActiveFeeds,
                archivedCount = archivedCount,
                showArchived = showArchived,
                finishedPodcastCount = finishedPodcastCount,
                hiddenFinishedMatchCount = hiddenFinishedMatchCount,
                showFinished = showFinished,
                typeFilter = typeFilter,
            )
    }

private fun resolveFeedsEmptySearchMessage(
    searchQuery: String,
    hiddenFinishedMatchCount: Int,
    showArchived: Boolean,
): String {
    val trimmed = searchQuery.trim()
    if (hiddenFinishedMatchCount <= 0) return "No feeds matched \"$trimmed\"."
    val scope = if (showArchived) "visible" else "active"
    val matchPhrase =
        if (hiddenFinishedMatchCount == 1) {
            "1 finished podcast matches"
        } else {
            "${formatIntegerCount(hiddenFinishedMatchCount)} finished podcasts match"
        }
    return "No $scope feeds matched \"$trimmed\". $matchPhrase."
}

private fun resolveFeedsEmptyStatusMessage(
    statusFilter: FeedStatusFilter,
    typeFilter: FeedTypeFilter,
): String =
    when (statusFilter) {
        FeedStatusFilter.UNREAD ->
            if (typeFilter == FeedTypeFilter.ALL) {
                "No feeds with new items."
            } else {
                "No ${typeFilter.emptyStateNoun} feeds with new items."
            }
        FeedStatusFilter.ERRORS ->
            if (typeFilter == FeedTypeFilter.ALL) {
                "All active feeds are healthy."
            } else {
                "No ${typeFilter.emptyStateNoun} feeds with errors."
            }
        FeedStatusFilter.ALL -> "No matching feeds."
    }

private fun resolveFeedsEmptyDefaultMessage(
    hasActiveFeeds: Boolean,
    hasOngoingActiveFeeds: Boolean,
    archivedCount: Int,
    showArchived: Boolean,
    finishedPodcastCount: Int,
    hiddenFinishedMatchCount: Int,
    showFinished: Boolean,
    typeFilter: FeedTypeFilter,
): String {
    val hasHiddenPaused = archivedCount > 0 && !showArchived
    val hasHiddenFinishedAll = !hasOngoingActiveFeeds && finishedPodcastCount > 0 && !showFinished
    return when {
        typeFilter == FeedTypeFilter.PODCAST && hiddenFinishedMatchCount > 0 ->
            formatHiddenPodcastsOnlyMessage(hiddenFinishedMatchCount)
        typeFilter != FeedTypeFilter.ALL -> "No ${typeFilter.emptyStateNoun} feeds."
        !hasActiveFeeds && hasHiddenPaused ->
            "No active feeds. Enable Show paused in Filter to view paused feeds."
        hasHiddenFinishedAll && hasHiddenPaused ->
            "No ongoing feeds. Enable Show finished or Show paused in Filter to view hidden feeds."
        hasHiddenFinishedAll -> formatAllSubscribedPodcastsFinishedMessage(finishedPodcastCount)
        else -> "No matching feeds."
    }
}

private fun formatHiddenPodcastsOnlyMessage(hiddenCount: Int): String =
    if (hiddenCount == 1) {
        "No ongoing podcasts. 1 finished podcast is hidden."
    } else {
        "No ongoing podcasts. ${formatIntegerCount(hiddenCount)} finished podcasts are hidden."
    }

private fun formatAllSubscribedPodcastsFinishedMessage(finishedCount: Int): String =
    if (finishedCount == 1) {
        "Your subscribed podcast is finished. Enable Show finished in Filter to view it."
    } else {
        "All ${formatIntegerCount(finishedCount)} subscribed podcasts are finished. " +
            "Enable Show finished in Filter to view them."
    }

@Composable
private fun FeedsEmptyState(
    hasActiveFeeds: Boolean,
    hasOngoingActiveFeeds: Boolean,
    archivedCount: Int,
    finishedPodcastCount: Int,
    hiddenFinishedMatchCount: Int,
    showArchived: Boolean,
    showFinished: Boolean,
    statusFilter: FeedStatusFilter,
    typeFilter: FeedTypeFilter,
    searchQuery: String,
    onShowArchived: () -> Unit,
    onShowFinished: () -> Unit,
    onClearFilters: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val hasActiveFilter =
        statusFilter != FeedStatusFilter.ALL ||
            typeFilter != FeedTypeFilter.ALL ||
            searchQuery.isNotBlank()
    val showFinishedCta = hiddenFinishedMatchCount > 0
    val showArchivedCta =
        !hasOngoingActiveFeeds && archivedCount > 0 && !showArchived && !hasActiveFilter
    val emptyMessage =
        resolveFeedsEmptyMessage(
            hasActiveFeeds = hasActiveFeeds,
            archivedCount = archivedCount,
            showArchived = showArchived,
            statusFilter = statusFilter,
            typeFilter = typeFilter,
            searchQuery = searchQuery,
            finishedPodcastCount = finishedPodcastCount,
            hiddenFinishedMatchCount = hiddenFinishedMatchCount,
            showFinished = showFinished,
            hasOngoingActiveFeeds = hasOngoingActiveFeeds,
        )
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp, horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = emptyMessage,
            color = colors.textMuted,
            fontSize = 13.sp,
            textAlign = TextAlign.Center,
        )
        FeedsEmptyStateActions(
            showFinishedCta = showFinishedCta,
            hiddenFinishedMatchCount = hiddenFinishedMatchCount,
            showArchivedCta = showArchivedCta,
            archivedCount = archivedCount,
            hasActiveFilter = hasActiveFilter,
            onShowFinished = onShowFinished,
            onShowArchived = onShowArchived,
            onClearFilters = onClearFilters,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FeedsEmptyStateActions(
    showFinishedCta: Boolean,
    hiddenFinishedMatchCount: Int,
    showArchivedCta: Boolean,
    archivedCount: Int,
    hasActiveFilter: Boolean,
    onShowFinished: () -> Unit,
    onShowArchived: () -> Unit,
    onClearFilters: () -> Unit,
) {
    if (!showFinishedCta && !showArchivedCta && !hasActiveFilter) return
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (showFinishedCta) {
            HeaderActionButton(
                label = "$LABEL_SHOW_FINISHED (${formatIntegerCount(hiddenFinishedMatchCount)})",
                onClick = onShowFinished,
                modifier = Modifier.testTag("empty_show_finished_btn"),
            )
        }
        if (showArchivedCta) {
            HeaderActionButton(
                label = "Show paused (${formatIntegerCount(archivedCount)})",
                onClick = onShowArchived,
                modifier = Modifier.testTag("empty_show_archived_btn"),
            )
        }
        if (hasActiveFilter) {
            HeaderActionButton(
                label = "Clear filters",
                onClick = onClearFilters,
                modifier = Modifier.testTag("feeds_empty_clear_filters_btn"),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ArchivedFeedRow(
    feed: FeedItem,
    onClick: () -> Unit,
    onOpenMenu: () -> Unit,
    onUnarchive: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val subtitle = formatFeedRowSubtitle(feed = feed, includeUnread = true)
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = onOpenMenu,
                    onLongClickLabel = "More feed actions",
                )
                .semantics { role = Role.Button }
                .padding(start = 12.dp, end = 4.dp, top = 10.dp, bottom = 10.dp)
                .testTag("archived_feed_row_${feed.id}"),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FeedRowIdentityBlock(
            feed = feed,
            titleColor = colors.textSecondary,
            subtitle = subtitle,
            errorText = null,
            isArchived = true,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            HeaderActionButton(
                label = "Resume",
                onClick = onUnarchive,
                modifier = Modifier.testTag("unarchive_feed_${feed.id}"),
            )
            RocheIconActionButton(
                contentDescription = "Feed options for ${stripInlineMathDelimiters(feed.title)}",
                onClick = onOpenMenu,
                outlined = false,
                modifier = Modifier.testTag("feed_more_${feed.id}"),
            ) {
                MoreDotsIcon(tint = colors.textSecondary, size = 18.dp)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SubscribedFeedRow(
    feed: FeedItem,
    isRefreshing: Boolean,
    onClick: () -> Unit,
    onOpenMenu: () -> Unit,
    onRefresh: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = onOpenMenu,
                    onLongClickLabel = "More feed actions",
                )
                .semantics { role = Role.Button }
                .padding(start = 12.dp, end = 4.dp, top = 10.dp, bottom = 10.dp)
                .testTag("feed_row_${feed.id}"),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FeedRowIdentityBlock(
            feed = feed,
            titleColor = colors.textPrimary,
            subtitle = formatFeedRowSubtitle(feed = feed, includeUnread = false),
            errorText = feed.lastError?.takeIf { feed.hasPollError },
            isArchived = false,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
        )
        SubscribedFeedTrailingActions(
            feed = feed,
            isRefreshing = isRefreshing,
            onRefresh = onRefresh,
            onOpenMenu = onOpenMenu,
        )
    }
}

@Composable
private fun FeedRowIdentityBlock(
    feed: FeedItem,
    titleColor: Color,
    subtitle: String,
    errorText: String?,
    isArchived: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val headlineFamily = currentHeadlineFontFamily()
    val cleanFeedTitle = remember(feed.title) { stripInlineMathDelimiters(feed.title) }
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        FeedListAvatar(
            feed = feed,
            coverSize = 36.dp,
            fallbackFaviconSize = 28.dp,
        )
        Spacer(modifier = Modifier.width(11.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = cleanFeedTitle,
                color = titleColor,
                fontFamily = headlineFamily,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FeedRowMetadataBadges(feed = feed, isArchived = isArchived)
                Text(
                    text = subtitle,
                    color = colors.textMuted,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!errorText.isNullOrBlank()) {
                Text(
                    text = errorText,
                    color = colors.accentIndianRed,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun FeedRowMetadataBadges(feed: FeedItem, isArchived: Boolean) {
    if (isArchived) {
        PausedFeedBadge()
    } else {
        FeedKindBadge(feedType = feed.feedType)
        if (feed.isFinishedPodcast) {
            FinishedFeedBadge(modifier = Modifier.testTag("feed_finished_badge_${feed.id}"))
        }
    }
    if (!feed.showInInbox) {
        HiddenFromInboxBadge(modifier = Modifier.testTag("feed_hidden_from_inbox_badge_${feed.id}"))
    }
}

@Composable
private fun FeedKindBadge(feedType: FeedType) {
    val colors = LocalRocheColors.current
    val spec =
        when (feedType) {
            FeedType.PODCAST -> "Podcast" to colors.accentVerdigris
            FeedType.YOUTUBE -> "YouTube" to colors.accentIndianRed
            FeedType.ARXIV -> "arXiv" to colors.accentBlue
            FeedType.RSS,
            FeedType.SAVED -> return
        }
    val (label, tint) = spec
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.clip(RocheShapes.Pill)
                .background(tint.copy(alpha = 0.12f))
                .padding(horizontal = 5.dp, vertical = 1.dp),
    ) {
        Text(
            text = label,
            color = tint,
            fontFamily = FontFamily.Monospace,
            fontSize = 9.5.sp,
            lineHeight = 13.sp,
            fontWeight = FontWeight.Normal,
            maxLines = 1,
        )
    }
}

@Composable
internal fun SubscribedFeedTrailingActions(
    feed: FeedItem,
    isRefreshing: Boolean = false,
    onRefresh: () -> Unit,
    onOpenMenu: (() -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    Row(
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (feed.unreadCount > 0) {
            Box(
                modifier =
                    Modifier.clip(RocheShapes.Pill)
                        .background(colors.accentBlue.copy(alpha = 0.16f))
                        .padding(horizontal = 7.dp, vertical = 2.dp)
            ) {
                Text(
                    text = feed.unreadCount.toString(),
                    color = colors.accentBlue,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Normal,
                )
            }
        }
        val cleanFeedTitle = remember(feed.title) { stripInlineMathDelimiters(feed.title) }
        RocheIconActionButton(
            contentDescription =
                if (isRefreshing) "Refreshing $cleanFeedTitle" else "Refresh $cleanFeedTitle",
            onClick = { if (!isRefreshing) onRefresh() },
            outlined = false,
            modifier = Modifier.testTag("refresh_feed_${feed.id}"),
        ) {
            if (isRefreshing) {
                CircularProgressIndicator(
                    modifier = Modifier.size(15.dp),
                    strokeWidth = 1.8.dp,
                    color = colors.accentBlue,
                )
            } else {
                RefreshIcon(tint = colors.textMuted, size = 16.dp)
            }
        }
        if (onOpenMenu != null) {
            RocheIconActionButton(
                contentDescription = "Feed options for $cleanFeedTitle",
                onClick = onOpenMenu,
                outlined = false,
                modifier = Modifier.testTag("feed_more_${feed.id}"),
            ) {
                MoreDotsIcon(tint = colors.textSecondary, size = 18.dp)
            }
        }
    }
}
