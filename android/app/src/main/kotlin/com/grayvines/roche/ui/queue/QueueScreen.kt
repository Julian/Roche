package com.grayvines.roche.ui.queue

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.extractFoundInSources
import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.catalog.WantQueueSort
import com.grayvines.roche.data.catalog.computeRankedKindCounts
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.DisplayViewMode
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ViewModeChange
import com.grayvines.roche.model.ViewModeOverride
import com.grayvines.roche.model.computeArtworkCoverage
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.catalog.CatalogEntryContextTarget
import com.grayvines.roche.ui.components.ActiveFilterChipSpec
import com.grayvines.roche.ui.components.CatalogCoverThumbnail
import com.grayvines.roche.ui.components.FilterChipPill
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.MoreDotsIcon
import com.grayvines.roche.ui.components.RocheActiveFiltersBar
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheCatalogEntryRow
import com.grayvines.roche.ui.components.RocheDropdownMenu
import com.grayvines.roche.ui.components.RocheEmptyStateCard
import com.grayvines.roche.ui.components.RocheFilterDrawerPanel
import com.grayvines.roche.ui.components.RocheFilterFunnelButton
import com.grayvines.roche.ui.components.RocheFilterSection
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheInlineFilterBar
import com.grayvines.roche.ui.components.RocheMetaPill
import com.grayvines.roche.ui.components.RocheRefreshableTabScaffold
import com.grayvines.roche.ui.components.RocheSelectMenuItem
import com.grayvines.roche.ui.components.RocheTabLoadingState
import com.grayvines.roche.ui.components.RocheTabTopHeader
import com.grayvines.roche.ui.components.STACKED_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.ViewModePresentation
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.components.lazyGroupedCardRow
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.components.resolveCatalogEntryOpenAction
import com.grayvines.roche.ui.components.resolveVideoOpenCallback
import com.grayvines.roche.ui.components.shouldIncludeLocalOfflineCover
import com.grayvines.roche.ui.home.InProgressRowDispatcher
import com.grayvines.roche.ui.reader.formatFoundInQueueSummary
import com.grayvines.roche.ui.shell.InProgressItem
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.QueueUiState
import com.grayvines.roche.ui.shell.isUnpinnedDestination
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import java.util.Locale

private data class QueuePaneModel(
    val state: QueueUiState,
    val activeQueue: CatalogListSummary?,
    val totalLoadedCount: Int,
    val visibleEntries: List<RankedCatalogEntry>,
    val visibleInProgressItems: List<InProgressItem>,
    val kindCounts: List<Pair<EntryKind, Int>>,
    val viewPresentation: ViewModePresentation?,
    val viewModeMenuExpanded: Boolean,
    val selectedKind: EntryKind?,
    val selectedSort: WantQueueSort,
    val filterQuery: String,
    val activeAudioEntryId: String?,
    val isAudioPlaying: Boolean,
    val onSelectKind: (EntryKind?) -> Unit,
    val onClearFilters: () -> Unit,
    val onViewModeMenuExpandedChange: (Boolean) -> Unit,
    val onSelectViewMode: (ViewModeChange) -> Unit,
    val onAction: (MainAction) -> Unit,
    val onOpenExternalUrl: (String) -> Unit,
    val onImportDocument: () -> Unit = {},
)

@Composable
fun QueueTabContent(
    state: QueueUiState,
    onAction: (MainAction) -> Unit,
    listState: LazyListState = rememberLazyListState(),
    gridState: LazyGridState = rememberLazyGridState(),
    gridStateProvider: ((String?) -> LazyGridState)? = null,
    activeAudioEntryId: String? = null,
    isAudioPlaying: Boolean = false,
    onOpenExternalUrl: (String) -> Unit = {},
    onImportDocument: () -> Unit = {},
) {
    val queues = state.catalog.wantQueues
    val activeQueue =
        remember(queues) {
            queues.firstOrNull { it.collectionId == WANT_TO_READ_COLLECTION_ID }
                ?: queues.firstOrNull()
        }
    var selectedSort by rememberSaveable { mutableStateOf(WantQueueSort.RECENTLY_ADDED) }
    var isFilterBarOpen by rememberSaveable { mutableStateOf(false) }
    var filterQuery by rememberSaveable { mutableStateOf("") }
    var selectedKindWire by rememberSaveable { mutableStateOf<String?>(null) }
    var viewModeMenuExpanded by rememberSaveable { mutableStateOf(false) }
    DisposableEffect(Unit) { onDispose { viewModeMenuExpanded = false } }
    val pane =
        rememberQueuePaneModel(
            state = state,
            activeQueue = activeQueue,
            selectedSort = selectedSort,
            filterQuery = filterQuery,
            selectedKindWire = selectedKindWire,
            viewModeMenuExpanded = viewModeMenuExpanded,
            activeAudioEntryId = activeAudioEntryId,
            isAudioPlaying = isAudioPlaying,
            onSelectKind = { selectedKindWire = it?.wireValue },
            onClearFilters = {
                filterQuery = ""
                selectedKindWire = null
            },
            onViewModeMenuExpandedChange = { viewModeMenuExpanded = it },
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
            onImportDocument = onImportDocument,
        )
    val activeGridState =
        gridStateProvider?.invoke(pane.selectedKind?.wireValue)
            ?: if (pane.selectedKind == null) {
                gridState
            } else {
                remember(pane.selectedKind) { LazyGridState() }
            }
    QueueTabScaffold(
        pane = pane,
        isFilterBarOpen = isFilterBarOpen,
        listState = listState,
        gridState = activeGridState,
        onSelectSort = { selectedSort = it },
        onToggleFilter = { isFilterBarOpen = !isFilterBarOpen },
        onDismissFilter = { isFilterBarOpen = false },
        onFilterQueryChange = { filterQuery = it },
    )
}

@Composable
private fun rememberQueuePaneModel(
    state: QueueUiState,
    activeQueue: CatalogListSummary?,
    selectedSort: WantQueueSort,
    filterQuery: String,
    selectedKindWire: String?,
    viewModeMenuExpanded: Boolean,
    activeAudioEntryId: String?,
    isAudioPlaying: Boolean,
    onSelectKind: (EntryKind?) -> Unit,
    onClearFilters: () -> Unit,
    onViewModeMenuExpandedChange: (Boolean) -> Unit,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onImportDocument: () -> Unit,
): QueuePaneModel {
    val entries = resolveLoadedWantQueueEntries(activeQueue, state.activeWantQueue)
    val kindCounts =
        remember(activeQueue, state.activeWantQueue, entries) {
            resolveWantQueueKindCounts(activeQueue, state.activeWantQueue, entries)
        }
    val effectiveKind =
        remember(selectedKindWire, kindCounts) {
            resolveEffectiveWantKind(selectedKindWire, kindCounts)
        }
    val effectiveCoverage =
        rememberEffectiveWantArtworkCoverage(
            activeQueue = activeQueue,
            wantState = state.activeWantQueue,
            entries = entries,
            effectiveKind = effectiveKind,
        )
    val viewPresentation =
        rememberWantQueueViewPresentation(
            activeQueue,
            kindCounts,
            effectiveCoverage,
            effectiveKind,
            state.settings.viewModeOverrides,
        )
    val visibleEntries =
        rememberVisibleWantQueueEntries(entries, selectedSort, filterQuery, effectiveKind, state)
    val visibleInProgressItems = rememberVisibleInProgressItems(filterQuery, effectiveKind, state)
    return QueuePaneModel(
        state = state,
        activeQueue = activeQueue,
        totalLoadedCount = entries.size,
        visibleEntries = visibleEntries,
        visibleInProgressItems = visibleInProgressItems,
        kindCounts = kindCounts,
        viewPresentation = viewPresentation,
        viewModeMenuExpanded = viewModeMenuExpanded,
        selectedKind = effectiveKind,
        selectedSort = selectedSort,
        filterQuery = filterQuery,
        activeAudioEntryId = activeAudioEntryId,
        isAudioPlaying = isAudioPlaying,
        onSelectKind = onSelectKind,
        onClearFilters = onClearFilters,
        onViewModeMenuExpandedChange = onViewModeMenuExpandedChange,
        onSelectViewMode = { change ->
            viewPresentation?.let { vp ->
                onAction(MainAction.UpdateViewMode(vp.scopeKey, change))
            }
        },
        onAction = onAction,
        onOpenExternalUrl = onOpenExternalUrl,
        onImportDocument = onImportDocument,
    )
}

@Composable
private fun rememberEffectiveWantArtworkCoverage(
    activeQueue: CatalogListSummary?,
    wantState: CatalogCollectionUiState,
    entries: List<RankedCatalogEntry>,
    effectiveKind: EntryKind?,
): Float {
    val unfilteredCoverage = rememberStableWantQueueArtworkCoverage(activeQueue, wantState, entries)
    return remember(effectiveKind, entries, unfilteredCoverage) {
        if (effectiveKind != null) {
            computeArtworkCoverage(
                entries.filter { it.entry.kind == effectiveKind }.map { it.entry.thumbnailUrl }
            )
        } else {
            unfilteredCoverage
        }
    }
}

@Composable
private fun rememberWantQueueViewPresentation(
    activeQueue: CatalogListSummary?,
    kindCounts: List<Pair<EntryKind, Int>>,
    effectiveArtworkCoverage: Float,
    effectiveKind: EntryKind?,
    overrides: Map<String, ViewModeOverride>,
): ViewModePresentation? =
    remember(activeQueue, kindCounts, effectiveArtworkCoverage, effectiveKind, overrides) {
        resolveWantQueueViewPresentation(
            queue = activeQueue,
            kindCounts = kindCounts,
            effectiveArtworkCoverage = effectiveArtworkCoverage,
            overrides = overrides,
            selectedKind = effectiveKind,
        )
    }

@Composable
private fun rememberVisibleWantQueueEntries(
    entries: List<RankedCatalogEntry>,
    selectedSort: WantQueueSort,
    filterQuery: String,
    effectiveKind: EntryKind?,
    state: QueueUiState,
): List<RankedCatalogEntry> =
    remember(
        entries,
        selectedSort,
        filterQuery,
        effectiveKind,
        state.feedTitleByEntryId,
        state.entryById,
    ) {
        filterAndSortWantQueueEntries(entries, selectedSort, filterQuery, effectiveKind) { id ->
            resolveWantEntryFeedTitle(id, state.feedTitleByEntryId, state.entryById)
        }
    }

@Composable
private fun rememberVisibleInProgressItems(
    filterQuery: String,
    effectiveKind: EntryKind?,
    state: QueueUiState,
): List<InProgressItem> =
    remember(
        state.inProgressItems,
        filterQuery,
        effectiveKind,
        state.feedTitleByEntryId,
        state.entryById,
    ) {
        filterInProgressItems(state.inProgressItems, filterQuery, effectiveKind) { id ->
            resolveWantEntryFeedTitle(id, state.feedTitleByEntryId, state.entryById)
        }
    }

@Composable
private fun rememberStableWantQueueArtworkCoverage(
    activeQueue: CatalogListSummary?,
    wantState: CatalogCollectionUiState,
    entries: List<RankedCatalogEntry>,
): Float {
    val coverageByQueueId = remember { mutableStateMapOf<String, Float>() }
    val activeId = activeQueue?.collectionId
    val loadedCoverage =
        remember(activeId, wantState.collectionId, wantState.baselineArtworkCoverage, entries) {
            when {
                activeId == null -> null
                wantState.collectionId == activeId && wantState.baselineArtworkCoverage != null ->
                    wantState.baselineArtworkCoverage
                entries.isNotEmpty() ->
                    computeArtworkCoverage(entries.map { it.entry.thumbnailUrl })
                else -> null
            }
        }
    LaunchedEffect(activeId, loadedCoverage) {
        if (activeId != null && loadedCoverage != null) {
            coverageByQueueId[activeId] = loadedCoverage
        }
    }
    return loadedCoverage ?: activeId?.let { coverageByQueueId[it] } ?: 0f
}

private fun resolveEffectiveWantKind(
    selectedKindWire: String?,
    kindCounts: List<Pair<EntryKind, Int>>,
): EntryKind? =
    selectedKindWire?.let(EntryKind::fromWireValueOrNull)?.takeIf { kind ->
        kindCounts.any { it.first == kind }
    }

private fun resolveWantQueueKindCounts(
    activeQueue: CatalogListSummary?,
    wantState: CatalogCollectionUiState,
    entries: List<RankedCatalogEntry>,
): List<Pair<EntryKind, Int>> =
    if (
        activeQueue != null &&
            wantState.collectionId == activeQueue.collectionId &&
            wantState.kindCounts.isNotEmpty()
    ) {
        wantState.kindCounts
    } else {
        computeRankedKindCounts(entries)
    }

internal fun resolvePrioritizeCollectionId(
    activeQueue: CatalogListSummary?,
    entriesCount: Int,
    isLoadingQueue: Boolean,
    selectedKind: EntryKind? = null,
    kindCounts: List<Pair<EntryKind, Int>> = emptyList(),
): String? {
    val queue = activeQueue ?: return null
    val eligibleCount =
        if (selectedKind != null) {
            kindCounts.firstOrNull { it.first == selectedKind }?.second ?: 0
        } else {
            entriesCount
        }
    return queue.collectionId.takeIf {
        eligibleCount >= MIN_RANKABLE_QUEUE_SIZE ||
            selectedKind == null && isLoadingQueue && queue.entryCount >= MIN_RANKABLE_QUEUE_SIZE
    }
}

internal fun computeQueueCountBadge(state: QueueUiState): Int {
    val countedIds = HashSet<String>(state.catalog.wantEntryIds)
    var total = state.catalog.wantItemCount
    for (item in state.inProgressItems) {
        if (countedIds.add(item.entryId)) total += 1
    }
    for (entry in state.queueEntries) {
        if (countedIds.add(entry.id)) total += 1
    }
    return total
}

private fun resolveQueueActiveFilterCount(pane: QueuePaneModel): Int {
    var count = 0
    if (pane.filterQuery.isNotBlank()) count++
    if (pane.selectedKind != null) count++
    return count
}

private fun resolveQueueCountBadgeText(state: QueueUiState): String? {
    val badgeCount = computeQueueCountBadge(state)
    return if (state.isInitialLoading && badgeCount == 0) null else badgeCount.toString()
}

@Composable
private fun QueueTabScaffold(
    pane: QueuePaneModel,
    isFilterBarOpen: Boolean,
    listState: LazyListState,
    gridState: LazyGridState,
    onSelectSort: (WantQueueSort) -> Unit,
    onToggleFilter: () -> Unit,
    onDismissFilter: () -> Unit,
    onFilterQueryChange: (String) -> Unit,
) {
    val activeQueueCount = pane.activeQueue?.entryCount ?: 0
    val hasFilterableEntries =
        pane.totalLoadedCount > 0 || activeQueueCount > 0 || pane.state.inProgressItems.isNotEmpty()
    LaunchedEffect(hasFilterableEntries) {
        if (!hasFilterableEntries && isFilterBarOpen) {
            onDismissFilter()
        }
    }
    val activeFilterCount = resolveQueueActiveFilterCount(pane)
    RocheRefreshableTabScaffold(
        isRefreshing = pane.state.isManualRefreshing,
        onRefresh = { pane.onAction(MainAction.ManualRefresh) },
        pullToRefreshTestTag = "queue_pull_to_refresh",
        header = {
            QueueHeaderBar(
                countBadgeText = resolveQueueCountBadgeText(pane.state),
                showBackToHome = pane.state.settings.isUnpinnedDestination(AppTab.QUEUE),
                hasFilterableEntries = hasFilterableEntries,
                selectedSort = pane.selectedSort,
                isFilterDrawerOpen = isFilterBarOpen,
                activeFilterCount = activeFilterCount,
                onBackToHome = { pane.onAction(MainAction.SelectTab(AppTab.HOME)) },
                onSelectSort = onSelectSort,
                onToggleFilter = onToggleFilter,
            )
        },
        subHeader = {
            if (!isFilterBarOpen && hasFilterableEntries) {
                QueueActiveFiltersBar(
                    filterQuery = pane.filterQuery,
                    selectedKind = pane.selectedKind,
                    onClearQuery = { onFilterQueryChange("") },
                    onClearKind = { pane.onSelectKind(null) },
                    onResetAll = pane.onClearFilters,
                )
            }
        },
        drawer = {
            if (hasFilterableEntries) {
                QueueFilterDrawer(
                    visible = isFilterBarOpen,
                    pane = pane,
                    activeFilterCount = activeFilterCount,
                    onFilterQueryChange = onFilterQueryChange,
                    onDismiss = onDismissFilter,
                )
            }
        },
    ) {
        UnifiedQueuePane(pane = pane, listState = listState, gridState = gridState)
    }
}

@Composable
private fun QueueHeaderBar(
    countBadgeText: String?,
    showBackToHome: Boolean,
    hasFilterableEntries: Boolean,
    selectedSort: WantQueueSort,
    isFilterDrawerOpen: Boolean,
    activeFilterCount: Int,
    onBackToHome: () -> Unit,
    onSelectSort: (WantQueueSort) -> Unit,
    onToggleFilter: () -> Unit,
) {
    RocheTabTopHeader(
        title = "Queue",
        badgeText = countBadgeText,
        onBackToHome = onBackToHome.takeIf { showBackToHome },
    ) {
        if (hasFilterableEntries) {
            WantQueueSortDropdownButton(selectedSort = selectedSort, onSelectSort = onSelectSort)
            RocheFilterFunnelButton(
                expanded = isFilterDrawerOpen,
                activeCount = activeFilterCount,
                contentDescription = "Filter queue",
                onClick = onToggleFilter,
                modifier = Modifier.testTag("want_filter_toggle_btn"),
            )
        }
    }
}

@Composable
private fun QueueActiveFiltersBar(
    filterQuery: String,
    selectedKind: EntryKind?,
    onClearQuery: () -> Unit,
    onClearKind: () -> Unit,
    onResetAll: () -> Unit,
) {
    val chips = buildList {
        selectedKind?.let { kind ->
            add(
                ActiveFilterChipSpec(
                    label = kind.displayLabel,
                    testTag = "want_active_kind_chip",
                    onRemove = onClearKind,
                )
            )
        }
        if (filterQuery.isNotBlank()) {
            add(
                ActiveFilterChipSpec(
                    label = "\"${filterQuery.trim()}\"",
                    testTag = "want_active_query_chip",
                    onRemove = onClearQuery,
                )
            )
        }
    }
    RocheActiveFiltersBar(chips = chips, onResetAll = onResetAll)
}

@Composable
private fun QueueFilterDrawer(
    visible: Boolean,
    pane: QueuePaneModel,
    activeFilterCount: Int,
    onFilterQueryChange: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val showKindSection = pane.kindCounts.size >= MIN_KIND_FILTER_TABS || pane.selectedKind != null
    RocheFilterDrawerPanel(
        visible = visible,
        hasActiveFilters = activeFilterCount > 0,
        onResetFilters = pane.onClearFilters,
        onDismiss = onDismiss,
        testTag = "want_filter_drawer",
    ) {
        RocheInlineFilterBar(
            query = pane.filterQuery,
            placeholder = "Filter queue…",
            inputTestTag = "want_filter_input",
            clearTestTag = "want_filter_clear_btn",
            onQueryChange = onFilterQueryChange,
        )
        if (showKindSection) {
            RocheFilterSection(title = "Media Type") {
                FilterChipPill(
                    label = "All (${formatIntegerCount(pane.totalLoadedCount)})",
                    selected = pane.selectedKind == null,
                    role = Role.RadioButton,
                    onClick = { pane.onSelectKind(null) },
                    modifier = Modifier.testTag("want_kind_tab_all"),
                )
                pane.kindCounts.forEach { (kind, count) ->
                    FilterChipPill(
                        label = "${kind.displayLabel} (${formatIntegerCount(count)})",
                        selected = pane.selectedKind == kind,
                        role = Role.RadioButton,
                        onClick = {
                            pane.onSelectKind(if (pane.selectedKind == kind) null else kind)
                        },
                        modifier = Modifier.testTag("want_kind_tab_${kind.wireValue}"),
                    )
                }
            }
        }
    }
}

@Composable
private fun WantQueueSortDropdownButton(
    selectedSort: WantQueueSort,
    onSelectSort: (WantQueueSort) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Box {
        HeaderActionButton(
            label = "${selectedSort.shortLabel} ▾",
            contentDescription = "Sort queue: ${selectedSort.menuLabel}",
            horizontalPadding = 10.dp,
            onClick = { expanded = true },
            modifier = Modifier.testTag("want_sort_picker_btn"),
        )
        RocheDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            WantQueueSort.entries.forEach { option ->
                RocheSelectMenuItem(
                    label = option.menuLabel,
                    selected = option == selectedSort,
                    onClick = {
                        expanded = false
                        onSelectSort(option)
                    },
                    modifier = Modifier.testTag("want_sort_${option.name.lowercase(Locale.ROOT)}"),
                )
            }
        }
    }
}

@Composable
private fun UnifiedQueuePane(
    pane: QueuePaneModel,
    listState: LazyListState,
    gridState: LazyGridState,
) {
    val allInProgress = pane.state.inProgressItems
    val visibleInProgress = pane.visibleInProgressItems
    val isCompletelyEmpty =
        pane.state.queueEntries.isEmpty() &&
            allInProgress.isEmpty() &&
            pane.state.catalog.wantQueues.all { it.entryCount == 0 }
    if (isCompletelyEmpty) {
        if (pane.state.isInitialLoading) {
            RocheTabLoadingState(label = "Loading queue…", testTag = "queue_loading_state")
        } else {
            UnifiedQueueEmptyState(
                onAction = pane.onAction,
                onImportDocument = pane.onImportDocument,
            )
        }
        return
    }
    val isLoadingQueue = isWantQueueLoading(pane.activeQueue, pane.state.activeWantQueue)
    val inProgressBadges = remember(allInProgress) { buildInProgressBadgeMap(allInProgress) }
    val activeQueue = pane.activeQueue
    val presentation = pane.viewPresentation
    if (
        activeQueue != null && presentation != null && presentation.viewMode != DisplayViewMode.LIST
    ) {
        KeepWantQueueMenuInViewEffect(
            collectionId = activeQueue.collectionId,
            menuExpanded = pane.viewModeMenuExpanded,
            hasAudio = pane.state.queueEntries.isNotEmpty(),
            hasInProgress = visibleInProgress.isNotEmpty(),
            gridState = gridState,
        )
        UnifiedQueueCoverGrid(
            params = pane.toGridParams(activeQueue, presentation, isLoadingQueue, inProgressBadges),
            gridState = gridState,
        )
    } else {
        UnifiedQueueLazyList(
            pane = pane,
            listState = listState,
            inProgress = visibleInProgress,
            isLoadingQueue = isLoadingQueue,
            inProgressBadges = inProgressBadges,
        )
    }
}

@Composable
private fun KeepWantQueueMenuInViewEffect(
    collectionId: String,
    menuExpanded: Boolean,
    hasAudio: Boolean,
    hasInProgress: Boolean,
    gridState: LazyGridState,
) {
    val wantChromeIndex = listOf(hasAudio, hasInProgress).count { it }
    LaunchedEffect(collectionId, menuExpanded) {
        if (
            menuExpanded &&
                wantChromeIndex > 0 &&
                gridState.layoutInfo.visibleItemsInfo.none { it.index == wantChromeIndex }
        ) {
            gridState.scrollToItem(wantChromeIndex)
        }
    }
}

private fun QueuePaneModel.toGridParams(
    activeQueue: CatalogListSummary,
    presentation: ViewModePresentation,
    isLoadingQueue: Boolean,
    inProgressBadges: Map<String, String>,
): WantQueueGridParams =
    WantQueueGridParams(
        state = state,
        activeQueue = activeQueue,
        presentation = presentation,
        viewModeMenuExpanded = viewModeMenuExpanded,
        totalLoadedCount = totalLoadedCount,
        visibleEntries = visibleEntries,
        visibleInProgressItems = visibleInProgressItems,
        kindCounts = kindCounts,
        selectedKind = selectedKind,
        selectedSort = selectedSort,
        filterQuery = filterQuery,
        isLoadingQueue = isLoadingQueue,
        inProgressBadges = inProgressBadges,
        activeAudioEntryId = activeAudioEntryId,
        isAudioPlaying = isAudioPlaying,
        onSelectKind = onSelectKind,
        onClearFilters = onClearFilters,
        onViewModeMenuExpandedChange = onViewModeMenuExpandedChange,
        onSelectViewMode = onSelectViewMode,
        onAction = onAction,
        onOpenExternalUrl = onOpenExternalUrl,
        onImportDocument = onImportDocument,
    )

@Composable
private fun UnifiedQueueEmptyState(
    onAction: (MainAction) -> Unit,
    onImportDocument: () -> Unit = {},
) {
    val colors = LocalRocheColors.current
    Box(
        modifier =
            Modifier.fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(24.dp)
                .testTag("queue_empty_state"),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "Your Queue is clear",
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 18.sp,
            )
            Text(
                text =
                    "Save articles, PDFs, EPUBs, movies, books, albums, or games you want to experience next, queue podcast episodes via Play Next or + Up Next, or start one to track it in progress.",
                color = colors.textMuted,
                fontSize = 13.sp,
                textAlign = TextAlign.Center,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                HeaderActionButton(
                    label = "+ Save URL",
                    style = RocheButtonStyle.PRIMARY,
                    onClick = { onAction(MainAction.OpenAddSheet()) },
                    modifier = Modifier.testTag("queue_empty_add_url_btn"),
                )
                HeaderActionButton(
                    label = "+ Add Work",
                    onClick = { onAction(MainAction.OpenQuickLogSheet(defaultToWant = true)) },
                    modifier = Modifier.testTag("queue_empty_add_work_btn"),
                )
            }
            HeaderActionButton(
                label = LABEL_IMPORT_DOCUMENT,
                style = RocheButtonStyle.SECONDARY,
                onClick = onImportDocument,
                modifier = Modifier.testTag("queue_empty_import_document_btn"),
            )
        }
    }
}

private fun resolveLoadedWantQueueEntries(
    activeQueue: CatalogListSummary?,
    wantState: CatalogCollectionUiState,
): List<RankedCatalogEntry> =
    if (activeQueue != null && wantState.collectionId == activeQueue.collectionId) {
        wantState.entries
    } else {
        emptyList()
    }

private fun isWantQueueLoading(
    activeQueue: CatalogListSummary?,
    wantState: CatalogCollectionUiState,
): Boolean =
    activeQueue != null &&
        activeQueue.entryCount > 0 &&
        (!wantState.isLoaded || wantState.collectionId != activeQueue.collectionId)

private fun buildInProgressBadgeMap(inProgress: List<InProgressItem>): Map<String, String> =
    inProgress.associate { item ->
        item.entryId to
            when (item) {
                is InProgressItem.ReaderItem -> "${item.entry.formattedProgressPct}%"
                is InProgressItem.StartedCatalogItem -> "Started"
            }
    }

@Composable
private fun UnifiedQueueLazyList(
    pane: QueuePaneModel,
    listState: LazyListState,
    inProgress: List<InProgressItem>,
    isLoadingQueue: Boolean,
    inProgressBadges: Map<String, String>,
) {
    val colors = LocalRocheColors.current
    val audioUpNext = pane.state.queueEntries
    var showClearDialog by rememberSaveable { mutableStateOf(false) }
    val audioDragState =
        rememberQueueDragReorderState(
            listState = listState,
            entries = audioUpNext,
            keyForEntry = ::audioUpNextItemKey,
            onCommitReorder = { pane.onAction(MainAction.ReorderQueue(it)) },
        )
    if (showClearDialog && audioUpNext.isNotEmpty()) {
        AudioUpNextClearConfirmDialog(
            episodeCount = audioUpNext.size,
            onDismiss = { showClearDialog = false },
            onConfirm = {
                showClearDialog = false
                pane.onAction(MainAction.ClearAudioQueue)
            },
        )
    }
    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(14.dp, 12.dp, 14.dp, STACKED_FAB_LIST_BOTTOM_PADDING),
        modifier = Modifier.fillMaxSize().testTag("queue_list"),
    ) {
        if (audioUpNext.isNotEmpty()) {
            audioUpNextSectionItems(
                entries = audioUpNext,
                activeAudioEntryId = pane.activeAudioEntryId,
                isAudioPlaying = pane.isAudioPlaying,
                dragState = audioDragState,
                onAction = pane.onAction,
                onRequestClear = { showClearDialog = true },
                colors = colors,
            )
        }
        unifiedQueueBodyItems(
            pane = pane,
            inProgress = inProgress,
            isLoadingQueue = isLoadingQueue,
            inProgressBadges = inProgressBadges,
            colors = colors,
        )
    }
}

private fun LazyListScope.unifiedQueueBodyItems(
    pane: QueuePaneModel,
    inProgress: List<InProgressItem>,
    isLoadingQueue: Boolean,
    inProgressBadges: Map<String, String>,
    colors: com.grayvines.roche.ui.theme.RocheColors,
) {
    if (inProgress.isNotEmpty()) {
        inProgressQueueItems(
            inProgress = inProgress,
            readableIds = pane.state.readableEntryIds,
            entryById = pane.state.entryById,
            activeAudioEntryId = pane.activeAudioEntryId,
            onAction = pane.onAction,
            onOpenExternalUrl = pane.onOpenExternalUrl,
            subscribedFeedIds = pane.state.subscribedFeedIds,
        )
    }
    val activeQueue = pane.activeQueue ?: return
    activeWantQueueItems(
        pane = pane,
        activeQueue = activeQueue,
        isLoadingQueue = isLoadingQueue,
        inProgressBadges = inProgressBadges,
        colors = colors,
    )
}

private fun LazyListScope.inProgressQueueItems(
    inProgress: List<InProgressItem>,
    readableIds: Set<String>,
    entryById: Map<String, InboxEntry>,
    activeAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    subscribedFeedIds: Set<String> = emptySet(),
) {
    item(key = "queue_in_progress_head") {
        InProgressSectionHeader(count = inProgress.size)
        Spacer(modifier = Modifier.height(8.dp))
    }
    itemsIndexed(items = inProgress, key = { _, item -> "in_progress_${item.entryId}" }) { idx, item
        ->
        InProgressGroupedCardRow(
            item = item,
            isFirst = idx == 0,
            isLast = idx == inProgress.lastIndex,
            readableIds = readableIds,
            entryById = entryById,
            subscribedFeedIds = subscribedFeedIds,
            activeAudioEntryId = activeAudioEntryId,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
    item(key = "queue_in_progress_spacer") { Spacer(modifier = Modifier.height(16.dp)) }
}

@Composable
internal fun InProgressGroupedCardRow(
    item: InProgressItem,
    isFirst: Boolean,
    isLast: Boolean,
    readableIds: Set<String>,
    entryById: Map<String, InboxEntry>,
    subscribedFeedIds: Set<String>,
    activeAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .lazyGroupedCardRow(
                    isFirst = isFirst,
                    isLast = isLast,
                    surfaceColor = colors.surface,
                    borderColor = colors.border,
                )
    ) {
        if (!isFirst) HorizontalDivider(color = colors.border, thickness = 1.dp)
        InProgressRowDispatcher(
            item = item,
            readableIds = readableIds,
            activeAudioEntryId = activeAudioEntryId,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
            testTagPrefix = "queue_in_progress",
            entryById = entryById,
            subscribedFeedIds = subscribedFeedIds,
        )
    }
}

private fun LazyListScope.activeWantQueueItems(
    pane: QueuePaneModel,
    activeQueue: CatalogListSummary,
    isLoadingQueue: Boolean,
    inProgressBadges: Map<String, String>,
    colors: com.grayvines.roche.ui.theme.RocheColors,
) {
    item(key = "want_head_${activeQueue.collectionId}") {
        WantQueueSectionHeader(
            queue = activeQueue,
            hasEntries = pane.totalLoadedCount > 0,
            prioritizeCollectionId =
                resolvePrioritizeCollectionId(
                    activeQueue = activeQueue,
                    entriesCount = pane.totalLoadedCount,
                    isLoadingQueue = isLoadingQueue,
                    selectedKind = pane.selectedKind,
                    kindCounts = pane.kindCounts,
                ),
            selectedKind = pane.selectedKind,
            viewPresentation = pane.viewPresentation,
            viewModeMenuExpanded = pane.viewModeMenuExpanded,
            showViewModeButton = true,
            onAction = pane.onAction,
            onViewModeMenuExpandedChange = pane.onViewModeMenuExpandedChange,
            onSelectViewMode = pane.onSelectViewMode,
            onImportDocument = pane.onImportDocument,
        )
        Spacer(modifier = Modifier.height(8.dp))
    }
    activeWantQueueBody(
        activeQueue = activeQueue,
        totalLoadedCount = pane.totalLoadedCount,
        visibleEntries = pane.visibleEntries,
        kindCounts = pane.kindCounts,
        selectedKind = pane.selectedKind,
        selectedSort = pane.selectedSort,
        filterQuery = pane.filterQuery,
        isLoadingQueue = isLoadingQueue,
        readableIds = pane.state.readableEntryIds,
        entryById = pane.state.entryById,
        inProgressBadges = inProgressBadges,
        onClearFilters = pane.onClearFilters,
        onAction = pane.onAction,
        onOpenExternalUrl = pane.onOpenExternalUrl,
        colors = colors,
        subscribedFeedIds = pane.state.subscribedFeedIds,
        hasVisibleInProgress = pane.visibleInProgressItems.isNotEmpty(),
        onImportDocument = pane.onImportDocument,
    )
}

private fun LazyListScope.activeWantQueueBody(
    activeQueue: CatalogListSummary,
    totalLoadedCount: Int,
    visibleEntries: List<RankedCatalogEntry>,
    kindCounts: List<Pair<EntryKind, Int>>,
    selectedKind: EntryKind?,
    selectedSort: WantQueueSort,
    filterQuery: String,
    isLoadingQueue: Boolean,
    readableIds: Set<String>,
    entryById: Map<String, InboxEntry>,
    inProgressBadges: Map<String, String>,
    onClearFilters: () -> Unit,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    colors: com.grayvines.roche.ui.theme.RocheColors,
    subscribedFeedIds: Set<String> = emptySet(),
    hasVisibleInProgress: Boolean = false,
    onImportDocument: () -> Unit = {},
) {
    when {
        totalLoadedCount == 0 ->
            if (!isLoadingQueue) {
                item(key = "want_empty_${activeQueue.collectionId}") {
                    WantQueueEmptySection(
                        activeQueue = activeQueue,
                        onAction = onAction,
                        onImportDocument = onImportDocument,
                    )
                }
            }
        visibleEntries.isEmpty() ->
            if (!hasVisibleInProgress) {
                item(key = "want_filtered_empty_${activeQueue.collectionId}") {
                    WantQueueFilteredEmptySection(
                        filterQuery = filterQuery,
                        selectedKind = selectedKind,
                        onClearFilters = onClearFilters,
                    )
                }
            }
        else ->
            itemsIndexed(
                items = visibleEntries,
                key = { _, item -> "${activeQueue.collectionId}_${item.entry.id}" },
            ) { idx, item ->
                val matchedEntry = entryById[item.entry.id]
                val videoDuration = matchedEntry?.takeIf { it.isVideo }?.duration
                WantQueueLazyRowItem(
                    item = item,
                    matchedEntry = matchedEntry,
                    displayRank = item.rank,
                    showRankNumber = shouldShowWantQueueRankNumber(selectedSort),
                    activeQueue = activeQueue,
                    totalLoadedCount = totalLoadedCount,
                    selectedKind = selectedKind,
                    kindCounts = kindCounts,
                    readableIds = readableIds,
                    inProgressBadge = inProgressBadges[item.entry.id],
                    duration = videoDuration,
                    readProgress = matchedEntry?.readProgress ?: 0.0,
                    isFirst = idx == 0,
                    isLast = idx == visibleEntries.lastIndex,
                    onAction = onAction,
                    onOpenExternalUrl = onOpenExternalUrl,
                    colors = colors,
                    subscribedFeedIds = subscribedFeedIds,
                )
            }
    }
}

@Composable
internal fun InProgressSectionHeader(count: Int) {
    val colors = LocalRocheColors.current
    Row(
        modifier =
            Modifier.fillMaxWidth().padding(horizontal = 2.dp).testTag("queue_in_progress_section"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "IN PROGRESS",
            color = colors.textMuted,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.8.sp,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = count.toString(),
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
        )
    }
}

@Composable
internal fun WantQueueFilteredEmptySection(
    filterQuery: String,
    selectedKind: EntryKind?,
    onClearFilters: () -> Unit,
) {
    val trimmed = filterQuery.trim()
    val bodyText =
        when {
            trimmed.isNotEmpty() && selectedKind != null ->
                "No ${selectedKind.displayLabel.lowercase(Locale.ROOT)} items matched \"$trimmed\"."
            trimmed.isNotEmpty() -> "No queued items matched \"$trimmed\"."
            selectedKind != null ->
                "No ${selectedKind.displayLabel.lowercase(Locale.ROOT)} items in this queue."
            else -> "No queued items match the active filters."
        }
    RocheEmptyStateCard(
        title = "No matching queue items",
        body = bodyText,
        ctaLabel = "Clear filters",
        onCta = onClearFilters,
    )
}

@Composable
internal fun WantQueueEmptySection(
    activeQueue: CatalogListSummary?,
    onAction: (MainAction) -> Unit,
    onImportDocument: () -> Unit = {},
) {
    val cleanQueueTitle =
        remember(activeQueue?.title) {
            activeQueue?.title?.let(::stripInlineMathDelimiters)?.takeIf { it.isNotBlank() }
                ?: "Queue"
        }
    RocheEmptyStateCard(
        title = "No entries in $cleanQueueTitle yet",
        body =
            "Save URLs, articles, papers, EPUBs, or videos, or add books, movies, albums, and games to your synced Queue.",
    ) {
        Spacer(modifier = Modifier.height(4.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HeaderActionButton(
                label = "+ Save URL",
                style = RocheButtonStyle.PRIMARY,
                onClick = { onAction(MainAction.OpenAddSheet()) },
                modifier = Modifier.testTag("want_empty_save_url_btn"),
            )
            HeaderActionButton(
                label = "+ Add Work",
                style = RocheButtonStyle.SECONDARY,
                onClick = { onAction(MainAction.OpenQuickLogSheet(defaultToWant = true)) },
                modifier = Modifier.testTag("want_empty_add_work_btn"),
            )
        }
        HeaderActionButton(
            label = LABEL_IMPORT_DOCUMENT,
            style = RocheButtonStyle.SECONDARY,
            onClick = onImportDocument,
            modifier = Modifier.testTag("want_empty_import_document_btn"),
        )
    }
}

@Composable
private fun WantQueueLazyRowItem(
    item: RankedCatalogEntry,
    matchedEntry: InboxEntry?,
    displayRank: Int,
    showRankNumber: Boolean,
    activeQueue: CatalogListSummary?,
    totalLoadedCount: Int,
    selectedKind: EntryKind?,
    kindCounts: List<Pair<EntryKind, Int>>,
    readableIds: Set<String>,
    inProgressBadge: String?,
    duration: String?,
    readProgress: Double,
    isFirst: Boolean,
    isLast: Boolean,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    colors: com.grayvines.roche.ui.theme.RocheColors,
    subscribedFeedIds: Set<String> = emptySet(),
) {
    val onOpenVideo = resolveVideoOpenCallback(onOpenExternalUrl)
    val onOpen =
        resolveWantQueueRowOpenAction(
            item = item,
            readableIds = readableIds,
            subscribedFeedIds = subscribedFeedIds,
            duration = duration,
            readProgress = readProgress,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
            onOpenVideo = onOpenVideo,
        )
    val openFullContextSheet = {
        openWantQueueContextSheet(
            item = item,
            activeQueue = activeQueue,
            totalLoadedCount = totalLoadedCount,
            readableIds = readableIds,
            onAction = onAction,
            selectedKind = selectedKind,
            kindCounts = kindCounts,
        )
    }
    val onOpenDetails =
        item.entry.id
            .takeIf { item.entry.kind == EntryKind.VIDEO && it in readableIds }
            ?.let { id -> { onAction(MainAction.OpenReader(id, forceArticleView = true)) } }
    val isReadable = item.entry.id in readableIds
    val offlineItemId = matchedEntry?.id ?: item.entry.id.takeIf { isReadable }
    val includeLocalOfflineCover =
        shouldIncludeLocalOfflineCover(matchedEntry, isReadable, item.entry.kind)
    WantQueueLazyRowCard(
        item = item,
        matchedEntry = matchedEntry,
        displayRank = displayRank,
        showRankNumber = showRankNumber,
        activeQueue = activeQueue,
        inProgressBadge = inProgressBadge,
        duration = duration,
        offlineItemId = offlineItemId,
        includeLocalOfflineCover = includeLocalOfflineCover,
        isFirst = isFirst,
        isLast = isLast,
        colors = colors,
        onOpen = onOpen,
        onOpenContextSheet = openFullContextSheet,
        onOpenDetails = onOpenDetails,
        onAction = onAction,
    )
}

@Composable
private fun WantQueueLazyRowCard(
    item: RankedCatalogEntry,
    matchedEntry: InboxEntry?,
    displayRank: Int,
    showRankNumber: Boolean,
    activeQueue: CatalogListSummary?,
    inProgressBadge: String?,
    duration: String?,
    offlineItemId: String?,
    includeLocalOfflineCover: Boolean,
    isFirst: Boolean,
    isLast: Boolean,
    colors: com.grayvines.roche.ui.theme.RocheColors,
    onOpen: (() -> Unit)?,
    onOpenContextSheet: () -> Unit,
    onOpenDetails: (() -> Unit)?,
    onAction: (MainAction) -> Unit,
) {
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .lazyGroupedCardRow(isFirst, isLast, colors.surface, colors.border)
    ) {
        if (!isFirst) HorizontalDivider(color = colors.border, thickness = 1.dp)
        WantQueueRow(
            item = item,
            displayRank = displayRank,
            showRankNumber = showRankNumber,
            inProgressBadge = inProgressBadge,
            duration = duration,
            serverMediaId = matchedEntry?.thumbnailMediaId,
            offlineItemId = offlineItemId,
            includeLocalOfflineCover = includeLocalOfflineCover,
            onOpen = onOpen,
            onOpenContextSheet = onOpenContextSheet,
            onOpenDetails = onOpenDetails,
            onFinish = {
                onAction(MainAction.CompleteWantEntry(item.entry.id, rankImmediately = false))
            },
            onFinishAndRank = {
                onAction(MainAction.CompleteWantEntry(item.entry.id, rankImmediately = true))
            },
            onRemove = {
                activeQueue?.collectionId?.let { qId ->
                    onAction(MainAction.RemoveWantEntry(qId, item.entry.id))
                }
            },
        )
    }
}

internal fun resolveWantQueueRowOpenAction(
    item: RankedCatalogEntry,
    readableIds: Set<String>,
    subscribedFeedIds: Set<String>,
    duration: String?,
    readProgress: Double,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit,
): (() -> Unit)? =
    resolveCatalogEntryOpenAction(
        entryId = item.entry.id,
        externalUrl = item.entry.url,
        readableIds = readableIds,
        onOpenReader = { onAction(MainAction.OpenReader(it)) },
        onOpenExternalUrl = onOpenExternalUrl,
        entryKind = item.entry.kind,
        onOpenCatalogDetail = { onAction(MainAction.OpenCatalogDetail(it)) },
        title = item.entry.title,
        channel = item.entry.creators.firstOrNull(),
        durationSeconds = parseDurationToSecondsLong(duration),
        readProgress = readProgress,
        onOpenVideo = onOpenVideo,
        subscribedFeedIds = subscribedFeedIds,
        onOpenFeed = { onAction(MainAction.FilterByFeed(it)) },
    )

@Composable
internal fun WantQueueSectionHeader(
    queue: CatalogListSummary,
    hasEntries: Boolean,
    prioritizeCollectionId: String?,
    selectedKind: EntryKind? = null,
    viewPresentation: ViewModePresentation?,
    viewModeMenuExpanded: Boolean,
    showViewModeButton: Boolean = true,
    onAction: (MainAction) -> Unit,
    onViewModeMenuExpandedChange: (Boolean) -> Unit,
    onSelectViewMode: (ViewModeChange) -> Unit,
    onImportDocument: () -> Unit = {},
) {
    val colors = LocalRocheColors.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val cleanQueueTitle = remember(queue.title) { stripInlineMathDelimiters(queue.title) }
        Text(
            text = cleanQueueTitle.uppercase(),
            color = colors.textMuted,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.8.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier =
                Modifier.weight(1f).semantics { heading() }.testTag("want_queue_section_title"),
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (prioritizeCollectionId != null) {
                HeaderActionButton(
                    label = "Prioritize",
                    style = RocheButtonStyle.PRIMARY,
                    horizontalPadding = 10.dp,
                    onClick = {
                        onAction(
                            MainAction.StartRankingSession(
                                collectionIdOrSlug = prioritizeCollectionId,
                                kindFilter = selectedKind,
                            )
                        )
                    },
                    modifier = Modifier.testTag("want_prioritize_btn"),
                )
            }
            if (hasEntries) {
                WantQueueAddButton(
                    selectedKind = selectedKind,
                    onAction = onAction,
                    onImportDocument = onImportDocument,
                )
            }
            if (showViewModeButton && viewPresentation != null) {
                WantQueueViewModeButton(
                    presentation = viewPresentation,
                    expanded = viewModeMenuExpanded,
                    onExpandedChange = onViewModeMenuExpandedChange,
                    onSelectViewMode = onSelectViewMode,
                )
            }
        }
    }
}

@Composable
private fun WantQueueAddButton(
    selectedKind: EntryKind?,
    onAction: (MainAction) -> Unit,
    onImportDocument: () -> Unit = {},
) {
    val colors = LocalRocheColors.current
    var menuExpanded by rememberSaveable { mutableStateOf(false) }
    Box {
        TextButton(
            onClick = { menuExpanded = true },
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
            modifier = Modifier.testTag("want_add_menu_btn"),
        ) {
            Text(text = "+ Add", color = colors.accentBlue, fontSize = 12.sp)
        }
        RocheDropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
        ) {
            DropdownMenuItem(
                text = { Text("Save URL", color = colors.textPrimary) },
                onClick = {
                    menuExpanded = false
                    onAction(MainAction.OpenAddSheet())
                },
                modifier = Modifier.testTag("want_add_save_url_item"),
            )
            DropdownMenuItem(
                text = { Text("Add Work", color = colors.textPrimary) },
                onClick = {
                    menuExpanded = false
                    onAction(
                        MainAction.OpenQuickLogSheet(
                            defaultToWant = true,
                            prefillKind = selectedKind?.takeIf { it in EntryKind.quickLogKinds },
                        )
                    )
                },
                modifier = Modifier.testTag("want_add_work_item"),
            )
            DropdownMenuItem(
                text = { Text(LABEL_IMPORT_DOCUMENT, color = colors.textPrimary) },
                onClick = {
                    menuExpanded = false
                    onImportDocument()
                },
                modifier = Modifier.testTag("want_add_import_document_item"),
            )
        }
    }
}

@Composable
private fun WantQueueRow(
    item: RankedCatalogEntry,
    displayRank: Int,
    showRankNumber: Boolean,
    inProgressBadge: String?,
    duration: String? = null,
    serverMediaId: String? = null,
    offlineItemId: String? = null,
    includeLocalOfflineCover: Boolean = false,
    onOpen: (() -> Unit)?,
    onOpenContextSheet: () -> Unit,
    onOpenDetails: (() -> Unit)?,
    onFinish: () -> Unit,
    onFinishAndRank: () -> Unit,
    onRemove: () -> Unit,
) {
    var menuExpanded by rememberSaveable(item.entry.id) { mutableStateOf(false) }
    val deArrow =
        rememberDeArrowUi(
            url = item.entry.url,
            originalTitle = item.entry.title,
            originalThumbnailUrl = item.entry.thumbnailUrl,
        )
    val meta =
        remember(item.entry, item.addedAt, duration) {
            buildWantMetaLine(item, duration = duration)
        }
    val foundInSummary =
        remember(item.entry.metadataJson) {
            formatFoundInQueueSummary(extractFoundInSources(item.entry.metadataJson))
        }

    RocheCatalogEntryRow(
        title = deArrow.displayTitle,
        onClick = onOpen ?: onOpenContextSheet,
        onLongClick = onOpenContextSheet,
        onLongClickLabel = "More entry actions",
        formatTitleMath = true,
        titleMaxLines = 2,
        contentPadding = PaddingValues(start = 12.dp, end = 4.dp, top = 9.dp, bottom = 9.dp),
        horizontalSpacing = 8.dp,
        modifier = Modifier.testTag("want_row_${item.entry.id}"),
        leadingContent = {
            WantQueueRowLeading(
                displayRank = displayRank,
                showRankNumber = showRankNumber,
                kind = item.entry.kind,
                deArrow = deArrow,
                serverMediaId = serverMediaId,
                offlineItemId = offlineItemId,
                includeLocalOfflineCover = includeLocalOfflineCover,
            )
        },
        subtitleContent = {
            WantQueueRowSubtitle(
                entryId = item.entry.id,
                inProgressBadge = inProgressBadge,
                meta = meta,
                foundInSummary = foundInSummary,
            )
        },
        trailingContent = {
            HeaderActionButton(label = "✓ Done", onClick = onFinish, horizontalPadding = 10.dp)
            WantQueueRowOverflowMenu(
                entryId = item.entry.id,
                title = deArrow.displayTitle,
                expanded = menuExpanded,
                onExpandedChange = { menuExpanded = it },
                onOpenDetails = onOpenDetails,
                onOpenContextSheet = onOpenContextSheet,
                onFinishAndRank = onFinishAndRank,
                onRemove = onRemove,
            )
        },
    )
}

@Composable
private fun WantQueueRowLeading(
    displayRank: Int,
    showRankNumber: Boolean,
    kind: EntryKind,
    deArrow: com.grayvines.roche.ui.components.DeArrowUiResult,
    serverMediaId: String? = null,
    offlineItemId: String? = null,
    includeLocalOfflineCover: Boolean = false,
) {
    val colors = LocalRocheColors.current
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showRankNumber) {
            Text(
                text = displayRank.toString(),
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                textAlign = TextAlign.End,
                modifier = Modifier.widthIn(min = 20.dp),
            )
        }
        CatalogCoverThumbnail(
            thumbnailUrl = deArrow.primaryThumbnailUrl,
            fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
            preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
            serverMediaId = serverMediaId,
            offlineItemId = offlineItemId,
            includeLocalOfflineCover = includeLocalOfflineCover,
            kind = kind,
            size = 40.dp,
        )
    }
}

@Composable
private fun WantQueueRowSubtitle(
    entryId: String,
    inProgressBadge: String?,
    meta: String,
    foundInSummary: String?,
) {
    val colors = LocalRocheColors.current
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (inProgressBadge != null) {
                RocheMetaPill(text = inProgressBadge, textColor = colors.accentBlue)
            }
            if (meta.isNotBlank()) {
                Text(
                    text = meta,
                    color = colors.textSecondary,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
        }
        if (foundInSummary != null) {
            Text(
                text = foundInSummary,
                color = colors.textMuted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("want_row_found_in_$entryId"),
            )
        }
    }
}

@Composable
private fun WantQueueRowOverflowMenu(
    entryId: String,
    title: String,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onOpenDetails: (() -> Unit)?,
    onOpenContextSheet: () -> Unit,
    onFinishAndRank: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val cleanTitle = remember(title) { stripInlineMathDelimiters(title) }
    Box {
        RocheIconActionButton(
            contentDescription = "Options for $cleanTitle",
            outlined = false,
            onClick = { onExpandedChange(true) },
            modifier = Modifier.testTag("want_more_btn_$entryId"),
        ) {
            MoreDotsIcon(tint = colors.textSecondary, size = 18.dp)
        }
        RocheDropdownMenu(
            expanded = expanded,
            onDismissRequest = { onExpandedChange(false) },
        ) {
            if (onOpenDetails != null) {
                DropdownMenuItem(
                    text = { Text("Details & Description", color = colors.textPrimary) },
                    onClick = {
                        onExpandedChange(false)
                        onOpenDetails()
                    },
                )
            }
            DropdownMenuItem(
                text = { Text("Finish & Rank", color = colors.textPrimary) },
                onClick = {
                    onExpandedChange(false)
                    onFinishAndRank()
                },
            )
            DropdownMenuItem(
                text = { Text("More options…", color = colors.textPrimary) },
                onClick = {
                    onExpandedChange(false)
                    onOpenContextSheet()
                },
                modifier = Modifier.testTag("want_more_options_$entryId"),
            )
            DropdownMenuItem(
                text = { Text("Remove from Queue", color = colors.accentIndianRed) },
                onClick = {
                    onExpandedChange(false)
                    onRemove()
                },
                modifier = Modifier.testTag("want_remove_item_$entryId"),
            )
        }
    }
}

internal fun shouldShowWantQueueRankNumber(sort: WantQueueSort): Boolean =
    sort == WantQueueSort.PRIORITY

internal fun openWantQueueContextSheet(
    item: RankedCatalogEntry,
    activeQueue: CatalogListSummary?,
    totalLoadedCount: Int,
    readableIds: Set<String>,
    onAction: (MainAction) -> Unit,
    selectedKind: EntryKind? = null,
    kindCounts: List<Pair<EntryKind, Int>> = emptyList(),
) {
    if (item.entry.id in readableIds) {
        onAction(MainAction.OpenContextSheet(item.entry.id))
    } else {
        val eligibleCount =
            if (selectedKind != null) {
                kindCounts.firstOrNull { it.first == selectedKind }?.second ?: 0
            } else {
                totalLoadedCount
            }
        onAction(
            MainAction.OpenCatalogEntryContextSheet(
                CatalogEntryContextTarget(
                    entry = item.entry,
                    sourceCollectionId = activeQueue?.collectionId,
                    sourceCollectionTitle = activeQueue?.title,
                    canModifySourceList = activeQueue != null,
                    canRankInSourceList = eligibleCount >= MIN_RANKABLE_QUEUE_SIZE,
                    isWantQueueSource = true,
                    sourceKindFilter = selectedKind,
                    rank = item.rank,
                )
            )
        )
    }
}

private const val MIN_RANKABLE_QUEUE_SIZE = 2
internal const val MIN_KIND_FILTER_TABS = 2
private const val LABEL_IMPORT_DOCUMENT = "Import EPUB / PDF…"
