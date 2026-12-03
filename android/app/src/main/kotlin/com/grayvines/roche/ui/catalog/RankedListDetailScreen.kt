@file:Suppress("TooManyFunctions")

package com.grayvines.roche.ui.catalog

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DropdownMenu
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.catalog.generatorFor
import com.grayvines.roche.data.catalog.inferForCollection
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.components.CatalogCoverThumbnail
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheCatalogEntryRow
import com.grayvines.roche.ui.components.RocheEmptyStateCard
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheLoadMoreFooter
import com.grayvines.roche.ui.components.RocheStripTab
import com.grayvines.roche.ui.components.TierBadgePill
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.components.lazyGroupedCardRow
import com.grayvines.roche.ui.components.resolveCatalogEntryOpenAction
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainUiState
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import kotlin.math.sqrt

@Composable
internal fun RankedListDetailPane(
    state: MainUiState,
    activeList: CatalogListSummary,
    collectionState: CatalogCollectionUiState,
    listState: LazyListState,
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
        ListDetailSubHeader(
            list = activeList,
            canRank = effectiveTotalCount >= 2,
            canEditManualList = canEditManualList,
            onBack = { onAction(MainAction.SelectCatalogCollection(null)) },
            onAction = onAction,
        )
        if (tierCounts.isNotEmpty()) {
            ListTierFilterStrip(
                totalCount = effectiveTotalCount,
                tierCounts = tierCounts,
                selectedTier = collectionState.selectedTier,
                onSelectTier = { tier ->
                    onAction(
                        MainAction.SetCatalogCollectionTierFilter(activeList.collectionId, tier)
                    )
                },
            )
        }
        if (collectionState.kindCounts.size >= 2 || collectionState.selectedKind != null) {
            ListKindFilterStrip(
                totalCount = effectiveTotalCount,
                kindCounts = collectionState.kindCounts,
                selectedKind = collectionState.selectedKind,
                onSelectKind = { kind ->
                    onAction(
                        MainAction.SetCatalogCollectionKindFilter(activeList.collectionId, kind)
                    )
                },
            )
        }
        RankedDetailBody(
            activeList = activeList,
            activeDraw = activeDraw,
            canEditManualList = canEditManualList,
            canRankInList = effectiveTotalCount >= 2,
            collectionState = collectionState,
            readableIds = state.readableEntryIds,
            listState = listState,
            onAction = onAction,
            onOpenCollectionDraw = onOpenCollectionDraw,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
}

@Composable
private fun ListDetailSubHeader(
    list: CatalogListSummary,
    canRank: Boolean,
    canEditManualList: Boolean,
    onBack: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val headlineFamily = currentHeadlineFontFamily()
    Row(
        modifier =
            Modifier.fillMaxWidth().padding(start = 6.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RocheIconActionButton(
            contentDescription = "Back to Lists",
            outlined = false,
            onClick = onBack,
            modifier = Modifier.testTag("lists_back_to_overview_btn"),
        ) {
            Text(text = "←", color = colors.accentBlue, fontSize = 18.sp)
        }
        Text(
            text = list.title,
            color = colors.textPrimary,
            fontFamily = headlineFamily,
            fontSize = 16.5.sp,
            fontWeight = FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        ListDetailHeaderActions(list, canRank, canEditManualList, onAction)
    }
    HorizontalDivider(color = colors.border, thickness = 1.dp)
}

@Composable
private fun ListDetailHeaderActions(
    list: CatalogListSummary,
    canRank: Boolean,
    canEditManualList: Boolean,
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
            ManualListOverflowMenu(list = list, onAction = onAction)
        }
    }
}

@Composable
private fun ManualListOverflowMenu(
    list: CatalogListSummary,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    var menuExpanded by rememberSaveable(list.collectionId) { mutableStateOf(false) }
    val drawLabel = if (list.generatorEnabled) "Pause Daily Draw" else "Enable Daily Draw"
    Box {
        RocheIconActionButton(
            contentDescription = "List options",
            outlined = false,
            onClick = { menuExpanded = true },
            modifier = Modifier.testTag("companion_list_more_btn"),
        ) {
            Text(
                text = "⋯",
                color = colors.textSecondary,
                fontSize = 18.sp,
                fontWeight = FontWeight.Medium,
            )
        }
        DropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
            containerColor = colors.surfaceElevated,
        ) {
            DropdownMenuItem(
                text = { Text(text = drawLabel, color = colors.textPrimary) },
                onClick = {
                    menuExpanded = false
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
                    menuExpanded = false
                    onAction(
                        MainAction.OpenQuickLogSheet(
                            defaultToWant = false,
                            targetCollectionId = list.collectionId,
                            targetCollectionTitle = list.title,
                            prefillKind = EntryKind.inferForCollection(list),
                        )
                    )
                },
            )
        }
    }
}

@Composable
private fun ListTierFilterStrip(
    totalCount: Int,
    tierCounts: List<Pair<Char, Int>>,
    selectedTier: Char?,
    onSelectTier: (Char?) -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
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
    }
    HorizontalDivider(color = colors.border, thickness = 1.dp)
}

@Composable
private fun ListKindFilterStrip(
    totalCount: Int,
    kindCounts: List<Pair<EntryKind, Int>>,
    selectedKind: EntryKind?,
    onSelectKind: (EntryKind?) -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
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

@Suppress("LongParameterList")
@Composable
private fun RankedDetailBody(
    activeList: CatalogListSummary,
    activeDraw: CollectionDrawSnapshot?,
    canEditManualList: Boolean,
    canRankInList: Boolean,
    collectionState: CatalogCollectionUiState,
    readableIds: Set<String>,
    listState: LazyListState,
    onAction: (MainAction) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    if (collectionState.entries.isEmpty() && activeDraw == null) {
        if (collectionState.isLoaded || activeList.entryCount == 0) {
            if (collectionState.selectedTier != null || collectionState.selectedKind != null) {
                val colors = LocalRocheColors.current
                Box(
                    modifier = Modifier.fillMaxSize().padding(32.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "No entries in ${activeList.title} match this filter.",
                        color = colors.textMuted,
                        fontSize = 13.sp,
                    )
                }
            } else {
                RankedDetailEmptyCard(activeList, canEditManualList, onAction)
            }
        }
        return
    }
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        RankedDetailLazyColumn(
            activeList = activeList,
            activeDraw = activeDraw,
            canRankInList = canRankInList,
            collectionState = collectionState,
            readableIds = readableIds,
            isWide = maxWidth >= LISTS_WIDE_BREAKPOINT,
            listState = listState,
            onAction = onAction,
            onOpenCollectionDraw = onOpenCollectionDraw,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun RankedDetailLazyColumn(
    activeList: CatalogListSummary,
    activeDraw: CollectionDrawSnapshot?,
    canRankInList: Boolean,
    collectionState: CatalogCollectionUiState,
    readableIds: Set<String>,
    isWide: Boolean,
    listState: LazyListState,
    onAction: (MainAction) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val rankedEntries = collectionState.entries
    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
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
                canRankInList = canRankInList,
                readableIds = readableIds,
                isWide = isWide,
                isFirst = idx == 0,
                isLast = idx == rankedEntries.lastIndex,
                isTierBreak = idx > 0 && item.tier != prevTier && prevTier != null,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
                colors = colors,
            )
        }
        if (collectionState.hasMore) {
            item(key = "lists_load_more") {
                val remaining =
                    (collectionState.filteredTotalCount - rankedEntries.size).coerceAtLeast(0)
                RocheLoadMoreFooter(
                    remaining = remaining,
                    isLoadingMore = collectionState.isLoadingMore,
                    onLoadMore = { onAction(MainAction.LoadMoreCatalogCollection) },
                    buttonTestTag = "lists_load_more_btn",
                )
            }
        }
        item(key = "ranked_bottom_spacer") { Spacer(modifier = Modifier.height(72.dp)) }
    }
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
                    prefillKind = EntryKind.inferForCollection(activeList),
                )
            )
        },
        scrollable = true,
    )
}

@Suppress("LongParameterList")
@Composable
private fun RankedLazyCardRowItem(
    item: RankedCatalogEntry,
    activeList: CatalogListSummary,
    canRankInList: Boolean,
    readableIds: Set<String>,
    isWide: Boolean,
    isFirst: Boolean,
    isLast: Boolean,
    isTierBreak: Boolean,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    colors: com.grayvines.roche.ui.theme.RocheColors,
) {
    val onOpen =
        resolveCatalogEntryOpenAction(
            entryId = item.entry.id,
            externalUrl = item.entry.url,
            readableIds = readableIds,
            onOpenReader = { onAction(MainAction.OpenReader(it)) },
            onOpenExternalUrl = onOpenExternalUrl,
            entryKind = item.entry.kind,
            onOpenCatalogDetail = { onAction(MainAction.OpenCatalogDetailSheet(it)) },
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
            onOpen = onOpen,
            onOpenContextSheet = openContextSheet,
            onRemoveFromList = removeAction,
        )
    }
}

private fun buildRankedRowContextTarget(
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
        rank = item.rank,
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
    RocheCatalogEntryRow(
        title = item.entry.title,
        subtitle = item.entry.subtitleLine,
        onClick = onOpen ?: onOpenContextSheet,
        onLongClick = onOpenContextSheet,
        onLongClickLabel = "More entry actions",
        metaSpacing = 1.dp,
        modifier = Modifier.testTag("ranked_entry_row_${item.entry.id}"),
        leadingContent = {
            Text(
                text = item.rank.toString(),
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                textAlign = TextAlign.End,
                modifier = Modifier.width(24.dp),
            )
            if (!item.entry.thumbnailUrl.isNullOrBlank() || item.entry.kind == EntryKind.ALBUM) {
                CatalogCoverThumbnail(item.entry.thumbnailUrl, item.entry.kind, size = 36.dp)
            }
        },
        trailingContent = {
            RankedEntryTrailingCluster(item, isWide, showQualityMeta, onRemoveFromList)
        },
    )
}

@Composable
private fun RankedEntryTrailingCluster(
    item: RankedCatalogEntry,
    isWide: Boolean,
    showQualityMeta: Boolean,
    onRemoveFromList: (() -> Unit)?,
) {
    val colors = LocalRocheColors.current
    if (showQualityMeta && isWide) {
        RankedScoreMark(scoreOutOfTen = item.scoreOutOfTen, variance = item.variance)
    }
    if (showQualityMeta && item.tier != null) {
        TierBadgePill(tier = item.tier)
    }
    if (onRemoveFromList != null) {
        RocheIconActionButton(
            contentDescription = "Remove ${item.entry.title} from list",
            outlined = false,
            onClick = onRemoveFromList,
            modifier = Modifier.testTag("companion_remove_list_entry_${item.entry.id}"),
        ) {
            Text(text = "✕", color = colors.textMuted, fontSize = 13.sp)
        }
    }
}

@Composable
private fun RankedScoreMark(scoreOutOfTen: Double, variance: Double) {
    val colors = LocalRocheColors.current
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
            color = colors.accentVerdigris.copy(alpha = 0.45f),
            start = Offset(x1, midY),
            end = Offset(x2, midY),
            strokeWidth = 2.2.dp.toPx(),
            cap = StrokeCap.Round,
        )
        drawCircle(color = colors.accentVerdigris, radius = 3.dp.toPx(), center = Offset(cx, midY))
    }
}

internal fun isEditableManualUserList(list: CatalogListSummary?): Boolean =
    list != null && !list.isDynamic && list.role == CollectionRole.LIST && !list.isPriorityScoped

internal fun isManualMutableUserList(list: CatalogListSummary?): Boolean =
    isEditableManualUserList(list) &&
        list != null &&
        !list.hasGenerator &&
        list.collectionId != STARRED_COLLECTION_ID
