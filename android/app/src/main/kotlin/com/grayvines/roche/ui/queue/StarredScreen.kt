package com.grayvines.roche.ui.queue

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.DEFAULT_COLLECTION_PAGE_SIZE
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.DisplayViewMode
import com.grayvines.roche.model.ViewModeChange
import com.grayvines.roche.ui.catalog.CatalogEntryContextTarget
import com.grayvines.roche.ui.components.ActiveFilterChipSpec
import com.grayvines.roche.ui.components.AutoLoadMoreEffect
import com.grayvines.roche.ui.components.CatalogCoverThumbnail
import com.grayvines.roche.ui.components.FilterChipPill
import com.grayvines.roche.ui.components.RocheActiveFiltersBar
import com.grayvines.roche.ui.components.RocheCatalogEntryRow
import com.grayvines.roche.ui.components.RocheFilterDrawerPanel
import com.grayvines.roche.ui.components.RocheFilterFunnelButton
import com.grayvines.roche.ui.components.RocheFilterSection
import com.grayvines.roche.ui.components.RocheHairlineDivider
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheLoadingMoreFooter
import com.grayvines.roche.ui.components.RocheMetaPill
import com.grayvines.roche.ui.components.RocheRefreshableTabScaffold
import com.grayvines.roche.ui.components.RocheTabLoadingState
import com.grayvines.roche.ui.components.RocheTabTopHeader
import com.grayvines.roche.ui.components.STACKED_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.StarIcon
import com.grayvines.roche.ui.components.TierBadgePill
import com.grayvines.roche.ui.components.ViewModeMenuButton
import com.grayvines.roche.ui.components.ViewModePresentation
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.components.resolveCatalogEntryOpenAction
import com.grayvines.roche.ui.components.resolveInboxEntryOpenAction
import com.grayvines.roche.ui.components.resolveVideoOpenCallback
import com.grayvines.roche.ui.components.rocheAnimateItem
import com.grayvines.roche.ui.components.shouldIncludeLocalOfflineCover
import com.grayvines.roche.ui.inbox.COMPACT_ROW_BREAKPOINT
import com.grayvines.roche.ui.inbox.InboxEntryRowItem
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.StarredUiState
import com.grayvines.roche.ui.shell.isUnpinnedDestination
import com.grayvines.roche.ui.shell.resolveNextQueuedAudioEntry
import com.grayvines.roche.ui.theme.LocalRocheColors

private data class StarredTabPresentation(
    val totalCount: Int,
    val filterChips: List<StarredFilterChipSpec>,
    val activeChip: StarredFilterChipSpec,
    val visibleRows: List<StarredDisplayRow>,
)

@Composable
private fun rememberStarredTabPresentation(state: StarredUiState): StarredTabPresentation {
    val orderedRows =
        remember(
            state.starredEntries,
            state.starredCollection.entries,
            state.starredCollection.hasMore,
            state.catalog.starredEntryIds,
        ) {
            buildOrderedStarredRows(
                state.starredEntries,
                state.starredCollection,
                state.catalog.starredEntryIds,
            )
        }
    val totalCount =
        resolveStarredTotalCount(
            state.starredCollection,
            state.catalog.starredEntryIds,
            orderedRows.size,
        )
    val filterChips =
        remember(totalCount, state.starredCollection.kindCounts) {
            buildStarredFilterChips(totalCount, state.starredCollection.kindCounts)
        }
    val selectedFilterKey =
        state.starredCollection.requestedFilterKey
            ?: state.starredCollection.selectedFilterKey
            ?: StarredFilterTab.ALL.key
    val activeChip =
        remember(filterChips, selectedFilterKey) {
            filterChips.firstOrNull { it.key == selectedFilterKey } ?: filterChips.first()
        }
    val visibleRows =
        remember(orderedRows, activeChip) {
            orderedRows.filter { matchesStarredChip(it, activeChip) }
        }
    return StarredTabPresentation(totalCount, filterChips, activeChip, visibleRows)
}

internal fun computeStarredPageOneBaseline(
    visibleRows: List<StarredDisplayRow>,
    collectionBaseline: Float?,
): Float? =
    when {
        visibleRows.isNotEmpty() -> computeStarredRowsArtworkCoverage(visibleRows)
        collectionBaseline != null -> collectionBaseline
        else -> null
    }

@Composable
private fun rememberEffectiveStarredBaseline(
    state: StarredUiState,
    activeChipKey: String,
    visibleRows: List<StarredDisplayRow>,
): Float? {
    val baselineCoverageByChip = remember { mutableStateMapOf<String, Float>() }
    val loadedKey = state.starredCollection.selectedFilterKey ?: StarredFilterTab.ALL.key
    val isFilterSettled = state.starredCollection.isLoaded && loadedKey == activeChipKey
    val collectionBaseline =
        if (isFilterSettled) state.starredCollection.baselineArtworkCoverage else null
    val isPageOneSettled =
        isFilterSettled &&
            state.starredCollection.entries.size <= DEFAULT_COLLECTION_PAGE_SIZE &&
            !state.starredCollection.isLoadingMore
    val livePageOneBaseline =
        remember(isPageOneSettled, visibleRows, collectionBaseline) {
            if (isPageOneSettled) {
                computeStarredPageOneBaseline(visibleRows, collectionBaseline)
            } else {
                null
            }
        }
    LaunchedEffect(activeChipKey, isPageOneSettled, livePageOneBaseline) {
        if (isPageOneSettled) {
            if (livePageOneBaseline != null) {
                baselineCoverageByChip[activeChipKey] = livePageOneBaseline
            } else {
                baselineCoverageByChip.remove(activeChipKey)
            }
        }
    }
    return if (isPageOneSettled) {
        livePageOneBaseline
    } else {
        baselineCoverageByChip[activeChipKey] ?: collectionBaseline
    }
}

@Composable
fun StarredTabContent(
    state: StarredUiState,
    onAction: (MainAction) -> Unit,
    listState: LazyListState = rememberLazyListState(),
    gridState: LazyGridState = rememberLazyGridState(),
    activeAudioEntryId: String? = null,
    onOpenExternalUrl: (String) -> Unit = {},
) {
    val presentation = rememberStarredTabPresentation(state)
    val effectiveBaseline =
        rememberEffectiveStarredBaseline(
            state = state,
            activeChipKey = presentation.activeChip.key,
            visibleRows = presentation.visibleRows,
        )
    val viewPresentation =
        remember(
            presentation.activeChip,
            presentation.visibleRows,
            state.starredCollection.kindCounts,
            effectiveBaseline,
            state.settings.viewModeOverrides,
        ) {
            resolveStarredViewPresentation(
                activeChip = presentation.activeChip,
                visibleRows = presentation.visibleRows,
                overrides = state.settings.viewModeOverrides,
                collectionKindCounts = state.starredCollection.kindCounts,
                baselineArtworkCoverage = effectiveBaseline,
            )
        }
    StarredTabScaffold(
        presentation = presentation,
        viewPresentation = viewPresentation,
        state = state,
        listState = listState,
        gridState = gridState,
        activeAudioEntryId = activeAudioEntryId,
        onAction = onAction,
        onOpenExternalUrl = onOpenExternalUrl,
    )
}

@Composable
private fun StarredTabScaffold(
    presentation: StarredTabPresentation,
    viewPresentation: ViewModePresentation,
    state: StarredUiState,
    listState: LazyListState,
    gridState: LazyGridState,
    activeAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    var showFilterDrawer by rememberSaveable { mutableStateOf(false) }
    val allChip = presentation.filterChips.first()
    val hasFilters = presentation.filterChips.size > 1
    LaunchedEffect(hasFilters) {
        if (!hasFilters) {
            showFilterDrawer = false
        }
    }
    val isFiltered = presentation.activeChip.key != StarredFilterTab.ALL.key
    RocheRefreshableTabScaffold(
        isRefreshing = state.isManualRefreshing,
        onRefresh = { onAction(MainAction.ManualRefresh) },
        pullToRefreshTestTag = "starred_pull_to_refresh",
        header = {
            StarredHeaderSlot(
                presentation,
                viewPresentation,
                state,
                hasFilters,
                showFilterDrawer,
                isFiltered,
                onToggleFilterDrawer = { showFilterDrawer = !showFilterDrawer },
                onAction = onAction,
            )
        },
        subHeader = {
            StarredActiveFiltersBar(
                !showFilterDrawer && isFiltered,
                presentation.activeChip,
                allChip,
                onAction,
            )
        },
        drawer = {
            StarredFilterDrawer(
                showFilterDrawer,
                presentation,
                allChip,
                isFiltered,
                onDismiss = { showFilterDrawer = false },
                onAction = onAction,
            )
        },
    ) {
        StarredTabBodySlot(
            presentation,
            viewPresentation,
            state,
            activeAudioEntryId,
            onAction,
            onOpenExternalUrl,
            listState,
            gridState,
        )
    }
}

@Composable
private fun StarredHeaderSlot(
    presentation: StarredTabPresentation,
    viewPresentation: ViewModePresentation,
    state: StarredUiState,
    hasFilters: Boolean,
    showFilterDrawer: Boolean,
    isFiltered: Boolean,
    onToggleFilterDrawer: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    StarredListHeaderBar(
        totalCount = presentation.totalCount,
        hideEmptyBadge = state.isInitialLoading && presentation.totalCount == 0,
        showBackToHome = state.settings.isUnpinnedDestination(AppTab.STARRED),
        hasFilters = hasFilters,
        showFilterDrawer = showFilterDrawer,
        activeFilterCount = if (isFiltered) 1 else 0,
        viewPresentation = viewPresentation,
        onToggleFilterDrawer = onToggleFilterDrawer,
        onSelectViewMode = {
            onAction(MainAction.UpdateViewMode(viewPresentation.scopeKey, it))
        },
        onAction = onAction,
    )
}

@Composable
private fun StarredTabBodySlot(
    presentation: StarredTabPresentation,
    viewPresentation: ViewModePresentation,
    state: StarredUiState,
    activeAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    listState: LazyListState,
    gridState: LazyGridState,
) {
    StarredTabBody(
        visibleRows = presentation.visibleRows,
        activeChip = presentation.activeChip,
        viewPresentation = viewPresentation,
        state = state,
        activeAudioEntryId = activeAudioEntryId,
        onAction = onAction,
        onOpenExternalUrl = onOpenExternalUrl,
        listState = listState,
        gridState = gridState,
    )
}

@Composable
private fun StarredActiveFiltersBar(
    visible: Boolean,
    activeChip: StarredFilterChipSpec,
    allChip: StarredFilterChipSpec,
    onAction: (MainAction) -> Unit,
) {
    if (!visible) return
    RocheActiveFiltersBar(
        chips =
            listOf(
                ActiveFilterChipSpec(
                    label = activeChip.label,
                    testTag = "starred_active_type_chip",
                    onRemove = { dispatchStarredChipAction(allChip, onAction) },
                )
            )
    )
}

@Composable
private fun StarredFilterDrawer(
    visible: Boolean,
    presentation: StarredTabPresentation,
    allChip: StarredFilterChipSpec,
    isFiltered: Boolean,
    onDismiss: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    if (presentation.filterChips.size <= 1) return
    RocheFilterDrawerPanel(
        visible = visible,
        hasActiveFilters = isFiltered,
        onResetFilters = { dispatchStarredChipAction(allChip, onAction) },
        onDismiss = onDismiss,
        testTag = "starred_filter_drawer",
    ) {
        RocheFilterSection(title = "Type") {
            presentation.filterChips.forEach { chip ->
                val isSelected = presentation.activeChip.key == chip.key
                FilterChipPill(
                    label = chip.label,
                    selected = isSelected,
                    role = Role.RadioButton,
                    onClick = {
                        val nextChip = if (isSelected && chip.key != allChip.key) allChip else chip
                        dispatchStarredChipAction(nextChip, onAction)
                    },
                    modifier = Modifier.testTag(chip.testTag),
                )
            }
        }
    }
}

private fun dispatchStarredChipAction(chip: StarredFilterChipSpec, onAction: (MainAction) -> Unit) {
    onAction(
        MainAction.SetStarredKindFilter(
            kind = chip.sqlKinds.singleOrNull(),
            filterKey = chip.key,
            kinds = chip.sqlKinds,
        )
    )
}

@Composable
private fun StarredTabBody(
    visibleRows: List<StarredDisplayRow>,
    activeChip: StarredFilterChipSpec,
    viewPresentation: ViewModePresentation,
    state: StarredUiState,
    activeAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    listState: LazyListState,
    gridState: LazyGridState,
) {
    if (visibleRows.isEmpty()) {
        StarredEmptyOrLoadingBody(activeChip = activeChip, state = state, onAction = onAction)
        return
    }
    if (viewPresentation.viewMode == DisplayViewMode.LIST) {
        StarredEntriesList(
            rows = visibleRows,
            state = state,
            activeAudioEntryId = activeAudioEntryId,
            hasMore = state.starredCollection.hasMore,
            isLoadingMore = state.starredCollection.isLoadingMore,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
            listState = listState,
        )
    } else {
        StarredCoverGrid(
            rows = visibleRows,
            state = state,
            presentation = viewPresentation,
            activeAudioEntryId = activeAudioEntryId,
            gridState = gridState,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
}

@Composable
private fun StarredEmptyOrLoadingBody(
    activeChip: StarredFilterChipSpec,
    state: StarredUiState,
    onAction: (MainAction) -> Unit,
) {
    val loadedKey = state.starredCollection.selectedFilterKey ?: StarredFilterTab.ALL.key
    val isFilterSettled = state.starredCollection.isLoaded && loadedKey == activeChip.key
    if (state.isInitialLoading) {
        RocheTabLoadingState(label = "Loading starred…", testTag = "starred_loading_state")
    } else if (isFilterSettled && state.starredCollection.hasMore) {
        LaunchedEffect(state.starredCollection.entries.size) {
            if (!state.starredCollection.isLoadingMore) {
                onAction(MainAction.LoadMoreStarredCollection)
            }
        }
        Box(
            modifier = Modifier.fillMaxSize().padding(32.dp),
            contentAlignment = Alignment.Center,
        ) {
            RocheLoadingMoreFooter(isLoadingMore = true, topSpacerHeight = 0.dp)
        }
    } else if (isFilterSettled || state.catalog.starredEntryIds.isEmpty()) {
        StarredEmptyPlaceholder(activeChip = activeChip)
    }
}

@Composable
private fun StarredEmptyPlaceholder(activeChip: StarredFilterChipSpec) {
    val colors = LocalRocheColors.current
    val message =
        if (activeChip.fixedTab == StarredFilterTab.ALL) {
            "No starred entries yet. Tap ★ on any post or catalog item to collect favorites here."
        } else {
            "No starred ${activeChip.emptyPluralLabel} yet."
        }
    Box(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = message, color = colors.textMuted, fontSize = 13.sp)
    }
}

@Composable
private fun StarredListHeaderBar(
    totalCount: Int,
    hideEmptyBadge: Boolean,
    showBackToHome: Boolean,
    hasFilters: Boolean,
    showFilterDrawer: Boolean,
    activeFilterCount: Int,
    viewPresentation: ViewModePresentation,
    onToggleFilterDrawer: () -> Unit,
    onSelectViewMode: (ViewModeChange) -> Unit,
    onAction: (MainAction) -> Unit,
) {
    RocheTabTopHeader(
        title = "Starred",
        badgeText = if (hideEmptyBadge) null else totalCount.toString(),
        showCastButton = true,
        onBackToHome =
            if (showBackToHome) {
                { onAction(MainAction.SelectTab(AppTab.HOME)) }
            } else {
                null
            },
    ) {
        if (hasFilters) {
            RocheFilterFunnelButton(
                expanded = showFilterDrawer,
                activeCount = activeFilterCount,
                contentDescription = "Filter starred",
                onClick = onToggleFilterDrawer,
                modifier = Modifier.testTag("starred_filter_btn"),
            )
        }
        ViewModeMenuButton(
            config = viewPresentation.config,
            defaultConfig = viewPresentation.defaultConfig,
            aspectBucket = viewPresentation.aspectBucket,
            onViewModeChange = onSelectViewMode,
            testTagPrefix = "starred_view_mode",
        )
    }
}

@Suppress("LongMethod")
@Composable
private fun StarredEntriesList(
    rows: List<StarredDisplayRow>,
    state: StarredUiState,
    activeAudioEntryId: String?,
    hasMore: Boolean,
    isLoadingMore: Boolean,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    listState: LazyListState,
) {
    val colors = LocalRocheColors.current
    val nextQueuedAudioId = state.resolveNextQueuedAudioEntry(activeAudioEntryId)?.id
    AutoLoadMoreEffect(
        listState = listState,
        loadedCount = state.starredCollection.entries.size,
        hasMore = hasMore,
        isLoadingMore = isLoadingMore,
        onLoadMore = { onAction(MainAction.LoadMoreStarredCollection) },
    )
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isCompactWidth = maxWidth < COMPACT_ROW_BREAKPOINT
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().testTag("starred_list"),
            contentPadding = PaddingValues(bottom = STACKED_FAB_LIST_BOTTOM_PADDING),
        ) {
            items(items = rows, key = { it.stableKey }) { row ->
                Column(modifier = Modifier.fillMaxWidth().rocheAnimateItem(this)) {
                    when (row) {
                        is StarredDisplayRow.ReaderRow -> {
                            val entry = row.entry
                            val onOpenVideo = resolveVideoOpenCallback(onOpenExternalUrl)
                            InboxEntryRowItem(
                                entry = entry,
                                ultraDense = state.settings.ultraDenseRows,
                                swipeToArchiveEnabled = false,
                                isCompactWidth = isCompactWidth,
                                alwaysShowLeadingStarButton = true,
                                showArchiveButtonOverride = false,
                                isPlayingAudio = entry.id == activeAudioEntryId,
                                isQueuedNextAudio = entry.id == nextQueuedAudioId,
                                isDownloadingOffline = entry.id in state.inFlightOfflineEntryIds,
                                downloadProgress = state.offlineDownloadProgressByEntryId[entry.id],
                                onOpen =
                                    resolveInboxEntryOpenAction(
                                        entry = entry,
                                        onOpenReader = { onAction(MainAction.OpenReader(it)) },
                                        onOpenExternalUrl = onOpenExternalUrl,
                                        onOpenVideo = onOpenVideo,
                                    ),
                                onLongPress = { onAction(MainAction.OpenContextSheet(entry.id)) },
                                onToggleStar = { onAction(MainAction.ToggleStar(entry.id)) },
                                onToggleArchive = { onAction(MainAction.ToggleArchive(entry)) },
                                onPlayAudio = {
                                    onAction(
                                        MainAction.PlayAudioEntry(entry.id, openFullscreen = false)
                                    )
                                },
                                onDownloadOffline = {
                                    onAction(MainAction.ToggleOfflineCache(entry.id))
                                },
                                onCancelDownloadOffline = {
                                    onAction(MainAction.CancelOfflineDownload(entry.id))
                                },
                            )
                        }
                        is StarredDisplayRow.CatalogRow -> {
                            val catItem = row.item
                            val onOpenVideo = resolveVideoOpenCallback(onOpenExternalUrl)
                            val inboxMatch = state.entryById[catItem.entry.id]
                            val onOpen =
                                resolveCatalogEntryOpenAction(
                                    entryId = catItem.entry.id,
                                    externalUrl = catItem.entry.url,
                                    readableIds = state.readableEntryIds,
                                    onOpenReader = { entryId ->
                                        onAction(MainAction.OpenReader(entryId))
                                    },
                                    onOpenExternalUrl = onOpenExternalUrl,
                                    entryKind = catItem.entry.kind,
                                    onOpenCatalogDetail = { entryId ->
                                        onAction(MainAction.OpenCatalogDetail(entryId))
                                    },
                                    title = catItem.entry.title,
                                    channel =
                                        inboxMatch?.feedTitle
                                            ?: catItem.entry.creators.firstOrNull(),
                                    readProgress = inboxMatch?.readProgress ?: 0.0,
                                    durationSeconds =
                                        parseDurationToSecondsLong(inboxMatch?.duration),
                                    onOpenVideo = onOpenVideo,
                                    subscribedFeedIds = state.subscribedFeedIds,
                                    onOpenFeed = { feedId ->
                                        onAction(MainAction.FilterByFeed(feedId))
                                    },
                                )
                            val isReadable = catItem.entry.id in state.readableEntryIds
                            val offlineItemId =
                                inboxMatch?.id ?: catItem.entry.id.takeIf { isReadable }
                            val includeLocalOfflineCover =
                                shouldIncludeLocalOfflineCover(
                                    matchedEntry = inboxMatch,
                                    isReadable = isReadable,
                                    entryKind = catItem.entry.kind,
                                )
                            StarredCatalogEntryRow(
                                item = catItem,
                                serverMediaId = inboxMatch?.thumbnailMediaId,
                                offlineItemId = offlineItemId,
                                includeLocalOfflineCover = includeLocalOfflineCover,
                                onOpen = onOpen,
                                onUnstar = {
                                    onAction(
                                        MainAction.RemoveWantEntry(
                                            STARRED_COLLECTION_ID,
                                            catItem.entry.id,
                                        )
                                    )
                                },
                                onOpenContextSheet = {
                                    onAction(
                                        MainAction.OpenCatalogEntryContextSheet(
                                            CatalogEntryContextTarget(
                                                entry = catItem.entry,
                                                sourceCollectionId = STARRED_COLLECTION_ID,
                                                sourceCollectionTitle = "Starred",
                                                canModifySourceList = false,
                                                canRankInSourceList = false,
                                                tier = catItem.tier,
                                            )
                                        )
                                    )
                                },
                            )
                        }
                    }
                    RocheHairlineDivider(inset = 14.dp)
                }
            }
            if (isLoadingMore) {
                item(key = "starred_loading_more") {
                    RocheLoadingMoreFooter(isLoadingMore = true)
                }
            }
        }
    }
}

@Composable
private fun StarredCatalogEntryRow(
    item: RankedCatalogEntry,
    serverMediaId: String? = null,
    offlineItemId: String? = null,
    includeLocalOfflineCover: Boolean = false,
    onOpen: (() -> Unit)?,
    onUnstar: () -> Unit,
    onOpenContextSheet: () -> Unit,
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
        onClick = onOpen ?: onOpenContextSheet,
        onLongClick = onOpenContextSheet,
        onLongClickLabel = "More entry actions",
        titleMaxLines = 2,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        horizontalSpacing = 8.dp,
        metaSpacing = 3.dp,
        modifier = Modifier.testTag("starred_catalog_row_${item.entry.id}"),
        leadingContent = {
            RocheIconActionButton(
                contentDescription = "Unstar ${stripInlineMathDelimiters(deArrow.displayTitle)}",
                onClick = onUnstar,
                outlined = false,
            ) {
                StarIcon(tint = colors.accentEcru, isStarred = true, size = 17.dp)
            }
            CatalogCoverThumbnail(
                thumbnailUrl = deArrow.primaryThumbnailUrl,
                fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
                preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
                serverMediaId = serverMediaId,
                offlineItemId = offlineItemId,
                includeLocalOfflineCover = includeLocalOfflineCover,
                kind = item.entry.kind,
                size = 38.dp,
            )
        },
        subtitleContent = { StarredCatalogSubtitleRow(item = item) },
        trailingContent = item.tier?.let { tier -> { TierBadgePill(tier = tier) } },
    )
}

@Composable
private fun StarredCatalogSubtitleRow(item: RankedCatalogEntry) {
    val colors = LocalRocheColors.current
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RocheMetaPill(
            text = item.entry.kind.displayLabel,
            textColor = colors.textSecondary,
            backgroundColor = colors.surfaceElevated,
            borderColor = colors.border,
        )
        if (item.entry.subtitleLine.isNotBlank()) {
            Text(
                text = item.entry.subtitleLine,
                color = colors.textSecondary,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
    }
}
