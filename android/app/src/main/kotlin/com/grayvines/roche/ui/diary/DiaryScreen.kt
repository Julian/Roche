@file:Suppress("MagicNumber")

package com.grayvines.roche.ui.diary

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.DiaryKindFilter
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.DisplayViewMode
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.ViewModeChange
import com.grayvines.roche.ui.components.ActiveFilterChipSpec
import com.grayvines.roche.ui.components.AutoLoadMoreEffect
import com.grayvines.roche.ui.components.CatalogCoverThumbnail
import com.grayvines.roche.ui.components.FilterChipPill
import com.grayvines.roche.ui.components.MoreDotsIcon
import com.grayvines.roche.ui.components.RocheActiveFiltersBar
import com.grayvines.roche.ui.components.RocheAlertDialog
import com.grayvines.roche.ui.components.RocheCatalogEntryRow
import com.grayvines.roche.ui.components.RocheEmptyStateCard
import com.grayvines.roche.ui.components.RocheFilterDrawerPanel
import com.grayvines.roche.ui.components.RocheFilterFunnelButton
import com.grayvines.roche.ui.components.RocheFilterSection
import com.grayvines.roche.ui.components.RocheFormModalBottomSheet
import com.grayvines.roche.ui.components.RocheHairlineDivider
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheLoadingMoreFooter
import com.grayvines.roche.ui.components.RocheOutlinedTextField
import com.grayvines.roche.ui.components.RocheRefreshableTabScaffold
import com.grayvines.roche.ui.components.RocheSegmentedOption
import com.grayvines.roche.ui.components.RocheSegmentedTrack
import com.grayvines.roche.ui.components.RocheTabLoadingState
import com.grayvines.roche.ui.components.RocheTabTopHeader
import com.grayvines.roche.ui.components.STACKED_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.SheetActionFooter
import com.grayvines.roche.ui.components.TierBadgePill
import com.grayvines.roche.ui.components.ViewModeMenuButton
import com.grayvines.roche.ui.components.ViewModePresentation
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.components.resolveCatalogEntryOpenAction
import com.grayvines.roche.ui.components.resolveVideoOpenCallback
import com.grayvines.roche.ui.components.rocheAnimateItem
import com.grayvines.roche.ui.shell.DiaryScreenUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.isUnpinnedDestination
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import java.time.LocalDate

@Composable
fun DiaryScreen(
    state: DiaryScreenUiState,
    onAction: (MainAction) -> Unit,
    listState: LazyListState = rememberLazyListState(),
    gridState: LazyGridState = rememberLazyGridState(),
    onOpenExternalUrl: (String) -> Unit = {},
) {
    val diary = state.diary
    var editingLogId by rememberSaveable { mutableStateOf<String?>(null) }
    var showFilterDrawer by rememberSaveable { mutableStateOf(false) }
    val editingLog =
        remember(editingLogId, diary.entries) {
            editingLogId?.let { id -> diary.entries.firstOrNull { it.id == id } }
        }
    val viewPresentation =
        remember(
            diary.entries,
            diary.kindFilter,
            diary.nonSongKindCounts,
            state.settings.viewModeOverrides,
        ) {
            resolveDiaryViewPresentation(
                entries = diary.entries,
                kindFilter = diary.kindFilter,
                overrides = state.settings.viewModeOverrides,
                nonSongKindCounts = diary.nonSongKindCounts,
            )
        }
    val isDiaryLoading = (state.isInitialLoading || !diary.isLoaded) && diary.entries.isEmpty()

    DiaryTabScaffold(
        state = state,
        diary = diary,
        viewPresentation = viewPresentation,
        isDiaryLoading = isDiaryLoading,
        showFilterDrawer = showFilterDrawer,
        onToggleFilterDrawer = { showFilterDrawer = !showFilterDrawer },
        onDismissFilterDrawer = { showFilterDrawer = false },
        listState = listState,
        gridState = gridState,
        onAction = onAction,
        onEditLog = { editingLogId = it.id },
        onOpenExternalUrl = onOpenExternalUrl,
    )
    if (editingLog != null) {
        DiaryEditLogSheetHost(
            log = editingLog,
            onDismiss = { editingLogId = null },
            onAction = onAction,
        )
    }
}

@Composable
private fun DiaryTabScaffold(
    state: DiaryScreenUiState,
    diary: DiaryUiState,
    viewPresentation: ViewModePresentation,
    isDiaryLoading: Boolean,
    showFilterDrawer: Boolean,
    onToggleFilterDrawer: () -> Unit,
    onDismissFilterDrawer: () -> Unit,
    listState: LazyListState,
    gridState: LazyGridState,
    onAction: (MainAction) -> Unit,
    onEditLog: (DiaryEntryItem) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    RocheRefreshableTabScaffold(
        isRefreshing = state.isManualRefreshing,
        onRefresh = { onAction(MainAction.ManualRefresh) },
        pullToRefreshTestTag = "diary_pull_to_refresh",
        modifier = Modifier.testTag("diary_screen"),
        header = {
            DiaryTopHeaderBar(
                entryCountText = if (isDiaryLoading) null else diary.totalFilteredCount.toString(),
                showBackToHome = state.settings.isUnpinnedDestination(AppTab.DIARY),
                showFilterDrawer = showFilterDrawer,
                activeFilterCount = resolveDiaryActiveFilterCount(diary),
                viewPresentation = viewPresentation,
                onBackToHome = { onAction(MainAction.SelectTab(AppTab.HOME)) },
                onToggleFilterDrawer = onToggleFilterDrawer,
                onSelectViewMode = { change ->
                    onAction(MainAction.UpdateViewMode(viewPresentation.scopeKey, change))
                },
            )
        },
        subHeader = {
            if (!showFilterDrawer) {
                DiaryActiveFiltersBar(diary = diary, onAction = onAction)
            }
        },
        drawer = {
            DiaryFilterDrawer(
                visible = showFilterDrawer,
                diary = diary,
                onDismiss = onDismissFilterDrawer,
                onAction = onAction,
            )
        },
    ) {
        DiaryScreenBody(
            state = state,
            diary = diary,
            viewPresentation = viewPresentation,
            isDiaryLoading = isDiaryLoading,
            listState = listState,
            gridState = gridState,
            onAction = onAction,
            onEditLog = onEditLog,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
}

@Composable
private fun DiaryScreenBody(
    state: DiaryScreenUiState,
    diary: DiaryUiState,
    viewPresentation: ViewModePresentation,
    isDiaryLoading: Boolean,
    listState: LazyListState,
    gridState: LazyGridState,
    onAction: (MainAction) -> Unit,
    onEditLog: (DiaryEntryItem) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    when {
        isDiaryLoading ->
            RocheTabLoadingState(label = "Loading diary…", testTag = "diary_loading_state")
        diary.entries.isEmpty() ->
            DiaryEmptyBody(
                hasAnyEntries = diary.hasAnyEntries,
                onClearFilters = { clearDiaryFilters(diary, onAction) },
                onQuickLog = { onAction(MainAction.OpenQuickLogSheet(false)) },
            )
        viewPresentation.viewMode == DisplayViewMode.LIST ->
            DiaryDaysList(
                state = state,
                diaryEntries = diary.entries,
                hasMore = diary.hasMore,
                isLoadingMore = diary.isLoadingMore,
                listState = listState,
                onAction = onAction,
                onEditLog = onEditLog,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        else ->
            DiaryCoverGrid(
                state = state,
                diaryEntries = diary.entries,
                presentation = viewPresentation,
                hasMore = diary.hasMore,
                isLoadingMore = diary.isLoadingMore,
                gridState = gridState,
                onAction = onAction,
                onEditLog = onEditLog,
                onOpenExternalUrl = onOpenExternalUrl,
            )
    }
}

private fun clearDiaryFilters(diary: DiaryUiState, onAction: (MainAction) -> Unit) {
    onAction(MainAction.SetDiaryStatusFilter(null))
    onAction(MainAction.SetDiaryYearFilter(null))
    val nextKind =
        if (diary.kindFilter == DiaryKindFilter.DefaultNonSong && diary.hasSongLogs) {
            DiaryKindFilter.All
        } else {
            DiaryKindFilter.DefaultNonSong
        }
    onAction(MainAction.SetDiaryKindFilter(nextKind))
}

@Composable
internal fun DiaryEditLogSheetHost(
    log: DiaryEntryItem,
    onDismiss: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    EditDiaryLogBottomSheet(
        log = log,
        onDismiss = onDismiss,
        onSave = { status, notes, tsIso ->
            onDismiss()
            onAction(
                MainAction.UpdateConsumptionLog(
                    logId = log.id,
                    status = status,
                    notes = notes.takeIf { it.isNotEmpty() },
                    clearNotes = notes.isEmpty(),
                    tsIso = tsIso,
                )
            )
        },
        onDelete = {
            onDismiss()
            onAction(MainAction.DeleteConsumptionLog(log.id))
        },
    )
}

private fun resolveDiaryActiveFilterCount(diary: DiaryUiState): Int {
    var count = 0
    if (diary.statusFilter != null) count += 1
    if (diary.kindFilter != DiaryKindFilter.DefaultNonSong) count += 1
    if (diary.yearFilter != null) count += 1
    return count
}

@Composable
private fun DiaryTopHeaderBar(
    entryCountText: String?,
    showBackToHome: Boolean,
    showFilterDrawer: Boolean,
    activeFilterCount: Int,
    viewPresentation: ViewModePresentation,
    onBackToHome: () -> Unit,
    onToggleFilterDrawer: () -> Unit,
    onSelectViewMode: (ViewModeChange) -> Unit,
) {
    RocheTabTopHeader(
        title = "Diary",
        badgeText = entryCountText,
        onBackToHome = onBackToHome.takeIf { showBackToHome },
    ) {
        RocheFilterFunnelButton(
            expanded = showFilterDrawer,
            activeCount = activeFilterCount,
            contentDescription = "Filter diary",
            onClick = onToggleFilterDrawer,
            modifier = Modifier.testTag("diary_filter_btn"),
        )
        ViewModeMenuButton(
            config = viewPresentation.config,
            defaultConfig = viewPresentation.defaultConfig,
            aspectBucket = viewPresentation.aspectBucket,
            onViewModeChange = onSelectViewMode,
            testTagPrefix = "diary_view_mode",
        )
    }
}

@Composable
private fun DiaryActiveFiltersBar(
    diary: DiaryUiState,
    onAction: (MainAction) -> Unit,
) {
    val chips = buildList {
        diary.statusFilter?.let { status ->
            add(
                ActiveFilterChipSpec(
                    label = status.displayLabel,
                    testTag = "diary_active_status_chip",
                    onRemove = { onAction(MainAction.SetDiaryStatusFilter(null)) },
                )
            )
        }
        if (diary.kindFilter != DiaryKindFilter.DefaultNonSong) {
            add(
                ActiveFilterChipSpec(
                    label = resolveDiaryKindChipLabel(diary.kindFilter),
                    testTag = "diary_active_kind_chip",
                    onRemove = {
                        onAction(MainAction.SetDiaryKindFilter(DiaryKindFilter.DefaultNonSong))
                    },
                )
            )
        }
        diary.yearFilter?.let { year ->
            add(
                ActiveFilterChipSpec(
                    label = year,
                    testTag = "diary_active_year_chip",
                    onRemove = { onAction(MainAction.SetDiaryYearFilter(null)) },
                )
            )
        }
    }
    RocheActiveFiltersBar(
        chips = chips,
        onResetAll = {
            onAction(MainAction.SetDiaryStatusFilter(null))
            onAction(MainAction.SetDiaryYearFilter(null))
            onAction(MainAction.SetDiaryKindFilter(DiaryKindFilter.DefaultNonSong))
        },
    )
}

@Composable
private fun DiaryFilterDrawer(
    visible: Boolean,
    diary: DiaryUiState,
    onDismiss: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val showKindSection =
        diary.hasSongLogs ||
            diary.nonSongKindCounts.size >= 2 ||
            diary.kindFilter != DiaryKindFilter.DefaultNonSong
    val showYearSection = diary.availableYears.size >= 2 || diary.yearFilter != null
    RocheFilterDrawerPanel(
        visible = visible,
        hasActiveFilters = resolveDiaryActiveFilterCount(diary) > 0,
        onResetFilters = {
            onAction(MainAction.SetDiaryStatusFilter(null))
            onAction(MainAction.SetDiaryYearFilter(null))
            onAction(MainAction.SetDiaryKindFilter(DiaryKindFilter.DefaultNonSong))
        },
        onDismiss = onDismiss,
        testTag = "diary_filter_drawer",
    ) {
        DiaryStatusFilterSection(
            selectedStatus = diary.statusFilter,
            onSelectStatus = { onAction(MainAction.SetDiaryStatusFilter(it)) },
        )
        if (showKindSection) {
            DiaryKindFilterSection(
                selectedKindFilter = diary.kindFilter,
                nonSongKindCounts = diary.nonSongKindCounts,
                hasSongLogs = diary.hasSongLogs,
                onSelectKindFilter = { onAction(MainAction.SetDiaryKindFilter(it)) },
            )
        }
        if (showYearSection) {
            DiaryYearFilterSection(
                years = diary.availableYears,
                selectedYear = diary.yearFilter,
                onSelectYear = { onAction(MainAction.SetDiaryYearFilter(it)) },
            )
        }
    }
}

@Composable
private fun DiaryStatusFilterSection(
    selectedStatus: ConsumptionStatus?,
    onSelectStatus: (ConsumptionStatus?) -> Unit,
) {
    RocheFilterSection(title = "Status") {
        FilterChipPill(
            label = "All",
            selected = selectedStatus == null,
            role = Role.RadioButton,
            onClick = { onSelectStatus(null) },
            modifier = Modifier.testTag("diary_filter_all"),
        )
        FilterChipPill(
            label = "Finished",
            selected = selectedStatus == ConsumptionStatus.CONSUMED,
            role = Role.RadioButton,
            onClick = {
                val next =
                    if (selectedStatus == ConsumptionStatus.CONSUMED) {
                        null
                    } else {
                        ConsumptionStatus.CONSUMED
                    }
                onSelectStatus(next)
            },
            modifier = Modifier.testTag("diary_filter_consumed"),
        )
        FilterChipPill(
            label = "Started",
            selected = selectedStatus == ConsumptionStatus.STARTED,
            role = Role.RadioButton,
            onClick = {
                val next =
                    if (selectedStatus == ConsumptionStatus.STARTED) {
                        null
                    } else {
                        ConsumptionStatus.STARTED
                    }
                onSelectStatus(next)
            },
            modifier = Modifier.testTag("diary_filter_started"),
        )
        FilterChipPill(
            label = "Skipped",
            selected = selectedStatus == ConsumptionStatus.ABANDONED,
            role = Role.RadioButton,
            onClick = {
                val next =
                    if (selectedStatus == ConsumptionStatus.ABANDONED) {
                        null
                    } else {
                        ConsumptionStatus.ABANDONED
                    }
                onSelectStatus(next)
            },
            modifier = Modifier.testTag("diary_filter_abandoned"),
        )
    }
}

private fun resolveDiaryKindChipLabel(filter: DiaryKindFilter): String =
    when (filter) {
        DiaryKindFilter.DefaultNonSong -> "Type"
        DiaryKindFilter.All -> "All Types"
        is DiaryKindFilter.Only ->
            if (filter.kind == EntryKind.SONG) "Songs" else filter.kind.displayLabel
    }

@Composable
private fun DiaryKindFilterSection(
    selectedKindFilter: DiaryKindFilter,
    nonSongKindCounts: List<Pair<EntryKind, Int>>,
    hasSongLogs: Boolean,
    onSelectKindFilter: (DiaryKindFilter) -> Unit,
) {
    val missingSelectedKind =
        (selectedKindFilter as? DiaryKindFilter.Only)?.kind?.takeIf { kind ->
            kind != EntryKind.SONG && nonSongKindCounts.none { it.first == kind }
        }
    RocheFilterSection(title = "Media Type") {
        FilterChipPill(
            label = if (hasSongLogs) "Diary (excl. songs)" else "All Types",
            selected = selectedKindFilter == DiaryKindFilter.DefaultNonSong,
            role = Role.RadioButton,
            onClick = { onSelectKindFilter(DiaryKindFilter.DefaultNonSong) },
            modifier = Modifier.testTag("diary_kind_default"),
        )
        nonSongKindCounts.forEach { (kind, count) ->
            DiaryToggleKindChip(
                label = "${kind.displayLabel} (${formatIntegerCount(count)})",
                target = DiaryKindFilter.Only(kind),
                selectedKindFilter = selectedKindFilter,
                testTag = "diary_kind_${kind.wireValue}",
                onSelectKindFilter = onSelectKindFilter,
            )
        }
        if (missingSelectedKind != null) {
            DiaryToggleKindChip(
                label = "${missingSelectedKind.displayLabel} (0)",
                target = DiaryKindFilter.Only(missingSelectedKind),
                selectedKindFilter = selectedKindFilter,
                testTag = "diary_kind_${missingSelectedKind.wireValue}",
                onSelectKindFilter = onSelectKindFilter,
            )
        }
        if (hasSongLogs || selectedKindFilter == DiaryKindFilter.Only(EntryKind.SONG)) {
            DiaryToggleKindChip(
                label = "Songs",
                target = DiaryKindFilter.Only(EntryKind.SONG),
                selectedKindFilter = selectedKindFilter,
                testTag = "diary_kind_song",
                onSelectKindFilter = onSelectKindFilter,
            )
        }
        if (hasSongLogs || selectedKindFilter == DiaryKindFilter.All) {
            DiaryToggleKindChip(
                label = "All (incl. songs)",
                target = DiaryKindFilter.All,
                selectedKindFilter = selectedKindFilter,
                testTag = "diary_kind_all",
                onSelectKindFilter = onSelectKindFilter,
            )
        }
    }
}

@Composable
private fun DiaryToggleKindChip(
    label: String,
    target: DiaryKindFilter,
    selectedKindFilter: DiaryKindFilter,
    testTag: String,
    onSelectKindFilter: (DiaryKindFilter) -> Unit,
) {
    val isSelected = selectedKindFilter == target
    FilterChipPill(
        label = label,
        selected = isSelected,
        role = Role.RadioButton,
        onClick = {
            onSelectKindFilter(if (isSelected) DiaryKindFilter.DefaultNonSong else target)
        },
        modifier = Modifier.testTag(testTag),
    )
}

@Composable
private fun DiaryYearFilterSection(
    years: List<String>,
    selectedYear: String?,
    onSelectYear: (String?) -> Unit,
) {
    RocheFilterSection(title = "Year") {
        FilterChipPill(
            label = "All Years",
            selected = selectedYear == null,
            role = Role.RadioButton,
            onClick = { onSelectYear(null) },
            modifier = Modifier.testTag("diary_year_all"),
        )
        years.forEach { year ->
            FilterChipPill(
                label = year,
                selected = selectedYear == year,
                role = Role.RadioButton,
                onClick = { onSelectYear(if (selectedYear == year) null else year) },
                modifier = Modifier.testTag("diary_year_$year"),
            )
        }
    }
}

@Composable
private fun DiaryEmptyBody(
    hasAnyEntries: Boolean,
    onClearFilters: () -> Unit,
    onQuickLog: () -> Unit,
) {
    if (hasAnyEntries) {
        RocheEmptyStateCard(
            title = "No matching diary entries",
            body = "No diary entries match the active filters.",
            ctaLabel = "Clear filters",
            onCta = onClearFilters,
            scrollable = true,
        )
    } else {
        RocheEmptyStateCard(
            title = "Your consumption diary is empty",
            body =
                "Finished articles, podcasts, videos, active list draws, and logged media appear here chronologically.",
            ctaLabel = "+ Log First Entry",
            onCta = onQuickLog,
            scrollable = true,
        )
    }
}

@Composable
private fun DiaryDaysList(
    state: DiaryScreenUiState,
    diaryEntries: List<DiaryEntryItem>,
    hasMore: Boolean,
    isLoadingMore: Boolean,
    listState: LazyListState,
    onAction: (MainAction) -> Unit,
    onEditLog: (DiaryEntryItem) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val grouped = remember(diaryEntries) { groupDiaryEntriesByDay(diaryEntries) }
    AutoLoadMoreEffect(
        listState = listState,
        loadedCount = diaryEntries.size,
        hasMore = hasMore,
        isLoadingMore = isLoadingMore,
        onLoadMore = { onAction(MainAction.LoadMoreDiary) },
    )

    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(top = 6.dp, bottom = STACKED_FAB_LIST_BOTTOM_PADDING),
        modifier = Modifier.fillMaxSize(),
    ) {
        grouped.forEachIndexed { groupIdx, dayGroup ->
            item(key = "diary_day_head_${dayGroup.dayKey}") {
                DiaryDaySectionHeader(
                    label = dayGroup.headerLabel,
                    count = dayGroup.entries.size,
                    isFirstGroup = groupIdx == 0,
                )
            }
            items(
                items = dayGroup.entries,
                key = { diary -> diary.id },
            ) { diary ->
                Box(modifier = Modifier.fillMaxWidth().rocheAnimateItem(this)) {
                    DiaryFlatLogRow(
                        diary = diary,
                        readableEntryIds = state.readableEntryIds,
                        subscribedFeedIds = state.subscribedFeedIds,
                        onAction = onAction,
                        onEditLog = onEditLog,
                        onOpenExternalUrl = onOpenExternalUrl,
                    )
                }
            }
        }
        if (isLoadingMore) {
            item(key = "diary_loading_more") {
                RocheLoadingMoreFooter(isLoadingMore = true)
            }
        }
    }
}

@Composable
private fun DiaryFlatLogRow(
    diary: DiaryEntryItem,
    readableEntryIds: Set<String>,
    subscribedFeedIds: Set<String>,
    onAction: (MainAction) -> Unit,
    onEditLog: (DiaryEntryItem) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val onOpenVideo = resolveVideoOpenCallback(onOpenExternalUrl)
    val onOpen =
        resolveCatalogEntryOpenAction(
            entryId = diary.entryId,
            externalUrl = diary.url,
            readableIds = readableEntryIds,
            onOpenReader = {
                onAction(MainAction.OpenReader(it, forceArticleView = true, exactEdition = true))
            },
            onOpenExternalUrl = onOpenExternalUrl,
            entryKind = diary.kind,
            onOpenCatalogDetail = { onAction(MainAction.OpenCatalogDetailSheet(it)) },
            title = stripInlineMathDelimiters(diary.title),
            channel = diary.creators.firstOrNull(),
            onOpenVideo = onOpenVideo,
            subscribedFeedIds = subscribedFeedIds,
            onOpenFeed = { onAction(MainAction.FilterByFeed(it)) },
        )
    Column(modifier = Modifier.fillMaxWidth()) {
        DiaryLogRow(diary = diary, onOpen = onOpen, onEdit = { onEditLog(diary) })
        RocheHairlineDivider(inset = 14.dp)
    }
}

@Composable
private fun DiaryDaySectionHeader(label: String, count: Int, isFirstGroup: Boolean) {
    val colors = LocalRocheColors.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(
                        start = 16.dp,
                        end = 16.dp,
                        top = if (isFirstGroup) 6.dp else 16.dp,
                        bottom = 6.dp,
                    ),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label.uppercase(),
                color = colors.textMuted,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.8.sp,
                modifier = Modifier.semantics { heading() },
            )
            if (count > 1) {
                Text(
                    text = count.toString(),
                    color = colors.textMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                )
            }
        }
        RocheHairlineDivider()
    }
}

@Composable
private fun DiaryLogRow(
    diary: DiaryEntryItem,
    onOpen: (() -> Unit)?,
    onEdit: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val deArrow =
        rememberDeArrowUi(
            url = diary.url,
            originalTitle = diary.title,
            originalThumbnailUrl = diary.thumbnailUrl,
        )
    val meta = remember(diary.creators, diary.releaseYear) { formatDiaryMetaLine(diary) }
    RocheCatalogEntryRow(
        title = deArrow.displayTitle,
        onClick = onOpen ?: onEdit,
        onLongClick = onEdit,
        onLongClickLabel = "Edit diary entry",
        contentPadding = PaddingValues(start = 16.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
        horizontalSpacing = 10.dp,
        metaSpacing = 1.dp,
        modifier = Modifier.testTag("diary_row_${diary.id}"),
        leadingContent = {
            CatalogCoverThumbnail(
                thumbnailUrl = deArrow.primaryThumbnailUrl,
                fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
                preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
                kind = diary.kind,
                size = 36.dp,
            )
        },
        subtitleContent = { DiaryLogSubtitle(meta = meta, notes = diary.notes) },
        trailingContent = {
            DiaryTrailingBadge(diary = diary)
            RocheIconActionButton(
                contentDescription =
                    "Edit diary entry for ${stripInlineMathDelimiters(deArrow.displayTitle)}",
                outlined = false,
                onClick = onEdit,
                modifier = Modifier.testTag("diary_edit_btn_${diary.id}"),
            ) {
                MoreDotsIcon(tint = colors.textMuted, size = 16.dp)
            }
        },
    )
}

@Composable
private fun DiaryLogSubtitle(meta: String, notes: String?) {
    val colors = LocalRocheColors.current
    if (meta.isNotBlank()) {
        Text(
            text = meta,
            color = colors.textSecondary,
            fontSize = 11.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (!notes.isNullOrBlank()) {
        Text(
            text = notes,
            color = colors.accentEcru,
            fontSize = 11.5.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal fun hasDiaryEditUnsavedChanges(
    initialStatus: ConsumptionStatus,
    initialDate: String,
    initialNotes: String,
    status: ConsumptionStatus,
    dateText: String,
    notesText: String,
): Boolean =
    status != initialStatus ||
        dateText.trim() != initialDate.trim() ||
        notesText.trim() != initialNotes.trim()

@Composable
internal fun EditDiaryLogBottomSheet(
    log: DiaryEntryItem,
    onDismiss: () -> Unit,
    onSave: (status: ConsumptionStatus, notes: String, tsIso: String?) -> Unit,
    onDelete: () -> Unit,
) {
    val initialStatus = rememberSaveable(log.id) { log.status }
    val initialDate = rememberSaveable(log.id) { log.ts.take(10) }
    val initialNotes = rememberSaveable(log.id) { log.notes.orEmpty() }
    var status by rememberSaveable(log.id) { mutableStateOf(initialStatus) }
    var dateText by rememberSaveable(log.id) { mutableStateOf(initialDate) }
    var notesText by rememberSaveable(log.id) { mutableStateOf(initialNotes) }
    var confirmingDelete by rememberSaveable(log.id) { mutableStateOf(false) }

    val cleanDate = dateText.trim()
    val isDateValid = remember(cleanDate) { parseIsoDateOrNull(cleanDate) != null }
    val hasUnsavedChanges =
        hasDiaryEditUnsavedChanges(
            initialStatus = initialStatus,
            initialDate = initialDate,
            initialNotes = initialNotes,
            status = status,
            dateText = dateText,
            notesText = notesText,
        )
    val deArrow = rememberDeArrowUi(log.url, log.title, log.thumbnailUrl)
    RocheFormModalBottomSheet(
        hasUnsavedChanges = hasUnsavedChanges,
        guardKey = log.id,
        onDismiss = onDismiss,
    ) { guard ->
        EditDiarySheetBody(
            title = deArrow.displayTitle,
            status = status,
            dateText = dateText,
            isDateValid = isDateValid,
            notesText = notesText,
            onStatusChange = { status = it },
            onDateChange = { dateText = it },
            onNotesChange = { notesText = it },
            onRequestDelete = { confirmingDelete = true },
            onCancel = guard.requestDismiss,
            onSave = {
                val nextTs = if (cleanDate != initialDate) "${cleanDate}T12:00:00Z" else null
                onSave(status, notesText.trim(), nextTs)
            },
        )
    }

    if (confirmingDelete) {
        DeleteDiaryConfirmDialog(
            log = log,
            onDismiss = { confirmingDelete = false },
            onDelete = onDelete,
        )
    }
}

@Composable
private fun EditDiarySheetBody(
    title: String,
    status: ConsumptionStatus,
    dateText: String,
    isDateValid: Boolean,
    notesText: String,
    onStatusChange: (ConsumptionStatus) -> Unit,
    onDateChange: (String) -> Unit,
    onNotesChange: (String) -> Unit,
    onRequestDelete: () -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp)
                .testTag("edit_diary_bottom_sheet"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "Edit Diary Entry",
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 18.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.semantics { heading() },
        )
        EditDiarySheetFields(
            title = title,
            status = status,
            dateText = dateText,
            isDateValid = isDateValid,
            notesText = notesText,
            onStatusChange = onStatusChange,
            onDateChange = onDateChange,
            onNotesChange = onNotesChange,
            onRequestDelete = onRequestDelete,
        )
        SheetActionFooter(
            confirmLabel = "Save",
            confirmEnabled = isDateValid,
            cancelTestTag = "diary_edit_cancel_btn",
            confirmTestTag = "diary_edit_save_btn",
            onCancel = onCancel,
            onConfirm = onSave,
        )
        Spacer(modifier = Modifier.height(14.dp))
    }
}

@Composable
private fun DeleteDiaryConfirmDialog(
    log: DiaryEntryItem,
    onDismiss: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val deArrow = rememberDeArrowUi(log.url, log.title, log.thumbnailUrl)
    RocheAlertDialog(
        title = "Delete diary entry?",
        onDismissRequest = onDismiss,
        text = {
            Text(
                text =
                    "Remove this ${log.status.displayLabel.lowercase()} log for \"${stripInlineMathDelimiters(deArrow.displayTitle)}\"?",
                color = colors.textSecondary,
            )
        },
        confirmButton = {
            TextButton(
                onClick = onDelete,
                modifier = Modifier.testTag("diary_delete_confirm_btn"),
            ) {
                Text("Delete", color = colors.accentIndianRed)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("diary_delete_cancel_btn"),
            ) {
                Text("Cancel", color = colors.textSecondary)
            }
        },
    )
}

@Composable
private fun EditDiarySheetFields(
    title: String,
    status: ConsumptionStatus,
    dateText: String,
    isDateValid: Boolean,
    notesText: String,
    onStatusChange: (ConsumptionStatus) -> Unit,
    onDateChange: (String) -> Unit,
    onNotesChange: (String) -> Unit,
    onRequestDelete: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = remember(title) { formatInlineMathAnnotated(title) },
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 15.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        RocheSegmentedTrack(modifier = Modifier.fillMaxWidth()) {
            ConsumptionStatus.entries.forEach { option ->
                RocheSegmentedOption(
                    label = option.displayLabel,
                    selected = status == option,
                    onClick = { onStatusChange(option) },
                    modifier = Modifier.weight(1f).testTag("diary_edit_status_${option.wireValue}"),
                )
            }
        }
        RocheOutlinedTextField(
            value = dateText,
            onValueChange = onDateChange,
            label = { Text("Date (YYYY-MM-DD)") },
            isError = !isDateValid,
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("diary_edit_date_input"),
        )
        RocheOutlinedTextField(
            value = notesText,
            onValueChange = onNotesChange,
            label = { Text("Notes") },
            minLines = 2,
            maxLines = 4,
            modifier = Modifier.fillMaxWidth().testTag("diary_edit_notes_input"),
        )
        TextButton(
            onClick = onRequestDelete,
            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
            modifier = Modifier.testTag("diary_delete_btn"),
        ) {
            Text("Delete Diary Entry", color = colors.accentIndianRed, fontSize = 12.5.sp)
        }
    }
}

private fun parseIsoDateOrNull(raw: String): LocalDate? = runCatching {
    LocalDate.parse(raw)
}
    .getOrNull()

@Composable
internal fun DiaryTrailingBadge(diary: DiaryEntryItem) {
    val colors = LocalRocheColors.current
    if (diary.status == ConsumptionStatus.CONSUMED && diary.tier != null) {
        TierBadgePill(tier = diary.tier)
        return
    }
    if (diary.status == ConsumptionStatus.CONSUMED) return
    val tint =
        if (diary.status == ConsumptionStatus.STARTED) {
            colors.accentBlue
        } else {
            colors.accentIndianRed
        }
    Box(
        modifier =
            Modifier.clip(RocheShapes.Pill)
                .background(tint.copy(alpha = 0.14f))
                .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(
            text = diary.status.displayLabel,
            color = tint,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            fontWeight = FontWeight.Normal,
            maxLines = 1,
            softWrap = false,
        )
    }
}

private fun formatDiaryMetaLine(diary: DiaryEntryItem): String = buildList {
    val cleanCreators = diary.creators.map(::stripInlineMathDelimiters).filter { it.isNotEmpty() }
    if (cleanCreators.isNotEmpty()) add(cleanCreators.joinToString(", "))
    if (diary.releaseYear != null && diary.releaseYear > 0) {
        add(diary.releaseYear.toString())
    }
}
    .joinToString(" · ")
