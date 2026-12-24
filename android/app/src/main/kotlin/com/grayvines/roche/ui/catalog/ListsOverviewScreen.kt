package com.grayvines.roche.ui.catalog

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.PROTECTED_SYSTEM_COLLECTION_IDS
import com.grayvines.roche.core.SORT_TITLE_COMPARATOR
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.ui.components.BackArrowIcon
import com.grayvines.roche.ui.components.CatalogCoverThumbnail
import com.grayvines.roche.ui.components.CoverViewPresentation
import com.grayvines.roche.ui.components.RocheAlertDialog
import com.grayvines.roche.ui.components.RocheFilterFunnelButton
import com.grayvines.roche.ui.components.RocheFormModalBottomSheet
import com.grayvines.roche.ui.components.RocheHairlineDivider
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheModalBottomSheet
import com.grayvines.roche.ui.components.RocheOutlinedTextField
import com.grayvines.roche.ui.components.RocheRefreshableTabScaffold
import com.grayvines.roche.ui.components.RocheSheetActionCardGroup
import com.grayvines.roche.ui.components.RocheSheetActionSpec
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.RocheTabLoadingState
import com.grayvines.roche.ui.components.RocheTabTopHeader
import com.grayvines.roche.ui.components.STACKED_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.SheetActionFooter
import com.grayvines.roche.ui.components.TopHeaderCountPill
import com.grayvines.roche.ui.components.ViewModeMenuButton
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.shell.ListsUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.isUnpinnedDestination
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

@Composable
fun MediaCompanionScreen(
    state: ListsUiState,
    onAction: (MainAction) -> Unit,
    listState: LazyListState = rememberLazyListState(),
    gridState: LazyGridState = rememberLazyGridState(),
    overviewScrollState: ScrollState = rememberScrollState(),
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit = {},
    onOpenExternalUrl: (String) -> Unit = {},
) {
    val lists = state.catalog.lists
    val overlays = rememberListsOverlayState(lists)
    val activeList =
        remember(lists, state.selectedCatalogCollectionId) {
            state.selectedCatalogCollectionId?.let { id ->
                lists.firstOrNull { it.collectionId == id }
            }
        }
    val activeCollection = resolveActiveCollectionState(activeList, state.activeCollection)
    val activePresentation =
        rememberCatalogListViewPresentation(
            activeList = activeList,
            activeCollection = activeCollection,
            overrides = state.settings.viewModeOverrides,
        )
    var showFilterDrawer by rememberSaveable(activeList?.collectionId) { mutableStateOf(false) }
    val hasActiveListFilters =
        activeList != null && hasRankedListFilterOptions(activeList, activeCollection)
    LaunchedEffect(hasActiveListFilters) {
        if (!hasActiveListFilters) {
            showFilterDrawer = false
        }
    }

    BackHandler(enabled = activeList != null) { onAction(MainAction.SelectCatalogCollection(null)) }
    MediaCompanionScaffold(
        state = state,
        lists = lists,
        activeList = activeList,
        activeCollection = activeCollection,
        activePresentation = activePresentation,
        showFilterDrawer = showFilterDrawer,
        onToggleFilterDrawer = { showFilterDrawer = !showFilterDrawer },
        onDismissFilterDrawer = { showFilterDrawer = false },
        overlays = overlays,
        listState = listState,
        gridState = gridState,
        overviewScrollState = overviewScrollState,
        onAction = onAction,
        onOpenCollectionDraw = onOpenCollectionDraw,
        onOpenExternalUrl = onOpenExternalUrl,
    )
    ListsManagementOverlays(lists = lists, overlays = overlays, onAction = onAction)
}

@Composable
private fun MediaCompanionScaffold(
    state: ListsUiState,
    lists: List<CatalogListSummary>,
    activeList: CatalogListSummary?,
    activeCollection: CatalogCollectionUiState,
    activePresentation: CoverViewPresentation?,
    showFilterDrawer: Boolean,
    onToggleFilterDrawer: () -> Unit,
    onDismissFilterDrawer: () -> Unit,
    overlays: ListsOverlayState,
    listState: LazyListState,
    gridState: LazyGridState,
    overviewScrollState: ScrollState,
    onAction: (MainAction) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    RocheRefreshableTabScaffold(
        isRefreshing = state.isManualRefreshing,
        onRefresh = { onAction(MainAction.ManualRefresh) },
        pullToRefreshTestTag = "lists_pull_to_refresh",
        modifier = Modifier.testTag("lists_companion_screen"),
        header = {
            MediaCompanionHeader(
                state = state,
                activeList = activeList,
                activeCollection = activeCollection,
                activePresentation = activePresentation,
                showFilterDrawer = showFilterDrawer,
                onToggleFilterDrawer = onToggleFilterDrawer,
                overlays = overlays,
                onAction = onAction,
            )
        },
        subHeader = {
            if (activeList != null && !showFilterDrawer) {
                RankedListActiveFiltersBar(activeList, activeCollection, onAction)
            }
        },
        drawer = {
            if (activeList != null && hasRankedListFilterOptions(activeList, activeCollection)) {
                RankedListFilterDrawer(
                    visible = showFilterDrawer,
                    activeList = activeList,
                    collectionState = activeCollection,
                    onDismiss = onDismissFilterDrawer,
                    onAction = onAction,
                )
            }
        },
    ) {
        MediaCompanionBody(
            state = state,
            lists = lists,
            activeList = activeList,
            activeCollection = activeCollection,
            activePresentation = activePresentation,
            listState = listState,
            gridState = gridState,
            overviewScrollState = overviewScrollState,
            onAction = onAction,
            onLongPressList = { overlays.contextListId = it.collectionId },
            onOpenCollectionDraw = onOpenCollectionDraw,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
}

@Composable
private fun MediaCompanionHeader(
    state: ListsUiState,
    activeList: CatalogListSummary?,
    activeCollection: CatalogCollectionUiState,
    activePresentation: CoverViewPresentation?,
    showFilterDrawer: Boolean,
    onToggleFilterDrawer: () -> Unit,
    overlays: ListsOverlayState,
    onAction: (MainAction) -> Unit,
) {
    ListsTopHeaderBar(
        activeList = activeList,
        activeCollection = activeCollection,
        activePresentation = activePresentation,
        countBadge = resolveListsHeaderCount(state, activeList, activeCollection),
        canRankActiveList = resolveDetailTotalCount(activeList, activeCollection) >= 2,
        showBackToHome = activeList == null && state.settings.isUnpinnedDestination(AppTab.LISTS),
        showFilterDrawer = showFilterDrawer,
        onToggleFilterDrawer = onToggleFilterDrawer,
        onBackToHome = { onAction(MainAction.SelectTab(AppTab.HOME)) },
        onBackToOverview = { onAction(MainAction.SelectCatalogCollection(null)) },
        onRenameList = { overlays.renameListId = it.collectionId },
        onDeleteList = { overlays.deleteListId = it.collectionId },
        onAction = onAction,
    )
}

private fun resolveListsHeaderCount(
    state: ListsUiState,
    activeList: CatalogListSummary?,
    activeCollection: CatalogCollectionUiState,
): String? {
    val lists = state.catalog.lists
    if (state.isInitialLoading && activeList == null && lists.isEmpty()) return null
    val count =
        if (activeList != null) {
            resolveDetailHeaderCount(activeList, activeCollection)
        } else {
            lists.count { !it.isDynamic || it.entryCount > 0 || it.generatorEnabled }
        }
    return formatIntegerCount(count)
}

private fun resolveDetailTotalCount(
    activeList: CatalogListSummary?,
    activeCollection: CatalogCollectionUiState,
): Int = if (activeCollection.isLoaded) activeCollection.totalCount else activeList?.entryCount ?: 0

private fun resolveDetailHeaderCount(
    activeList: CatalogListSummary?,
    activeCollection: CatalogCollectionUiState,
): Int =
    if (activeCollection.isLoaded) {
        activeCollection.filteredTotalCount
    } else {
        activeList?.entryCount ?: 0
    }

private fun resolveActiveCollectionState(
    activeList: CatalogListSummary?,
    loaded: CatalogCollectionUiState,
): CatalogCollectionUiState =
    if (activeList != null && loaded.collectionId == activeList.collectionId) {
        loaded
    } else {
        CatalogCollectionUiState(collectionId = activeList?.collectionId)
    }

@Composable
private fun MediaCompanionBody(
    state: ListsUiState,
    lists: List<CatalogListSummary>,
    activeList: CatalogListSummary?,
    activeCollection: CatalogCollectionUiState,
    activePresentation: CoverViewPresentation?,
    listState: LazyListState,
    gridState: LazyGridState,
    overviewScrollState: ScrollState,
    onAction: (MainAction) -> Unit,
    onLongPressList: (CatalogListSummary) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    if (activeList == null && state.isInitialLoading && lists.isEmpty()) {
        RocheTabLoadingState(label = "Loading lists…", testTag = "lists_loading_state")
    } else if (activeList == null || activePresentation == null) {
        ListsOverviewPane(
            lists = lists,
            overviewScrollState = overviewScrollState,
            onOpenList = { onAction(MainAction.SelectCatalogCollection(it)) },
            onLongPressList = onLongPressList,
        )
    } else {
        RankedListDetailPane(
            state = state,
            activeList = activeList,
            collectionState = activeCollection,
            presentation = activePresentation,
            listState = listState,
            gridState = gridState,
            onAction = onAction,
            onOpenCollectionDraw = onOpenCollectionDraw,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
}

@Composable
private fun ListsTopHeaderBar(
    activeList: CatalogListSummary?,
    activeCollection: CatalogCollectionUiState,
    activePresentation: CoverViewPresentation?,
    countBadge: String?,
    canRankActiveList: Boolean,
    showBackToHome: Boolean,
    showFilterDrawer: Boolean,
    onToggleFilterDrawer: () -> Unit,
    onBackToHome: () -> Unit,
    onBackToOverview: () -> Unit,
    onRenameList: (CatalogListSummary) -> Unit,
    onDeleteList: (CatalogListSummary) -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    if (activeList == null) {
        RocheTabTopHeader(
            title = "Lists",
            badgeText = countBadge,
            onBackToHome = onBackToHome.takeIf { showBackToHome },
        )
    } else {
        val hasFilters = hasRankedListFilterOptions(activeList, activeCollection)
        val activeFilterCount = resolveRankedListActiveFilterCount(activeList, activeCollection)
        RocheTabTopHeader(
            title = activeList.title,
            badgeText = countBadge,
            showCastButton = false,
            navigationAction = { ListDetailBackButton(onBackToOverview) },
        ) {
            ListDetailTopBarTrailingActions(
                activeList = activeList,
                activePresentation = activePresentation,
                canRankActiveList = canRankActiveList,
                hasFilters = hasFilters,
                showFilterDrawer = showFilterDrawer,
                activeFilterCount = activeFilterCount,
                onToggleFilterDrawer = onToggleFilterDrawer,
                onRenameList = { onRenameList(activeList) },
                onDeleteList = { onDeleteList(activeList) },
                onAction = onAction,
            )
        }
    }
}

@Composable
private fun ListDetailBackButton(onBack: () -> Unit) {
    val colors = LocalRocheColors.current
    RocheIconActionButton(
        contentDescription = "Back to Lists",
        outlined = false,
        onClick = onBack,
        modifier = Modifier.testTag("lists_back_to_overview_btn"),
    ) {
        BackArrowIcon(
            tint = colors.accentBlue,
            size = 19.dp,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

@Composable
private fun ListDetailTopBarTrailingActions(
    activeList: CatalogListSummary,
    activePresentation: CoverViewPresentation?,
    canRankActiveList: Boolean,
    hasFilters: Boolean,
    showFilterDrawer: Boolean,
    activeFilterCount: Int,
    onToggleFilterDrawer: () -> Unit,
    onRenameList: () -> Unit,
    onDeleteList: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    if (hasFilters) {
        RocheFilterFunnelButton(
            expanded = showFilterDrawer,
            activeCount = activeFilterCount,
            contentDescription = "Filter list",
            onClick = onToggleFilterDrawer,
            modifier = Modifier.testTag("list_filter_btn"),
        )
    }
    if (activePresentation != null) {
        ViewModeMenuButton(
            config = activePresentation.config,
            defaultConfig = activePresentation.defaultConfig,
            aspectBucket = activePresentation.aspectBucket,
            onViewModeChange = { change ->
                onAction(MainAction.UpdateViewMode(activePresentation.scopeKey, change))
            },
            testTagPrefix = "lists_view_mode",
        )
    }
    ListDetailHeaderActions(
        list = activeList,
        canRank = canRankActiveList,
        canEditManualList = isEditableManualUserList(activeList),
        onRenameList = onRenameList,
        onDeleteList = onDeleteList,
        onAction = onAction,
    )
}

@Composable
private fun ListsOverviewPane(
    lists: List<CatalogListSummary>,
    overviewScrollState: ScrollState,
    onOpenList: (String) -> Unit,
    onLongPressList: (CatalogListSummary) -> Unit,
) {
    val manualLists =
        remember(lists) {
            lists
                .filter { !it.isDynamic }
                .sortedWith(
                    compareByDescending<CatalogListSummary> { it.generatorEnabled }
                        .thenByDescending { it.entryCount }
                        .thenBy(SORT_TITLE_COMPARATOR) { it.title }
                )
        }
    val activeDynamic =
        remember(lists) {
            lists
                .filter { it.isDynamic && it.entryCount > 0 }
                .sortedWith(
                    compareByDescending<CatalogListSummary> { it.entryCount }
                        .thenBy(SORT_TITLE_COMPARATOR) { it.title }
                )
        }
    val emptyDynamic =
        remember(lists) {
            lists
                .filter { it.isDynamic && it.entryCount == 0 }
                .sortedWith(compareBy(SORT_TITLE_COMPARATOR) { it.title })
        }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isWide = maxWidth >= LISTS_WIDE_BREAKPOINT
        Column(
            modifier =
                Modifier.fillMaxSize()
                    .verticalScroll(overviewScrollState)
                    .padding(
                        start = 14.dp,
                        end = 14.dp,
                        top = 12.dp,
                        bottom = STACKED_FAB_LIST_BOTTOM_PADDING,
                    ),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            YourListsOverviewSection(
                manualLists = manualLists,
                isWide = isWide,
                onOpenList = onOpenList,
                onLongPressList = onLongPressList,
            )
            if (activeDynamic.isNotEmpty() || emptyDynamic.isNotEmpty()) {
                MediaTypeOverviewSection(
                    activeDynamic = activeDynamic,
                    emptyDynamic = emptyDynamic,
                    isWide = isWide,
                    onOpenList = onOpenList,
                )
            }
        }
    }
}

@Composable
private fun YourListsOverviewSection(
    manualLists: List<CatalogListSummary>,
    isWide: Boolean,
    onOpenList: (String) -> Unit,
    onLongPressList: (CatalogListSummary) -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = "YOUR LISTS",
            color = colors.textMuted,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.8.sp,
            modifier = Modifier.padding(horizontal = 2.dp).semantics { heading() },
        )
        if (manualLists.isEmpty()) {
            RocheSurfaceCard {
                Text(
                    text = "No custom lists yet. Tap + to create one.",
                    color = colors.textMuted,
                    fontSize = 12.5.sp,
                    modifier = Modifier.padding(14.dp),
                )
            }
        } else {
            OverviewListCardGroup(
                summaries = manualLists,
                isWide = isWide,
                onOpenList = onOpenList,
                onLongPressList = onLongPressList,
            )
        }
    }
}

@Composable
private fun MediaTypeOverviewSection(
    activeDynamic: List<CatalogListSummary>,
    emptyDynamic: List<CatalogListSummary>,
    isWide: Boolean,
    onOpenList: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "BY MEDIA TYPE",
                color = colors.textMuted,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.8.sp,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = "${activeDynamic.size} active · ${emptyDynamic.size} empty",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.5.sp,
            )
        }
        if (activeDynamic.isNotEmpty()) {
            OverviewListCardGroup(
                summaries = activeDynamic,
                isWide = isWide,
                onOpenList = onOpenList,
            )
        }
        if (emptyDynamic.isNotEmpty()) {
            EmptyDynamicListsGrid(
                emptyLists = emptyDynamic,
                columns = if (isWide) 3 else 2,
                onOpenList = onOpenList,
            )
        }
    }
}

@Composable
private fun OverviewListCardGroup(
    summaries: List<CatalogListSummary>,
    isWide: Boolean,
    onOpenList: (String) -> Unit,
    onLongPressList: ((CatalogListSummary) -> Unit)? = null,
) {
    RocheSurfaceCard {
        summaries.forEachIndexed { idx, summary ->
            if (idx > 0) {
                RocheHairlineDivider()
            }
            val longPressAction =
                if (onLongPressList != null && canManageCustomList(summary)) {
                    { onLongPressList(summary) }
                } else {
                    null
                }
            ListOverviewRow(
                summary = summary,
                showThumbs = isWide,
                onOpen = { onOpenList(summary.collectionId) },
                onLongPress = longPressAction,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ListOverviewRow(
    summary: CatalogListSummary,
    showThumbs: Boolean,
    onOpen: () -> Unit,
    onLongPress: (() -> Unit)? = null,
) {
    val clickModifier =
        if (onLongPress != null) {
            Modifier.combinedClickable(
                onClick = onOpen,
                onLongClick = onLongPress,
                onLongClickLabel = "List options",
            )
        } else {
            Modifier.clickable(onClick = onOpen)
        }

    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 56.dp)
                .then(clickModifier)
                .semantics { role = Role.Button }
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .testTag("list_overview_row_${summary.collectionId}"),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ListOverviewTextColumn(
            summary = summary,
            modifier = Modifier.weight(1f).padding(end = 10.dp),
        )
        ListOverviewTrailingControls(
            summary = summary,
            showFullThumbs = showThumbs,
        )
    }
}

@Composable
private fun ListOverviewTrailingControls(
    summary: CatalogListSummary,
    showFullThumbs: Boolean,
) {
    val previewThumbs = summary.previewThumbnails
    if (previewThumbs.isEmpty()) return
    val visibleThumbs = if (showFullThumbs) previewThumbs else previewThumbs.take(3)
    val thumbSize = if (showFullThumbs) 28.dp else 24.dp
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        visibleThumbs.forEach { preview ->
            CatalogCoverThumbnail(
                thumbnailUrl = preview.thumbnailUrl,
                kind = preview.kind,
                size = thumbSize,
            )
        }
    }
}

@Composable
private fun ListOverviewTextColumn(
    summary: CatalogListSummary,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val headlineFamily = currentHeadlineFontFamily()
    val countLabel = formatListOverviewCountLabel(summary)
    val subText = resolveOverviewSubtitle(summary)
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = remember(summary.title) { formatInlineMathAnnotated(summary.title) },
                color = colors.textPrimary,
                fontFamily = headlineFamily,
                fontSize = 15.5.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            TopHeaderCountPill(text = countLabel)
            if (summary.generatorEnabled) {
                OverviewDrawPill()
            }
        }
        if (subText.isNotBlank()) {
            Text(
                text = subText,
                color = colors.textMuted,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun OverviewDrawPill() {
    val colors = LocalRocheColors.current
    Box(
        modifier =
            Modifier.clip(RocheShapes.Pill)
                .background(colors.accentVerdigris.copy(alpha = 0.14f))
                .padding(horizontal = 6.dp, vertical = 1.dp)
    ) {
        Text(
            text = "Draw",
            color = colors.accentVerdigris,
            fontFamily = FontFamily.Monospace,
            fontSize = 9.5.sp,
            fontWeight = FontWeight.Normal,
        )
    }
}

private fun resolveOverviewSubtitle(summary: CatalogListSummary): String =
    when {
        summary.generatorEnabled ->
            "Collection draw active · ${formatIntegerCount(summary.poolRemainingCount)} left"
        summary.collectionId == STARRED_COLLECTION_ID -> "Saved favorites from Inbox & catalog"
        else -> ""
    }

@Composable
private fun EmptyDynamicListsGrid(
    emptyLists: List<CatalogListSummary>,
    columns: Int,
    onOpenList: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Card
    val rows = remember(emptyLists, columns) { emptyLists.chunked(columns) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        rows.forEach { chunk ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                chunk.forEach { item ->
                    Row(
                        modifier =
                            Modifier.weight(1f)
                                .heightIn(min = 48.dp)
                                .clip(shape)
                                .background(colors.surface)
                                .border(1.dp, colors.border, shape)
                                .clickable { onOpenList(item.collectionId) }
                                .semantics { role = Role.Button }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = remember(item.title) { stripInlineMathDelimiters(item.title) },
                            color = colors.textSecondary,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "0",
                            color = colors.textMuted,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                        )
                    }
                }
                repeat(columns - chunk.size) { Spacer(modifier = Modifier.weight(1f)) }
            }
        }
    }
}

internal fun canManageCustomList(list: CatalogListSummary): Boolean =
    !list.isDynamic &&
        list.role == CollectionRole.LIST &&
        !list.isPriorityScoped &&
        list.collectionId !in PROTECTED_SYSTEM_COLLECTION_IDS

private class ListsOverlayState(
    contextListIdState: androidx.compose.runtime.MutableState<String?>,
    renameListIdState: androidx.compose.runtime.MutableState<String?>,
    deleteListIdState: androidx.compose.runtime.MutableState<String?>,
) {
    var contextListId by contextListIdState
    var renameListId by renameListIdState
    var deleteListId by deleteListIdState
}

@Composable
private fun rememberListsOverlayState(lists: List<CatalogListSummary>): ListsOverlayState {
    val contextListId = rememberSaveable { mutableStateOf<String?>(null) }
    val renameListId = rememberSaveable { mutableStateOf<String?>(null) }
    val deleteListId = rememberSaveable { mutableStateOf<String?>(null) }
    val state = remember { ListsOverlayState(contextListId, renameListId, deleteListId) }
    LaunchedEffect(lists, state.contextListId, state.renameListId, state.deleteListId) {
        val validIds = lists.mapTo(HashSet()) { it.collectionId }
        if (state.contextListId != null && state.contextListId !in validIds) {
            state.contextListId = null
        }
        if (state.renameListId != null && state.renameListId !in validIds) {
            state.renameListId = null
        }
        if (state.deleteListId != null && state.deleteListId !in validIds) {
            state.deleteListId = null
        }
    }
    return state
}

@Composable
private fun ListsManagementOverlays(
    lists: List<CatalogListSummary>,
    overlays: ListsOverlayState,
    onAction: (MainAction) -> Unit,
) {
    val contextList =
        overlays.contextListId?.let { id -> lists.firstOrNull { it.collectionId == id } }
    if (contextList != null) {
        ListContextActionSheet(
            list = contextList,
            onDismiss = { overlays.contextListId = null },
            onRename = {
                overlays.contextListId = null
                overlays.renameListId = contextList.collectionId
            },
            onDelete = {
                overlays.contextListId = null
                overlays.deleteListId = contextList.collectionId
            },
        )
    }
    val renameList =
        overlays.renameListId?.let { id -> lists.firstOrNull { it.collectionId == id } }
    if (renameList != null) {
        RenameCustomListBottomSheet(
            collectionId = renameList.collectionId,
            currentTitle = renameList.title,
            onDismiss = { overlays.renameListId = null },
            onRename = { newTitle ->
                overlays.renameListId = null
                onAction(MainAction.RenameCustomCatalogList(renameList.collectionId, newTitle))
            },
        )
    }
    val deleteList =
        overlays.deleteListId?.let { id -> lists.firstOrNull { it.collectionId == id } }
    if (deleteList != null) {
        DeleteCustomListConfirmDialog(
            listTitle = deleteList.title,
            onDismiss = { overlays.deleteListId = null },
            onConfirm = {
                overlays.deleteListId = null
                onAction(MainAction.DeleteCustomCatalogList(deleteList.collectionId))
            },
        )
    }
}

internal fun formatListOverviewCountLabel(summary: CatalogListSummary): String =
    if (summary.hasGenerator && summary.poolTotalCount > 0) {
        val completed = summary.poolCompletedCount.coerceIn(0, summary.poolTotalCount)
        "${formatIntegerCount(completed)} / ${formatIntegerCount(summary.poolTotalCount)}"
    } else {
        formatIntegerCount(summary.entryCount)
    }

internal fun formatListContextCountSubtitle(list: CatalogListSummary): String =
    if (list.hasGenerator && list.poolTotalCount > 0) {
        val completed = list.poolCompletedCount.coerceIn(0, list.poolTotalCount)
        "${formatIntegerCount(completed)} / ${formatIntegerCount(list.poolTotalCount)} completed"
    } else {
        val countNoun = if (list.entryCount == 1) "entry" else "entries"
        "${formatIntegerCount(list.entryCount)} $countNoun"
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ListContextActionSheet(
    list: CatalogListSummary,
    onDismiss: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = LocalRocheColors.current
    RocheModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .testTag("list_context_sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = remember(list.title) { formatInlineMathAnnotated(list.title) },
                    color = colors.textPrimary,
                    fontFamily = currentHeadlineFontFamily(),
                    fontSize = 18.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = formatListContextCountSubtitle(list),
                    color = colors.textMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                )
            }
            RocheSheetActionCardGroup(
                actions =
                    listOf(
                        RocheSheetActionSpec(
                            label = "Rename List",
                            onClick = onRename,
                            modifier = Modifier.testTag("list_ctx_rename_btn"),
                        ),
                        RocheSheetActionSpec(
                            label = "Delete List",
                            textColor = colors.accentIndianRed,
                            onClick = onDelete,
                            modifier = Modifier.testTag("list_ctx_delete_btn"),
                        ),
                    )
            )
            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

@Composable
private fun RenameCustomListBottomSheet(
    collectionId: String,
    currentTitle: String,
    onDismiss: () -> Unit,
    onRename: (String) -> Unit,
) {
    var title by rememberSaveable(collectionId) { mutableStateOf(currentTitle) }
    val trimmed = title.trim()
    val hasUnsavedChanges = trimmed != currentTitle.trim()
    val canSave = trimmed.isNotEmpty() && hasUnsavedChanges
    RocheFormModalBottomSheet(
        hasUnsavedChanges = hasUnsavedChanges,
        guardKey = collectionId,
        onDismiss = onDismiss,
    ) { guard ->
        CustomListTitleFormBody(
            heading = "Rename List",
            title = title,
            onTitleChange = { title = it },
            placeholder = null,
            confirmLabel = "Save",
            confirmEnabled = canSave,
            fieldTestTag = "rename_list_title_field",
            cancelTestTag = "rename_list_cancel_btn",
            confirmTestTag = "rename_list_confirm_btn",
            onCancel = guard.requestDismiss,
            onConfirm = { if (canSave) onRename(trimmed) },
        )
    }
}

@Composable
private fun DeleteCustomListConfirmDialog(
    listTitle: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val cleanTitle = remember(listTitle) { stripInlineMathDelimiters(listTitle) }
    RocheAlertDialog(
        title = "Delete list?",
        onDismissRequest = onDismiss,
        text = {
            Text(
                text =
                    "Delete \"$cleanTitle\"? The list and its rankings will be removed, while entries stay in your catalog.",
                color = colors.textSecondary,
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.testTag("delete_list_confirm_btn"),
            ) {
                Text("Delete", color = colors.accentIndianRed)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(CANCEL_BUTTON_LABEL, color = colors.textSecondary)
            }
        },
    )
}

@Composable
internal fun CreateCustomListBottomSheet(
    onDismiss: () -> Unit,
    onCreate: (String) -> Unit,
) {
    var title by rememberSaveable { mutableStateOf("") }
    val trimmed = title.trim()
    val hasUnsavedChanges = trimmed.isNotEmpty()
    RocheFormModalBottomSheet(
        hasUnsavedChanges = hasUnsavedChanges,
        onDismiss = onDismiss,
    ) { guard ->
        CustomListTitleFormBody(
            heading = "Create Custom List",
            title = title,
            onTitleChange = { title = it },
            placeholder = "e.g. Sci-Fi Canon",
            confirmLabel = "Create List",
            confirmEnabled = trimmed.isNotEmpty(),
            fieldTestTag = "create_list_title_field",
            cancelTestTag = "create_list_cancel_btn",
            confirmTestTag = "create_list_confirm_btn",
            onCancel = guard.requestDismiss,
            onConfirm = { if (trimmed.isNotEmpty()) onCreate(trimmed) },
        )
    }
}

@Composable
private fun CustomListTitleFormBody(
    heading: String,
    title: String,
    onTitleChange: (String) -> Unit,
    placeholder: String?,
    confirmLabel: String,
    confirmEnabled: Boolean,
    fieldTestTag: String,
    cancelTestTag: String,
    confirmTestTag: String,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = heading,
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 18.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.semantics { heading() },
        )
        RocheOutlinedTextField(
            value = title,
            onValueChange = onTitleChange,
            label = { Text("List title") },
            placeholder = placeholder?.let { hint -> { Text(hint) } },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            onKeyboardAction = { if (confirmEnabled) onConfirm() },
            modifier = Modifier.fillMaxWidth().testTag(fieldTestTag),
        )
        SheetActionFooter(
            confirmLabel = confirmLabel,
            confirmEnabled = confirmEnabled,
            cancelLabel = CANCEL_BUTTON_LABEL,
            cancelTestTag = cancelTestTag,
            confirmTestTag = confirmTestTag,
            onCancel = onCancel,
            onConfirm = onConfirm,
        )
        Spacer(modifier = Modifier.height(14.dp))
    }
}

private const val CANCEL_BUTTON_LABEL = "Cancel"

internal val LISTS_WIDE_BREAKPOINT = 480.dp
