package com.grayvines.roche.ui.catalog

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.catalog.generatorFor
import com.grayvines.roche.data.catalog.inferQuickLogKindForCollection
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.DisplayViewMode
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.ListStatusFilter
import com.grayvines.roche.ui.components.ActiveFilterChipSpec
import com.grayvines.roche.ui.components.AutoLoadMoreEffect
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
import com.grayvines.roche.ui.components.RocheFilterSection
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheLoadingMoreFooter
import com.grayvines.roche.ui.components.STACKED_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.TierBadgePill
import com.grayvines.roche.ui.components.ViewModePresentation
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.components.lazyGroupedCardRow
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.components.resolveCatalogEntryOpenAction
import com.grayvines.roche.ui.components.resolveTierColor
import com.grayvines.roche.ui.components.resolveVideoOpenCallback
import com.grayvines.roche.ui.shell.ListsUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import java.util.Locale
import kotlin.math.sqrt

@Composable
internal fun RankedListDetailPane(
    state: ListsUiState,
    activeList: CatalogListSummary,
    collectionState: CatalogCollectionUiState,
    presentation: ViewModePresentation,
    listState: LazyListState,
    gridState: LazyGridState = rememberLazyGridState(),
    onAction: (MainAction) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val canEditManualList = isEditableManualUserList(activeList)
    val activeDraw = state.catalog.generatorFor(activeList.collectionId)?.currentDraw

    RankedDetailBody(
        activeList = activeList,
        activeDraw = activeDraw,
        canEditManualList = canEditManualList,
        canRankInList = resolveCanRankList(activeList, collectionState),
        collectionState = collectionState,
        presentation = presentation,
        readableIds = state.readableEntryIds,
        entryById = state.entryById,
        subscribedFeedIds = state.subscribedFeedIds,
        isResolvingActiveDraw = activeDraw?.isResolvingMusic(state.resolvingMusicEntryId) == true,
        listState = listState,
        gridState = gridState,
        onAction = onAction,
        onOpenCollectionDraw = onOpenCollectionDraw,
        onOpenExternalUrl = onOpenExternalUrl,
    )
}

internal fun hasRankedListFilterOptions(
    activeList: CatalogListSummary,
    collectionState: CatalogCollectionUiState,
): Boolean {
    val showStatus = !activeList.isPriorityScoped && collectionState.isLoaded
    val showTier =
        collectionState.tierCounts.values.any { it > 0 } || collectionState.selectedTier != null
    val showKind = collectionState.kindCounts.size >= 2 || collectionState.selectedKind != null
    return showStatus || showTier || showKind
}

internal fun resolveRankedListActiveFilterCount(
    activeList: CatalogListSummary,
    collectionState: CatalogCollectionUiState,
): Int {
    var count = 0
    if (
        !activeList.isPriorityScoped &&
            collectionState.isLoaded &&
            collectionState.selectedStatus != collectionState.defaultStatus
    ) {
        count += 1
    }
    if (collectionState.selectedTier != null) count += 1
    if (collectionState.selectedKind != null) count += 1
    return count
}

private fun resetRankedListFilters(
    collectionId: String,
    collectionState: CatalogCollectionUiState,
    onAction: (MainAction) -> Unit,
) {
    if (collectionState.selectedStatus != collectionState.defaultStatus) {
        onAction(MainAction.SetCatalogCollectionStatusFilter(collectionId, null))
    }
    if (collectionState.selectedTier != null) {
        onAction(MainAction.SetCatalogCollectionTierFilter(collectionId, null))
    }
    if (collectionState.selectedKind != null) {
        onAction(MainAction.SetCatalogCollectionKindFilter(collectionId, null))
    }
}

@Composable
internal fun RankedListActiveFiltersBar(
    activeList: CatalogListSummary,
    collectionState: CatalogCollectionUiState,
    onAction: (MainAction) -> Unit,
) {
    val colId = activeList.collectionId
    val chips = buildList {
        if (
            !activeList.isPriorityScoped &&
                collectionState.isLoaded &&
                collectionState.selectedStatus != collectionState.defaultStatus
        ) {
            add(
                ActiveFilterChipSpec(
                    label = collectionState.selectedStatus.displayLabel,
                    testTag = "list_active_status_chip",
                    onRemove = {
                        onAction(MainAction.SetCatalogCollectionStatusFilter(colId, null))
                    },
                )
            )
        }
        collectionState.selectedTier?.let { tier ->
            add(
                ActiveFilterChipSpec(
                    label = "Tier $tier",
                    testTag = "list_active_tier_chip",
                    onRemove = {
                        onAction(MainAction.SetCatalogCollectionTierFilter(colId, null))
                    },
                )
            )
        }
        collectionState.selectedKind?.let { kind ->
            add(
                ActiveFilterChipSpec(
                    label = kind.displayLabel,
                    testTag = "list_active_kind_chip",
                    onRemove = {
                        onAction(MainAction.SetCatalogCollectionKindFilter(colId, null))
                    },
                )
            )
        }
    }
    RocheActiveFiltersBar(
        chips = chips,
        onResetAll = { resetRankedListFilters(colId, collectionState, onAction) },
    )
}

@Composable
internal fun RankedListFilterDrawer(
    visible: Boolean,
    activeList: CatalogListSummary,
    collectionState: CatalogCollectionUiState,
    onDismiss: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val colId = activeList.collectionId
    val tierCounts =
        remember(collectionState.tierCounts) {
            TIER_DISPLAY_ORDER.mapNotNull { tier ->
                collectionState.tierCounts[tier]?.takeIf { it > 0 }?.let { tier to it }
            }
        }
    val showStatus = !activeList.isPriorityScoped && collectionState.isLoaded
    val showTier = tierCounts.isNotEmpty() || collectionState.selectedTier != null
    val showKind = collectionState.kindCounts.size >= 2 || collectionState.selectedKind != null
    val hasActiveFilters = resolveRankedListActiveFilterCount(activeList, collectionState) > 0

    RocheFilterDrawerPanel(
        visible = visible,
        hasActiveFilters = hasActiveFilters,
        onResetFilters = { resetRankedListFilters(colId, collectionState, onAction) },
        onDismiss = onDismiss,
        testTag = "list_filter_drawer",
    ) {
        if (showStatus) {
            RankedListStatusFilterSection(
                selectedStatus = collectionState.selectedStatus,
                defaultStatus = collectionState.defaultStatus,
                onSelectStatus = { next ->
                    val override = next.takeUnless { it == collectionState.defaultStatus }
                    onAction(MainAction.SetCatalogCollectionStatusFilter(colId, override))
                },
            )
        }
        if (showTier) {
            RankedListTierFilterSection(
                totalCount = tierCounts.sumOf { it.second },
                tierCounts = tierCounts,
                selectedTier = collectionState.selectedTier,
                onSelectTier = {
                    onAction(MainAction.SetCatalogCollectionTierFilter(colId, it))
                },
            )
        }
        if (showKind) {
            RankedListKindFilterSection(
                totalCount = collectionState.kindCounts.sumOf { it.second },
                kindCounts = collectionState.kindCounts,
                selectedKind = collectionState.selectedKind,
                onSelectKind = {
                    onAction(MainAction.SetCatalogCollectionKindFilter(colId, it))
                },
            )
        }
    }
}

@Composable
private fun RankedListStatusFilterSection(
    selectedStatus: ListStatusFilter,
    defaultStatus: ListStatusFilter,
    onSelectStatus: (ListStatusFilter) -> Unit,
) {
    val toggleStatus: (Boolean, Boolean, Boolean) -> Unit = { newOn, startedOn, finishedOn ->
        val next =
            ListStatusFilter.fromSelection(
                includeNew = newOn,
                includeStarted = startedOn,
                includeFinished = finishedOn,
                fallback = defaultStatus,
            )
        onSelectStatus(next)
    }
    RocheFilterSection(title = "Status") {
        FilterChipPill(
            label = "New",
            selected = selectedStatus.includeNew,
            role = Role.Checkbox,
            onClick = {
                toggleStatus(
                    !selectedStatus.includeNew,
                    selectedStatus.includeStarted,
                    selectedStatus.includeFinished,
                )
            },
            modifier = Modifier.testTag("list_status_new"),
        )
        FilterChipPill(
            label = "Started",
            selected = selectedStatus.includeStarted,
            role = Role.Checkbox,
            onClick = {
                toggleStatus(
                    selectedStatus.includeNew,
                    !selectedStatus.includeStarted,
                    selectedStatus.includeFinished,
                )
            },
            modifier = Modifier.testTag("list_status_started"),
        )
        FilterChipPill(
            label = "Finished",
            selected = selectedStatus.includeFinished,
            role = Role.Checkbox,
            onClick = {
                toggleStatus(
                    selectedStatus.includeNew,
                    selectedStatus.includeStarted,
                    !selectedStatus.includeFinished,
                )
            },
            modifier = Modifier.testTag("list_status_finished"),
        )
    }
}

@Composable
private fun RankedListTierFilterSection(
    totalCount: Int,
    tierCounts: List<Pair<Char, Int>>,
    selectedTier: Char?,
    onSelectTier: (Char?) -> Unit,
) {
    RocheFilterSection(title = "Tier") {
        FilterChipPill(
            label = "All (${formatIntegerCount(totalCount)})",
            selected = selectedTier == null,
            role = Role.RadioButton,
            onClick = { onSelectTier(null) },
            modifier = Modifier.testTag("list_tier_all"),
        )
        tierCounts.forEach { (tier, count) ->
            FilterChipPill(
                label = "Tier $tier (${formatIntegerCount(count)})",
                selected = selectedTier == tier,
                role = Role.RadioButton,
                onClick = { onSelectTier(if (selectedTier == tier) null else tier) },
                modifier = Modifier.testTag("list_tier_${tier.lowercaseChar()}"),
            )
        }
        if (selectedTier != null && tierCounts.none { it.first == selectedTier }) {
            FilterChipPill(
                label = "Tier $selectedTier (0)",
                selected = true,
                role = Role.RadioButton,
                onClick = { onSelectTier(null) },
                modifier = Modifier.testTag("list_tier_${selectedTier.lowercaseChar()}"),
            )
        }
    }
}

@Composable
private fun RankedListKindFilterSection(
    totalCount: Int,
    kindCounts: List<Pair<EntryKind, Int>>,
    selectedKind: EntryKind?,
    onSelectKind: (EntryKind?) -> Unit,
) {
    RocheFilterSection(title = "Media Type") {
        FilterChipPill(
            label = "All (${formatIntegerCount(totalCount)})",
            selected = selectedKind == null,
            role = Role.RadioButton,
            onClick = { onSelectKind(null) },
            modifier = Modifier.testTag("list_kind_all"),
        )
        kindCounts.forEach { (kind, count) ->
            FilterChipPill(
                label = "${kind.displayLabel} (${formatIntegerCount(count)})",
                selected = selectedKind == kind,
                role = Role.RadioButton,
                onClick = { onSelectKind(if (selectedKind == kind) null else kind) },
                modifier = Modifier.testTag("list_kind_${kind.wireValue}"),
            )
        }
        if (selectedKind != null && kindCounts.none { it.first == selectedKind }) {
            FilterChipPill(
                label = "${selectedKind.displayLabel} (0)",
                selected = true,
                role = Role.RadioButton,
                onClick = { onSelectKind(null) },
                modifier = Modifier.testTag("list_kind_${selectedKind.wireValue}"),
            )
        }
    }
}

@Composable
internal fun ListDetailHeaderActions(
    list: CatalogListSummary,
    canRank: Boolean,
    canEditManualList: Boolean,
    selectedKind: EntryKind? = null,
    onRenameList: () -> Unit = {},
    onDeleteList: () -> Unit = {},
    onAction: (MainAction) -> Unit,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (canRank && list.collectionId != STARRED_COLLECTION_ID) {
            HeaderActionButton(
                label = "Rank",
                style = RocheButtonStyle.PRIMARY,
                horizontalPadding = 12.dp,
                onClick = {
                    onAction(
                        MainAction.StartRankingSession(
                            collectionIdOrSlug = list.collectionId,
                            kindFilter = selectedKind,
                        )
                    )
                },
                modifier = Modifier.testTag("companion_rank_list_btn"),
            )
        }
        if (canEditManualList && list.collectionId != STARRED_COLLECTION_ID) {
            ManualListOverflowMenu(
                list = list,
                onRenameList = onRenameList,
                onDeleteList = onDeleteList,
                onAction = onAction,
            )
        }
    }
}

@Composable
private fun ManualListOverflowMenu(
    list: CatalogListSummary,
    onRenameList: () -> Unit,
    onDeleteList: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    var menuExpanded by rememberSaveable(list.collectionId) { mutableStateOf(false) }
    val drawLabel = if (list.generatorEnabled) "Pause Collection Draw" else "Enable Collection Draw"
    val canRenameOrDelete = isManualMutableUserList(list)
    Box {
        RocheIconActionButton(
            contentDescription = "List options",
            outlined = false,
            onClick = { menuExpanded = true },
            modifier = Modifier.testTag("companion_list_more_btn"),
        ) {
            MoreDotsIcon(tint = colors.textSecondary, size = 18.dp)
        }
        RocheDropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
        ) {
            ManualListOverflowItems(
                list = list,
                drawLabel = drawLabel,
                canRenameOrDelete = canRenameOrDelete,
                onDismiss = { menuExpanded = false },
                onRenameList = onRenameList,
                onDeleteList = onDeleteList,
                onAction = onAction,
            )
        }
    }
}

@Composable
private fun ManualListOverflowItems(
    list: CatalogListSummary,
    drawLabel: String,
    canRenameOrDelete: Boolean,
    onDismiss: () -> Unit,
    onRenameList: () -> Unit,
    onDeleteList: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    DropdownMenuItem(
        text = { Text(text = drawLabel, color = colors.textPrimary) },
        onClick = {
            onDismiss()
            onAction(
                MainAction.SetCollectionGeneratorEnabled(
                    collectionIdOrSlug = list.collectionId,
                    enabled = !list.generatorEnabled,
                )
            )
        },
        modifier = Modifier.testTag("companion_toggle_draw_btn"),
    )
    DropdownMenuItem(
        text = { Text("+ Log & Add Entry", color = colors.accentBlue) },
        onClick = {
            onDismiss()
            onAction(
                MainAction.OpenQuickLogSheet(
                    defaultToWant = false,
                    targetCollectionId = list.collectionId,
                    targetCollectionTitle = list.title,
                    prefillKind = EntryKind.inferQuickLogKindForCollection(list),
                )
            )
        },
    )
    if (canRenameOrDelete) {
        DropdownMenuItem(
            text = { Text("Rename list", color = colors.textPrimary) },
            onClick = {
                onDismiss()
                onRenameList()
            },
            modifier = Modifier.testTag("companion_rename_list_btn"),
        )
        DropdownMenuItem(
            text = { Text("Delete list", color = colors.accentIndianRed) },
            onClick = {
                onDismiss()
                onDeleteList()
            },
            modifier = Modifier.testTag("companion_delete_list_btn"),
        )
    }
}

@Composable
private fun RankedDetailBody(
    activeList: CatalogListSummary,
    activeDraw: CollectionDrawSnapshot?,
    canEditManualList: Boolean,
    canRankInList: Boolean,
    collectionState: CatalogCollectionUiState,
    presentation: ViewModePresentation,
    readableIds: Set<String>,
    entryById: Map<String, com.grayvines.roche.model.InboxEntry>,
    subscribedFeedIds: Set<String>,
    isResolvingActiveDraw: Boolean,
    listState: LazyListState,
    gridState: LazyGridState,
    onAction: (MainAction) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    if (collectionState.entries.isEmpty() && activeDraw == null) {
        val canShowPreloadEmpty =
            !activeList.isDynamic && !activeList.hasGenerator && activeList.entryCount == 0
        if (collectionState.isLoaded || canShowPreloadEmpty) {
            RankedDetailEmptyState(activeList, canEditManualList, collectionState, onAction)
        }
        return
    }
    if (presentation.viewMode == DisplayViewMode.LIST) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            RankedDetailLazyColumn(
                activeList = activeList,
                activeDraw = activeDraw,
                canRankInList = canRankInList,
                collectionState = collectionState,
                readableIds = readableIds,
                subscribedFeedIds = subscribedFeedIds,
                isResolvingActiveDraw = isResolvingActiveDraw,
                isWide = maxWidth >= SCORE_MARK_WIDE_BREAKPOINT,
                listState = listState,
                onAction = onAction,
                onOpenCollectionDraw = onOpenCollectionDraw,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        }
    } else {
        RankedDetailCoverGrid(
            activeList = activeList,
            activeDraw = activeDraw,
            canRankInList = canRankInList,
            collectionState = collectionState,
            presentation = presentation,
            readableIds = readableIds,
            entryById = entryById,
            subscribedFeedIds = subscribedFeedIds,
            isResolvingActiveDraw = isResolvingActiveDraw,
            gridState = gridState,
            onAction = onAction,
            onOpenCollectionDraw = onOpenCollectionDraw,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
}

@Composable
private fun RankedDetailEmptyState(
    activeList: CatalogListSummary,
    canEditManualList: Boolean,
    collectionState: CatalogCollectionUiState,
    onAction: (MainAction) -> Unit,
) {
    val hasActiveFilter =
        collectionState.selectedTier != null ||
            collectionState.selectedKind != null ||
            collectionState.selectedStatus != collectionState.defaultStatus
    val noun = if (collectionState.allTotalCount == 1) "entry" else "entries"
    when {
        collectionState.isLoaded && collectionState.allTotalCount == 0 ->
            RankedDetailEmptyCard(activeList, canEditManualList, onAction)
        hasActiveFilter ->
            RocheEmptyStateCard(
                title = "No matching entries",
                body = "No entries in ${activeList.title} match the active filters.",
                ctaLabel = "Clear filters",
                onCta = {
                    onAction(
                        MainAction.SetCatalogCollectionStatusFilter(activeList.collectionId, null)
                    )
                    onAction(
                        MainAction.SetCatalogCollectionTierFilter(activeList.collectionId, null)
                    )
                    onAction(
                        MainAction.SetCatalogCollectionKindFilter(activeList.collectionId, null)
                    )
                },
                scrollable = true,
            )
        collectionState.selectedStatus == ListStatusFilter.ENGAGED &&
            collectionState.allTotalCount > 0 ->
            RocheEmptyStateCard(
                title = "No started or finished entries",
                body =
                    "${formatIntegerCount(collectionState.allTotalCount)} $noun in " +
                        "${activeList.title} haven't been started yet.",
                ctaLabel = "Show all (${formatIntegerCount(collectionState.allTotalCount)})",
                onCta = {
                    onAction(
                        MainAction.SetCatalogCollectionStatusFilter(
                            activeList.collectionId,
                            ListStatusFilter.ALL,
                        )
                    )
                },
                scrollable = true,
            )
        else -> RankedDetailEmptyCard(activeList, canEditManualList, onAction)
    }
}

@Composable
private fun RankedDetailLazyColumn(
    activeList: CatalogListSummary,
    activeDraw: CollectionDrawSnapshot?,
    canRankInList: Boolean,
    collectionState: CatalogCollectionUiState,
    readableIds: Set<String>,
    subscribedFeedIds: Set<String>,
    isResolvingActiveDraw: Boolean,
    isWide: Boolean,
    listState: LazyListState,
    onAction: (MainAction) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val rankedEntries = collectionState.entries
    AutoLoadMoreEffect(
        listState = listState,
        loadedCount = rankedEntries.size,
        hasMore = collectionState.hasMore,
        isLoadingMore = collectionState.isLoadingMore,
        onLoadMore = { onAction(MainAction.LoadMoreCatalogCollection) },
    )
    LazyColumn(
        state = listState,
        contentPadding =
            PaddingValues(
                start = 14.dp,
                end = 14.dp,
                top = 12.dp,
                bottom = STACKED_FAB_LIST_BOTTOM_PADDING,
            ),
        modifier = Modifier.fillMaxSize(),
    ) {
        if (activeDraw != null) {
            item(key = "active_draw_${activeDraw.collectionId}_${activeDraw.entryId}") {
                ActiveCollectionDrawListCard(
                    draw = activeDraw,
                    onAction = onAction,
                    onOpen = { onOpenCollectionDraw(activeDraw) },
                    isResolvingMusic = isResolvingActiveDraw,
                    readableIds = readableIds,
                    subscribedFeedIds = subscribedFeedIds,
                )
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
        rankedDetailEntryItems(
            rankedEntries = rankedEntries,
            activeList = activeList,
            canRankInList = canRankInList,
            collectionState = collectionState,
            readableIds = readableIds,
            subscribedFeedIds = subscribedFeedIds,
            isWide = isWide,
            colors = colors,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
        )
        if (collectionState.isLoadingMore) {
            item(key = "lists_loading_more") {
                RocheLoadingMoreFooter(isLoadingMore = true)
            }
        }
    }
}

private fun LazyListScope.rankedDetailEntryItems(
    rankedEntries: List<RankedCatalogEntry>,
    activeList: CatalogListSummary,
    canRankInList: Boolean,
    collectionState: CatalogCollectionUiState,
    readableIds: Set<String>,
    subscribedFeedIds: Set<String>,
    isWide: Boolean,
    colors: com.grayvines.roche.ui.theme.RocheColors,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    itemsIndexed(
        items = rankedEntries,
        key = { _, item -> "${activeList.collectionId}_${item.entry.id}" },
    ) { idx, item ->
        val prevTier = if (idx > 0) rankedEntries[idx - 1].tier else null
        RankedLazyCardRowItem(
            item = item,
            activeList = activeList,
            canRankInList = resolveRowCanRank(item, collectionState, activeList, canRankInList),
            selectedKind = collectionState.selectedKind,
            readableIds = readableIds,
            subscribedFeedIds = subscribedFeedIds,
            isWide = isWide,
            isFirst = idx == 0,
            isLast = idx == rankedEntries.lastIndex,
            isTierBreak = idx > 0 && item.tier != prevTier && prevTier != null,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
            colors = colors,
        )
    }
}

internal fun resolveCanRankList(
    activeList: CatalogListSummary?,
    collectionState: CatalogCollectionUiState,
): Boolean {
    if (activeList == null || activeList.collectionId == STARRED_COLLECTION_ID) return false
    val selectedKind = collectionState.selectedKind
    val isManualNonPriority = !activeList.isDynamic && !activeList.isPriorityScoped
    if (selectedKind != null) {
        val kindCount =
            if (collectionState.isLoaded) {
                collectionState.kindCounts.firstOrNull { it.first == selectedKind }?.second ?: 0
            } else {
                0
            }
        return kindCount >= 2
    }
    if (isManualNonPriority && collectionState.isLoaded && collectionState.kindCounts.size > 1) {
        return false
    }
    val total = if (collectionState.isLoaded) collectionState.totalCount else activeList.entryCount
    return total >= 2
}

internal fun resolveRowCanRank(
    item: RankedCatalogEntry,
    collectionState: CatalogCollectionUiState,
    activeList: CatalogListSummary,
    canRankInList: Boolean,
): Boolean {
    if (activeList.collectionId == STARRED_COLLECTION_ID) return false
    val isManualMixed =
        !activeList.isDynamic &&
            !activeList.isPriorityScoped &&
            collectionState.isLoaded &&
            collectionState.kindCounts.size > 1
    if (isManualMixed) {
        val sameKindCount =
            collectionState.kindCounts.firstOrNull { it.first == item.entry.kind }?.second ?: 0
        val minNeeded = if (item.isUnranked) 1 else 2
        return sameKindCount >= minNeeded
    }
    if (!item.isUnranked) return canRankInList
    val poolCount =
        if (collectionState.isLoaded) collectionState.totalCount else activeList.entryCount
    return poolCount >= 1
}

private val TIER_DISPLAY_ORDER = listOf('S', 'A', 'B', 'C', 'D')

@Composable
private fun RankedDetailEmptyCard(
    activeList: CatalogListSummary,
    canEditManualList: Boolean,
    onAction: (MainAction) -> Unit,
) {
    RocheEmptyStateCard(
        title = "No entries in ${activeList.title} yet",
        body = "Log movies, albums, books, games, or star/finish items to build this list.",
        ctaLabel = if (canEditManualList) "+ Log & Add Entry" else "+ Log Entry",
        onCta = {
            onAction(
                MainAction.OpenQuickLogSheet(
                    defaultToWant = false,
                    targetCollectionId = activeList.collectionId.takeIf { canEditManualList },
                    targetCollectionTitle = activeList.title.takeIf { canEditManualList },
                    prefillKind = EntryKind.inferQuickLogKindForCollection(activeList),
                )
            )
        },
        scrollable = true,
    )
}

internal data class RankedEntryItemActions(
    val onOpen: (() -> Unit)?,
    val onOpenContextSheet: () -> Unit,
    val onRemoveFromList: (() -> Unit)?,
)

@Composable
internal fun resolveRankedEntryItemActions(
    item: RankedCatalogEntry,
    activeList: CatalogListSummary,
    canRankInList: Boolean,
    readableIds: Set<String>,
    subscribedFeedIds: Set<String>,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    selectedKind: EntryKind? = null,
): RankedEntryItemActions {
    val onOpenVideo = resolveVideoOpenCallback(onOpenExternalUrl)
    val onOpen =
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
            onOpenVideo = onOpenVideo,
            subscribedFeedIds = subscribedFeedIds,
            onOpenFeed = { onAction(MainAction.FilterByFeed(it)) },
        )
    val canModifySourceList = isManualMutableUserList(activeList)
    val removeAction =
        if (canModifySourceList) {
            { onAction(MainAction.RemoveWantEntry(activeList.collectionId, item.entry.id)) }
        } else {
            null
        }
    val openContextSheet = {
        onAction(
            MainAction.OpenCatalogEntryContextSheet(
                buildRankedRowContextTarget(
                    item = item,
                    activeList = activeList,
                    canModifySourceList = canModifySourceList,
                    canRankInList = canRankInList,
                    selectedKind = selectedKind,
                )
            )
        )
    }
    return RankedEntryItemActions(onOpen, openContextSheet, removeAction)
}

@Composable
private fun RankedLazyCardRowItem(
    item: RankedCatalogEntry,
    activeList: CatalogListSummary,
    canRankInList: Boolean,
    selectedKind: EntryKind?,
    readableIds: Set<String>,
    subscribedFeedIds: Set<String>,
    isWide: Boolean,
    isFirst: Boolean,
    isLast: Boolean,
    isTierBreak: Boolean,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    colors: com.grayvines.roche.ui.theme.RocheColors,
) {
    val actions =
        resolveRankedEntryItemActions(
            item = item,
            activeList = activeList,
            canRankInList = canRankInList,
            readableIds = readableIds,
            subscribedFeedIds = subscribedFeedIds,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
            selectedKind = selectedKind,
        )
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
        if (!isFirst) {
            HorizontalDivider(
                color = colors.border,
                thickness = if (isTierBreak) 2.dp else 1.dp,
            )
        }
        RankedEntryTableRow(
            item = item,
            isWide = isWide,
            showQualityMeta = !activeList.isPriorityScoped,
            onOpen = actions.onOpen,
            onOpenContextSheet = actions.onOpenContextSheet,
            onRemoveFromList = actions.onRemoveFromList,
        )
    }
}

internal fun buildRankedRowContextTarget(
    item: RankedCatalogEntry,
    activeList: CatalogListSummary,
    canModifySourceList: Boolean,
    canRankInList: Boolean,
    selectedKind: EntryKind? = null,
): CatalogEntryContextTarget =
    CatalogEntryContextTarget(
        entry = item.entry,
        sourceCollectionId = activeList.collectionId,
        sourceCollectionTitle = activeList.title,
        canModifySourceList = canModifySourceList,
        canRankInSourceList = canRankInList,
        sourceKindFilter = selectedKind,
        rank = item.rank.takeUnless { item.isUnranked },
        tier = item.tier,
    )

@Composable
private fun RankedEntryTableRow(
    item: RankedCatalogEntry,
    isWide: Boolean,
    showQualityMeta: Boolean,
    onOpen: (() -> Unit)?,
    onOpenContextSheet: () -> Unit,
    onRemoveFromList: (() -> Unit)?,
) {
    val colors = LocalRocheColors.current
    val deArrow =
        rememberDeArrowUi(
            url = item.entry.url,
            originalTitle = item.entry.title,
            originalThumbnailUrl = item.entry.thumbnailUrl,
        )
    RocheCatalogEntryRow(
        title = deArrow.displayTitle,
        subtitle = item.entry.subtitleLine,
        onClick = onOpen ?: onOpenContextSheet,
        onLongClick = onOpenContextSheet,
        onLongClickLabel = "More entry actions",
        contentPadding =
            PaddingValues(
                start = 12.dp,
                end = if (onRemoveFromList != null) 4.dp else 12.dp,
                top = 9.dp,
                bottom = 9.dp,
            ),
        horizontalSpacing = 8.dp,
        metaSpacing = 1.dp,
        modifier = Modifier.testTag("ranked_entry_row_${item.entry.id}"),
        leadingContent = {
            Text(
                text = if (item.isUnranked) "—" else item.rank.toString(),
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                textAlign = TextAlign.End,
                modifier = Modifier.width(24.dp),
            )
            CatalogCoverThumbnail(
                thumbnailUrl = deArrow.primaryThumbnailUrl,
                fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
                preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
                kind = item.entry.kind,
                size = 36.dp,
            )
        },
        trailingContent = {
            RankedEntryTrailingCluster(
                item = item,
                displayTitle = deArrow.displayTitle,
                isWide = isWide,
                showQualityMeta = showQualityMeta,
                onRemoveFromList = onRemoveFromList,
            )
        },
    )
}

@Composable
private fun RankedEntryTrailingCluster(
    item: RankedCatalogEntry,
    displayTitle: String,
    isWide: Boolean,
    showQualityMeta: Boolean,
    onRemoveFromList: (() -> Unit)?,
) {
    val colors = LocalRocheColors.current
    val tier = item.tier
    if (showQualityMeta && tier != null) {
        if (isWide) {
            RankedScoreMark(
                scoreOutOfTen = item.scoreOutOfTen,
                variance = item.variance,
                tier = tier,
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = String.format(Locale.US, "%.1f", item.scoreOutOfTen),
                color = colors.textSecondary,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.testTag("ranked_entry_score_${item.entry.id}"),
            )
            TierBadgePill(tier = tier)
        }
    }
    if (onRemoveFromList != null) {
        RocheIconActionButton(
            contentDescription = "Remove ${stripInlineMathDelimiters(displayTitle)} from list",
            outlined = false,
            onClick = onRemoveFromList,
            modifier = Modifier.testTag("companion_remove_list_entry_${item.entry.id}"),
        ) {
            Text(text = "✕", color = colors.textMuted, fontSize = 13.sp)
        }
    }
}

@Composable
private fun RankedScoreMark(scoreOutOfTen: Double, variance: Double, tier: Char?) {
    val colors = LocalRocheColors.current
    val markColor = tier?.let { resolveTierColor(it, colors) } ?: colors.accentVerdigris
    Canvas(modifier = Modifier.size(width = 72.dp, height = 12.dp)) {
        val midY = size.height * 0.5f
        val fraction = (scoreOutOfTen / 10.0).toFloat().coerceIn(0.05f, 0.95f)
        val cx = size.width * fraction
        val sigma = sqrt(variance.coerceAtLeast(0.0)).toFloat()
        val halfW = (size.width * (sigma * 0.14f)).coerceIn(3.dp.toPx(), size.width * 0.22f)
        val x1 = (cx - halfW).coerceAtLeast(2f)
        val x2 = (cx + halfW).coerceAtMost(size.width - 2f)

        drawLine(
            colors.border,
            Offset(0f, midY),
            Offset(size.width, midY),
            strokeWidth = 1.2.dp.toPx(),
        )
        drawLine(
            colors.controlOutline.copy(alpha = 0.5f),
            Offset(size.width * 0.5f, 2.dp.toPx()),
            Offset(size.width * 0.5f, size.height - 2.dp.toPx()),
            strokeWidth = 1.dp.toPx(),
        )
        drawLine(
            color = markColor.copy(alpha = 0.45f),
            start = Offset(x1, midY),
            end = Offset(x2, midY),
            strokeWidth = 2.2.dp.toPx(),
            cap = StrokeCap.Round,
        )
        drawCircle(color = markColor, radius = 3.dp.toPx(), center = Offset(cx, midY))
    }
}

private val SCORE_MARK_WIDE_BREAKPOINT = 600.dp

internal fun isEditableManualUserList(list: CatalogListSummary?): Boolean =
    list != null && !list.isDynamic && list.role == CollectionRole.LIST && !list.isPriorityScoped

internal fun isManualMutableUserList(list: CatalogListSummary?): Boolean =
    isEditableManualUserList(list) &&
        list != null &&
        !list.hasGenerator &&
        list.collectionId != STARRED_COLLECTION_ID
