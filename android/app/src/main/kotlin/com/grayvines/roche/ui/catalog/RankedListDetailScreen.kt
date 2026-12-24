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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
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
import com.grayvines.roche.ui.components.AutoLoadMoreEffect
import com.grayvines.roche.ui.components.CatalogCoverThumbnail
import com.grayvines.roche.ui.components.CoverViewPresentation
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.MoreDotsIcon
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheCatalogEntryRow
import com.grayvines.roche.ui.components.RocheDropdownMenu
import com.grayvines.roche.ui.components.RocheEmptyStateCard
import com.grayvines.roche.ui.components.RocheFilterStripRow
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheLoadingMoreFooter
import com.grayvines.roche.ui.components.RocheStripTab
import com.grayvines.roche.ui.components.STACKED_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.TierBadgePill
import com.grayvines.roche.ui.components.ViewModeMenuButton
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
    presentation: CoverViewPresentation,
    listState: LazyListState,
    gridState: LazyGridState = rememberLazyGridState(),
    onAction: (MainAction) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val tierCounts =
        remember(collectionState.tierCounts) {
            TIER_DISPLAY_ORDER.mapNotNull { tier ->
                collectionState.tierCounts[tier]?.takeIf { it > 0 }?.let { tier to it }
            }
        }
    val canEditManualList = isEditableManualUserList(activeList)
    val activeDraw = state.catalog.generatorFor(activeList.collectionId)?.currentDraw
    val effectiveTotalCount =
        if (collectionState.isLoaded) collectionState.totalCount else activeList.entryCount

    Column(modifier = Modifier.fillMaxSize()) {
        RankedListFilterStrips(
            activeList = activeList,
            collectionState = collectionState,
            tierCounts = tierCounts,
            presentation = presentation,
            onAction = onAction,
        )
        RankedDetailBody(
            activeList = activeList,
            activeDraw = activeDraw,
            canEditManualList = canEditManualList,
            canRankInList = effectiveTotalCount >= 2,
            collectionState = collectionState,
            presentation = presentation,
            readableIds = state.readableEntryIds,
            subscribedFeedIds = state.subscribedFeedIds,
            listState = listState,
            gridState = gridState,
            onAction = onAction,
            onOpenCollectionDraw = onOpenCollectionDraw,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
}

@Composable
private fun RankedListFilterStrips(
    activeList: CatalogListSummary,
    collectionState: CatalogCollectionUiState,
    tierCounts: List<Pair<Char, Int>>,
    presentation: CoverViewPresentation,
    onAction: (MainAction) -> Unit,
) {
    val showStatusStrip = !activeList.isPriorityScoped && collectionState.isLoaded
    val showTierStrip = tierCounts.isNotEmpty() || collectionState.selectedTier != null
    val showKindStrip = collectionState.kindCounts.size >= 2 || collectionState.selectedKind != null
    val viewModeAction: @Composable () -> Unit = {
        ListViewModeButton(presentation, onAction)
    }

    if (showStatusStrip) {
        ListStatusFilterStrip(
            selectedStatus = collectionState.selectedStatus,
            defaultStatus = collectionState.defaultStatus,
            engagedCount = collectionState.totalCount,
            allCount = collectionState.allTotalCount,
            onSelectStatus = {
                onAction(MainAction.SetCatalogCollectionStatusFilter(activeList.collectionId, it))
            },
            content = viewModeAction,
        )
    }
    if (showTierStrip) {
        ListTierFilterStrip(
            totalCount = tierCounts.sumOf { it.second },
            tierCounts = tierCounts,
            selectedTier = collectionState.selectedTier,
            onSelectTier = {
                onAction(MainAction.SetCatalogCollectionTierFilter(activeList.collectionId, it))
            },
            content = viewModeAction.takeUnless { showStatusStrip },
        )
    }
    if (showKindStrip) {
        ListKindFilterStrip(
            totalCount = collectionState.kindCounts.sumOf { it.second },
            kindCounts = collectionState.kindCounts,
            selectedKind = collectionState.selectedKind,
            onSelectKind = {
                onAction(MainAction.SetCatalogCollectionKindFilter(activeList.collectionId, it))
            },
            content = viewModeAction.takeUnless { showStatusStrip || showTierStrip },
        )
    }
    if (!showStatusStrip && !showTierStrip && !showKindStrip) {
        ListViewModeOnlyBar(content = viewModeAction)
    }
}

@Composable
private fun ListViewModeButton(
    presentation: CoverViewPresentation,
    onAction: (MainAction) -> Unit,
) {
    ViewModeMenuButton(
        config = presentation.config,
        defaultConfig = presentation.defaultConfig,
        aspectBucket = presentation.aspectBucket,
        onViewModeChange = { change ->
            onAction(MainAction.UpdateViewMode(presentation.scopeKey, change))
        },
        testTagPrefix = "lists_view_mode",
    )
}

@Composable
private fun ListViewModeOnlyBar(content: @Composable () -> Unit) {
    val colors = LocalRocheColors.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        content()
    }
    HorizontalDivider(color = colors.border, thickness = 1.dp)
}

@Composable
internal fun ListDetailHeaderActions(
    list: CatalogListSummary,
    canRank: Boolean,
    canEditManualList: Boolean,
    onRenameList: () -> Unit = {},
    onDeleteList: () -> Unit = {},
    onAction: (MainAction) -> Unit,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (canRank) {
            HeaderActionButton(
                label = "Rank",
                style = RocheButtonStyle.PRIMARY,
                horizontalPadding = 12.dp,
                onClick = { onAction(MainAction.StartRankingSession(list.collectionId)) },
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
private fun ListStatusFilterStrip(
    selectedStatus: ListStatusFilter,
    defaultStatus: ListStatusFilter,
    engagedCount: Int,
    allCount: Int,
    onSelectStatus: (ListStatusFilter) -> Unit,
    content: (@Composable () -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    RocheFilterStripRow(trailingAction = content) {
        ListStatusFilter.entries.forEach { status ->
            val label =
                when {
                    status == ListStatusFilter.ENGAGED &&
                        defaultStatus == ListStatusFilter.ENGAGED ->
                        "${status.displayLabel} (${formatIntegerCount(engagedCount)})"
                    status == ListStatusFilter.ALL && defaultStatus == ListStatusFilter.ENGAGED ->
                        "${status.displayLabel} (${formatIntegerCount(allCount)})"
                    else -> status.displayLabel
                }
            RocheStripTab(
                label = label,
                selected = selectedStatus == status,
                onClick = { onSelectStatus(status) },
                modifier = Modifier.testTag("list_status_${status.wireValue}"),
            )
        }
    }
    HorizontalDivider(color = colors.border, thickness = 1.dp)
}

@Composable
private fun ListTierFilterStrip(
    totalCount: Int,
    tierCounts: List<Pair<Char, Int>>,
    selectedTier: Char?,
    onSelectTier: (Char?) -> Unit,
    content: (@Composable () -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    RocheFilterStripRow(trailingAction = content) {
        RocheStripTab(
            label = "All (${formatIntegerCount(totalCount)})",
            selected = selectedTier == null,
            onClick = { onSelectTier(null) },
            modifier = Modifier.testTag("list_tier_all"),
        )
        tierCounts.forEach { (tier, count) ->
            RocheStripTab(
                label = "$tier ($count)",
                selected = selectedTier == tier,
                onClick = { onSelectTier(tier) },
                modifier = Modifier.testTag("list_tier_${tier.lowercaseChar()}"),
            )
        }
        if (selectedTier != null && tierCounts.none { it.first == selectedTier }) {
            RocheStripTab(
                label = "$selectedTier (0)",
                selected = true,
                onClick = { onSelectTier(selectedTier) },
                modifier = Modifier.testTag("list_tier_${selectedTier.lowercaseChar()}"),
            )
        }
    }
    HorizontalDivider(color = colors.border, thickness = 1.dp)
}

@Composable
private fun ListKindFilterStrip(
    totalCount: Int,
    kindCounts: List<Pair<EntryKind, Int>>,
    selectedKind: EntryKind?,
    onSelectKind: (EntryKind?) -> Unit,
    content: (@Composable () -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    RocheFilterStripRow(trailingAction = content) {
        RocheStripTab(
            label = "All Types (${formatIntegerCount(totalCount)})",
            selected = selectedKind == null,
            onClick = { onSelectKind(null) },
            modifier = Modifier.testTag("list_kind_all"),
        )
        kindCounts.forEach { (kind, count) ->
            RocheStripTab(
                label = "${kind.displayLabel} (${formatIntegerCount(count)})",
                selected = selectedKind == kind,
                onClick = { onSelectKind(kind) },
                modifier = Modifier.testTag("list_kind_${kind.wireValue}"),
            )
        }
        if (selectedKind != null && kindCounts.none { it.first == selectedKind }) {
            RocheStripTab(
                label = "${selectedKind.displayLabel} (0)",
                selected = true,
                onClick = { onSelectKind(selectedKind) },
                modifier = Modifier.testTag("list_kind_${selectedKind.wireValue}"),
            )
        }
    }
    HorizontalDivider(color = colors.border, thickness = 1.dp)
}

@Composable
private fun RankedDetailBody(
    activeList: CatalogListSummary,
    activeDraw: CollectionDrawSnapshot?,
    canEditManualList: Boolean,
    canRankInList: Boolean,
    collectionState: CatalogCollectionUiState,
    presentation: CoverViewPresentation,
    readableIds: Set<String>,
    subscribedFeedIds: Set<String>,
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
            subscribedFeedIds = subscribedFeedIds,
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
                )
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
        itemsIndexed(
            items = rankedEntries,
            key = { _, item -> "${activeList.collectionId}_${item.entry.id}" },
        ) { idx, item ->
            val prevTier = if (idx > 0) rankedEntries[idx - 1].tier else null
            RankedLazyCardRowItem(
                item = item,
                activeList = activeList,
                canRankInList = resolveRowCanRank(item, collectionState, activeList, canRankInList),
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
        if (collectionState.isLoadingMore) {
            item(key = "lists_loading_more") {
                RocheLoadingMoreFooter(isLoadingMore = true)
            }
        }
    }
}

internal fun resolveRowCanRank(
    item: RankedCatalogEntry,
    collectionState: CatalogCollectionUiState,
    activeList: CatalogListSummary,
    canRankInList: Boolean,
): Boolean {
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
            onOpenCatalogDetail = { onAction(MainAction.OpenCatalogDetailSheet(it)) },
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
                buildRankedRowContextTarget(item, activeList, canModifySourceList, canRankInList)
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
): CatalogEntryContextTarget =
    CatalogEntryContextTarget(
        entry = item.entry,
        sourceCollectionId = activeList.collectionId,
        sourceCollectionTitle = activeList.title,
        canModifySourceList = canModifySourceList,
        canRankInSourceList = canRankInList,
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
            if (
                !deArrow.primaryThumbnailUrl.isNullOrBlank() || item.entry.kind == EntryKind.ALBUM
            ) {
                CatalogCoverThumbnail(
                    thumbnailUrl = deArrow.primaryThumbnailUrl,
                    fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
                    preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
                    kind = item.entry.kind,
                    size = 36.dp,
                )
            }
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
