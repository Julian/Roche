@file:Suppress("MagicNumber")

package com.grayvines.roche.ui.inbox

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.BATCH_DISMISS_OLDER_THAN_30_DAYS
import com.grayvines.roche.data.BATCH_DISMISS_OLDER_THAN_7_DAYS
import com.grayvines.roche.data.InboxBatchDismissSummary
import com.grayvines.roche.data.feeds.YoutubeBackfillCursor
import com.grayvines.roche.data.feeds.cursorForFeed
import com.grayvines.roche.media.OfflineDownloadProgress
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.DisplayViewMode
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.model.ViewModeConfig
import com.grayvines.roche.model.resolveInboxAspectBucket
import com.grayvines.roche.model.resolveInboxDefaultViewConfig
import com.grayvines.roche.model.resolveInboxViewModeScopeKey
import com.grayvines.roche.model.resolveViewModeConfig
import com.grayvines.roche.reader.extractInboxSnippet
import com.grayvines.roche.ui.components.ActiveFilterChipSpec
import com.grayvines.roche.ui.components.BackArrowIcon
import com.grayvines.roche.ui.components.DeArrowUiResult
import com.grayvines.roche.ui.components.DismissIcon
import com.grayvines.roche.ui.components.DownloadTrayIcon
import com.grayvines.roche.ui.components.EntryLandscapeThumbnail
import com.grayvines.roche.ui.components.EntrySourceMetadataRow
import com.grayvines.roche.ui.components.FilterChipPill
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.LocalHasLiveSyncProgressBanner
import com.grayvines.roche.ui.components.MoreDotsIcon
import com.grayvines.roche.ui.components.OfflineDownloadRingIndicator
import com.grayvines.roche.ui.components.PlayPauseIcon
import com.grayvines.roche.ui.components.RocheActiveFiltersBar
import com.grayvines.roche.ui.components.RocheDropdownMenu
import com.grayvines.roche.ui.components.RocheFilterDrawerPanel
import com.grayvines.roche.ui.components.RocheFilterFunnelButton
import com.grayvines.roche.ui.components.RocheFilterSection
import com.grayvines.roche.ui.components.RocheHairlineDivider
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheRefreshableTabScaffold
import com.grayvines.roche.ui.components.RocheSwipeToDismissRow
import com.grayvines.roche.ui.components.RocheTabLoadingState
import com.grayvines.roche.ui.components.RocheTabTopHeader
import com.grayvines.roche.ui.components.SINGLE_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.SiteFaviconBadge
import com.grayvines.roche.ui.components.StarIcon
import com.grayvines.roche.ui.components.ViewModeMenuButton
import com.grayvines.roche.ui.components.ViewModePresentation
import com.grayvines.roche.ui.components.drawLeftAccentBar
import com.grayvines.roche.ui.components.formatHumanByteSize
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.components.formatOfflineDownloadStatusLabel
import com.grayvines.roche.ui.components.rememberDeArrowEnabled
import com.grayvines.roche.ui.components.rememberInboxEntryDeArrow
import com.grayvines.roche.ui.components.resolveInboxEntryOpenAction
import com.grayvines.roche.ui.components.resolvePodcastFeedCoverFallback
import com.grayvines.roche.ui.components.resolveVideoOpenCallback
import com.grayvines.roche.ui.components.rocheAnimateItem
import com.grayvines.roche.ui.components.shouldAutoLoadMore
import com.grayvines.roche.ui.shell.InboxUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.isUnpinnedDestination
import com.grayvines.roche.ui.shell.resolveNextQueuedAudioEntry
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheColors
import com.grayvines.roche.ui.theme.RocheCornerRadius
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first

internal data class InboxRowLayout(
    val showLeadingStarButton: Boolean,
    val showCompactStarDot: Boolean,
    val showTrailingArchiveButton: Boolean,
)

internal fun resolveInboxRowLayout(
    isCompactWidth: Boolean,
    swipeToArchiveEnabled: Boolean,
    alwaysShowLeadingStarButton: Boolean = false,
    showArchiveButtonOverride: Boolean? = null,
): InboxRowLayout =
    InboxRowLayout(
        showLeadingStarButton = alwaysShowLeadingStarButton || !isCompactWidth,
        showCompactStarDot = !alwaysShowLeadingStarButton && isCompactWidth,
        showTrailingArchiveButton =
            showArchiveButtonOverride ?: (!isCompactWidth || !swipeToArchiveEnabled),
    )

@Composable
fun InboxTabContent(
    state: InboxUiState,
    onAction: (MainAction) -> Unit,
    listState: LazyListState = rememberLazyListState(),
    gridState: LazyGridState = rememberLazyGridState(),
    activeAudioEntryId: String? = null,
    entries: List<InboxEntry> = state.visibleEntries,
    selectedFeedId: String? = state.selectedFeedId,
    selectedTag: String? = state.selectedTag,
    onOpenExternalUrl: (String) -> Unit = {},
) {
    var showFilterDrawer by rememberSaveable { mutableStateOf(false) }
    val viewModePresentation = rememberInboxViewModePresentation(state, selectedFeedId, selectedTag)
    val formatFilters =
        remember(selectedFeedId, state.activeFormatFilter, state.allEntries) {
            resolveInboxFormatFilters(state, selectedFeedId)
        }
    val activeFilterCount = resolveInboxActiveFilterCount(state, selectedTag)
    val hideSpinnerForBanner = selectedFeedId == null && LocalHasLiveSyncProgressBanner.current

    RocheRefreshableTabScaffold(
        isRefreshing = isInboxScopeRefreshing(state, selectedFeedId),
        onRefresh = { onAction(resolveInboxRefreshAction(selectedFeedId)) },
        pullToRefreshTestTag = "inbox_pull_to_refresh",
        hideRefreshingIndicatorWhenBannerActive = hideSpinnerForBanner,
        header = {
            InboxHeaderSection(
                state = state,
                entries = entries,
                selectedFeedId = selectedFeedId,
                selectedTag = selectedTag,
                showFilterDrawer = showFilterDrawer,
                activeFilterCount = activeFilterCount,
                viewModePresentation = viewModePresentation,
                onToggleFilterDrawer = { showFilterDrawer = !showFilterDrawer },
                onAction = onAction,
            )
        },
        subHeader = {
            if (!showFilterDrawer) {
                InboxActiveFiltersBar(state, selectedTag, onAction)
            }
        },
        drawer = {
            InboxFilterDrawer(
                visible = showFilterDrawer,
                state = state,
                selectedTag = selectedTag,
                formatFilters = formatFilters,
                hasActiveFilters = activeFilterCount > 0,
                onDismiss = { showFilterDrawer = false },
                onAction = onAction,
            )
        },
    ) {
        InboxEntryListBody(
            state = state,
            entries = entries,
            selectedFeedId = selectedFeedId,
            selectedTag = selectedTag,
            viewConfig = viewModePresentation.config,
            onAction = onAction,
            listState = listState,
            gridState = gridState,
            activeAudioEntryId = activeAudioEntryId,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
}

@Composable
private fun rememberInboxViewModePresentation(
    state: InboxUiState,
    selectedFeedId: String?,
    selectedTag: String?,
): ViewModePresentation {
    val selectedFeed = selectedFeedId?.let { id -> state.feeds.firstOrNull { it.id == id } }
    return remember(
        selectedFeedId,
        selectedTag,
        selectedFeed?.feedType,
        state.activeFormatFilter,
        state.settings.viewModeOverrides,
    ) {
        val scopeKey =
            resolveInboxViewModeScopeKey(selectedFeedId, state.activeFormatFilter, selectedTag)
        val aspectBucket =
            resolveInboxAspectBucket(selectedFeed?.feedType, state.activeFormatFilter)
        val defaultConfig =
            resolveInboxDefaultViewConfig(selectedFeed?.feedType, state.activeFormatFilter)
        ViewModePresentation(
            scopeKey = scopeKey,
            aspectBucket = aspectBucket,
            defaultConfig = defaultConfig,
            config =
                resolveViewModeConfig(defaultConfig, state.settings.viewModeOverrides[scopeKey]),
        )
    }
}

@Composable
internal fun InboxEntryListBody(
    state: InboxUiState,
    onAction: (MainAction) -> Unit,
    listState: LazyListState = rememberLazyListState(),
    gridState: LazyGridState = rememberLazyGridState(),
    activeAudioEntryId: String? = null,
    entries: List<InboxEntry> = state.visibleEntries,
    selectedFeedId: String? = state.selectedFeedId,
    selectedTag: String? = state.selectedTag,
    viewConfig: ViewModeConfig = ViewModeConfig(mode = DisplayViewMode.LIST),
    onOpenExternalUrl: (String) -> Unit = {},
) {
    val selectedFeed = selectedFeedId?.let { id -> state.feeds.firstOrNull { it.id == id } }
    val isSingleFeedScope = selectedFeedId != null
    when {
        entries.isEmpty() -> InboxEmptyOrLoadingPane(state, selectedFeed, selectedTag, onAction)
        viewConfig.mode != DisplayViewMode.LIST ->
            InboxEntryCoverGrid(
                state = state,
                entries = entries,
                selectedFeed = selectedFeed,
                isSingleFeedScope = isSingleFeedScope,
                selectedTag = selectedTag,
                config = viewConfig,
                gridState = gridState,
                activeAudioEntryId = activeAudioEntryId,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        else ->
            InboxEntryListModeBody(
                state = state,
                entries = entries,
                selectedFeed = selectedFeed,
                isSingleFeedScope = isSingleFeedScope,
                selectedTag = selectedTag,
                listState = listState,
                activeAudioEntryId = activeAudioEntryId,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
            )
    }
}

@Composable
private fun InboxEntryListModeBody(
    state: InboxUiState,
    entries: List<InboxEntry>,
    selectedFeed: FeedItem?,
    isSingleFeedScope: Boolean,
    selectedTag: String?,
    listState: LazyListState,
    activeAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val nextQueuedAudioId = state.resolveNextQueuedAudioEntry(activeAudioEntryId)?.id
    val zoneId = remember { ZoneId.systemDefault() }
    val today = remember { LocalDate.now(zoneId) }
    val dayBuckets =
        remember(entries, today, zoneId) {
            entries.map { entry -> resolveInboxDayBucket(entry, today, zoneId) }
        }
    YoutubeAutoBackfillEffect(
        listState = listState,
        selectedFeed = selectedFeed,
        activeFilter = state.activeFilter,
        activeFormatFilter = state.activeFormatFilter,
        selectedTag = selectedTag,
        isInitialLoading = state.isInitialLoading,
        loadedCount = entries.size,
        backfillingFeedId = state.backfillingFeedId,
        cursor =
            selectedFeed?.let {
                state.feedBackfillCursors.cursorForFeed(it.id, it.url, it.includeShorts)
            },
        onAutoBackfill = { feedId ->
            onAction(MainAction.BackfillYoutubeFeed(feedId = feedId, silent = true))
        },
    )
    InboxAutoLoadMoreEffect(
        listState = listState,
        loadedCount = entries.size,
        hasMore = state.hasMore,
        isLoadingMore = state.isLoadingMore,
        onLoadMore = { onAction(MainAction.LoadMoreInbox) },
    )
    InboxEntryLazyList(
        state = state,
        entries = entries,
        dayBuckets = dayBuckets,
        selectedFeed = selectedFeed,
        isSingleFeedScope = isSingleFeedScope,
        selectedTag = selectedTag,
        listState = listState,
        activeAudioEntryId = activeAudioEntryId,
        nextQueuedAudioId = nextQueuedAudioId,
        onAction = onAction,
        onOpenExternalUrl = onOpenExternalUrl,
    )
}

@Composable
private fun InboxEntryLazyList(
    state: InboxUiState,
    entries: List<InboxEntry>,
    dayBuckets: List<String?>,
    selectedFeed: FeedItem?,
    isSingleFeedScope: Boolean,
    selectedTag: String?,
    listState: LazyListState,
    activeAudioEntryId: String?,
    nextQueuedAudioId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isCompactWidth = maxWidth < COMPACT_ROW_BREAKPOINT
        val ultraDense = state.settings.ultraDenseRows
        val swipeToArchive = state.settings.swipeToArchive
        val inFlightOfflineEntryIds = state.inFlightOfflineEntryIds
        val offlineDownloadProgressByEntryId = state.offlineDownloadProgressByEntryId
        val deArrowEnabled = rememberDeArrowEnabled()
        val feedAffinityById =
            remember(state.feeds, isSingleFeedScope) {
                if (isSingleFeedScope) emptyMap() else buildFeedAffinityMap(state.feeds)
            }
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().testTag("inbox_list"),
            contentPadding = PaddingValues(bottom = SINGLE_FAB_LIST_BOTTOM_PADDING),
        ) {
            itemsIndexed(items = entries, key = { _, item -> item.id }) { index, entry ->
                val bucket = dayBuckets[index]
                val showDivider = bucket != null && (index == 0 || dayBuckets[index - 1] != bucket)
                val entryAffinity =
                    entry.feedId?.let { feedAffinityById[it] }?.takeIf { entry.isNew }
                        ?: FeedAffinity.Empty
                InboxEntryListItemBlock(
                    entry = entry,
                    dayBucket = if (showDivider) bucket else null,
                    feedAffinity = entryAffinity,
                    ultraDense = ultraDense,
                    swipeToArchiveEnabled = swipeToArchive,
                    isCompactWidth = isCompactWidth,
                    isDownloadingOffline = entry.id in inFlightOfflineEntryIds,
                    downloadProgress = offlineDownloadProgressByEntryId[entry.id],
                    deArrowEnabled = deArrowEnabled,
                    activeAudioEntryId = activeAudioEntryId,
                    nextQueuedAudioId = nextQueuedAudioId,
                    onAction = onAction,
                    onOpenExternalUrl = onOpenExternalUrl,
                    modifier = Modifier.rocheAnimateItem(this),
                )
            }
            youtubeBackfillFooterItem(
                selectedFeed = selectedFeed,
                selectedTag = selectedTag,
                state = state,
                onAction = onAction,
            )
        }
    }
}

@Composable
private fun InboxEntryListItemBlock(
    entry: InboxEntry,
    dayBucket: String?,
    feedAffinity: FeedAffinity,
    ultraDense: Boolean,
    swipeToArchiveEnabled: Boolean,
    isCompactWidth: Boolean,
    isDownloadingOffline: Boolean,
    downloadProgress: OfflineDownloadProgress?,
    deArrowEnabled: Boolean,
    activeAudioEntryId: String?,
    nextQueuedAudioId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val onOpenVideo = resolveVideoOpenCallback(onOpenExternalUrl)
    Column(modifier = modifier.fillMaxWidth()) {
        if (dayBucket != null) {
            InboxDayDivider(label = dayBucket)
        }
        InboxEntryRowItem(
            entry = entry,
            feedAffinity = feedAffinity,
            ultraDense = ultraDense,
            swipeToArchiveEnabled = swipeToArchiveEnabled,
            isCompactWidth = isCompactWidth,
            isPlayingAudio = entry.id == activeAudioEntryId,
            isQueuedNextAudio = entry.id == nextQueuedAudioId,
            isDownloadingOffline = isDownloadingOffline,
            downloadProgress = downloadProgress,
            deArrowEnabled = deArrowEnabled,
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
            onPlayAudio = { onAction(MainAction.PlayAudioEntry(entry.id, openFullscreen = false)) },
            onDownloadOffline = { onAction(MainAction.ToggleOfflineCache(entry.id)) },
            onCancelDownloadOffline = { onAction(MainAction.CancelOfflineDownload(entry.id)) },
        )
        RocheHairlineDivider(inset = 14.dp)
    }
}

private const val YT_AUTO_BACKFILL_LOOKAHEAD = 3
private val YOUTUBE_BACKFILL_FILTERS = setOf(InboxFilter.UNREAD, InboxFilter.ALL)

internal fun canBackfillYoutubeScope(
    selectedFeed: FeedItem?,
    activeFilter: InboxFilter,
    selectedTag: String?,
    isInitialLoading: Boolean,
    activeFormatFilter: InboxFormatFilter = InboxFormatFilter.ALL,
): Boolean =
    selectedFeed != null &&
        selectedFeed.feedType == FeedType.YOUTUBE &&
        !isInitialLoading &&
        selectedTag == null &&
        activeFilter in YOUTUBE_BACKFILL_FILTERS &&
        (activeFormatFilter == InboxFormatFilter.ALL ||
            activeFormatFilter == InboxFormatFilter.VIDEOS)

internal fun shouldAutoBackfillYoutube(
    selectedFeed: FeedItem?,
    lastVisibleIndex: Int,
    totalItemsCount: Int,
    backfillingFeedId: String?,
    cursor: YoutubeBackfillCursor?,
    activeFilter: InboxFilter = InboxFilter.UNREAD,
    selectedTag: String? = null,
    isInitialLoading: Boolean = false,
    activeFormatFilter: InboxFormatFilter = InboxFormatFilter.ALL,
): Boolean {
    if (
        !canBackfillYoutubeScope(
            selectedFeed,
            activeFilter,
            selectedTag,
            isInitialLoading,
            activeFormatFilter,
        )
    ) {
        return false
    }
    if (totalItemsCount <= 0 || lastVisibleIndex < 0) return false
    if (backfillingFeedId != null) return false
    val blockedByCursor =
        cursor?.hasMore == false || cursor?.lastFailed == true || cursor?.autoPaused == true
    if (blockedByCursor) return false
    val triggerIndex = (totalItemsCount - YT_AUTO_BACKFILL_LOOKAHEAD).coerceAtLeast(0)
    return lastVisibleIndex >= triggerIndex
}

private fun YoutubeBackfillCursor?.canContinueYoutubeAutoBackfill(): Boolean =
    this == null || hasMore && !lastFailed && !autoPaused

@Composable
private fun YoutubeAutoBackfillEffect(
    listState: LazyListState,
    selectedFeed: FeedItem?,
    activeFilter: InboxFilter,
    activeFormatFilter: InboxFormatFilter,
    selectedTag: String?,
    isInitialLoading: Boolean,
    loadedCount: Int,
    backfillingFeedId: String?,
    cursor: YoutubeBackfillCursor?,
    onAutoBackfill: (String) -> Unit,
) {
    YoutubeAutoBackfillObserver(
        scrollStateKey = listState,
        readLayoutBounds = {
            val layout = listState.layoutInfo
            (layout.visibleItemsInfo.lastOrNull()?.index ?: -1) to layout.totalItemsCount
        },
        selectedFeed = selectedFeed,
        activeFilter = activeFilter,
        activeFormatFilter = activeFormatFilter,
        selectedTag = selectedTag,
        isInitialLoading = isInitialLoading,
        loadedCount = loadedCount,
        backfillingFeedId = backfillingFeedId,
        cursor = cursor,
        onAutoBackfill = onAutoBackfill,
    )
}

@Composable
internal fun YoutubeAutoBackfillObserver(
    scrollStateKey: Any,
    readLayoutBounds: () -> Pair<Int, Int>,
    selectedFeed: FeedItem?,
    activeFilter: InboxFilter,
    activeFormatFilter: InboxFormatFilter,
    selectedTag: String?,
    isInitialLoading: Boolean,
    loadedCount: Int,
    backfillingFeedId: String?,
    cursor: YoutubeBackfillCursor?,
    onAutoBackfill: (String) -> Unit,
) {
    val currentOnAutoBackfill by rememberUpdatedState(onAutoBackfill)
    val currentReadBounds by rememberUpdatedState(readLayoutBounds)
    val currentBackfillingId by rememberUpdatedState(backfillingFeedId)
    val currentCursor by rememberUpdatedState(cursor)
    val canAutoLoad =
        canBackfillYoutubeScope(
            selectedFeed,
            activeFilter,
            selectedTag,
            isInitialLoading,
            activeFormatFilter,
        ) && cursor.canContinueYoutubeAutoBackfill()
    LaunchedEffect(
        scrollStateKey,
        selectedFeed?.id,
        activeFilter,
        activeFormatFilter,
        selectedTag,
        isInitialLoading,
        loadedCount,
        cursor?.continuation,
        canAutoLoad,
    ) {
        if (canAutoLoad && selectedFeed != null) {
            snapshotFlow {
                val (lastVisible, totalCount) = currentReadBounds()
                shouldAutoBackfillYoutube(
                    selectedFeed = selectedFeed,
                    lastVisibleIndex = lastVisible,
                    totalItemsCount = totalCount,
                    backfillingFeedId = currentBackfillingId,
                    cursor = currentCursor,
                    activeFilter = activeFilter,
                    selectedTag = selectedTag,
                    isInitialLoading = isInitialLoading,
                    activeFormatFilter = activeFormatFilter,
                )
            }
                .distinctUntilChanged()
                .first { it }
            currentOnAutoBackfill(selectedFeed.id)
        }
    }
}

@Composable
private fun InboxAutoLoadMoreEffect(
    listState: LazyListState,
    loadedCount: Int,
    hasMore: Boolean,
    isLoadingMore: Boolean,
    onLoadMore: () -> Unit,
) {
    val currentOnLoadMore by rememberUpdatedState(onLoadMore)
    LaunchedEffect(listState, loadedCount, hasMore, isLoadingMore) {
        if (hasMore && !isLoadingMore && loadedCount > 0) {
            snapshotFlow {
                val layout = listState.layoutInfo
                val lastVisible = layout.visibleItemsInfo.lastOrNull()?.index ?: -1
                shouldAutoLoadMore(
                    lastVisibleIndex = lastVisible,
                    totalItemsCount = layout.totalItemsCount,
                    hasMore = hasMore,
                    isLoadingMore = isLoadingMore,
                )
            }
                .distinctUntilChanged()
                .first { it }
            currentOnLoadMore()
        }
    }
}

internal data class YoutubeBackfillFooterState(
    val feedId: String,
    val isLoading: Boolean,
    val isDisabled: Boolean,
    val hasMore: Boolean,
    val lastFailed: Boolean,
)

internal fun resolveYoutubeBackfillFooterState(
    selectedFeed: FeedItem?,
    selectedTag: String?,
    state: InboxUiState,
): YoutubeBackfillFooterState? {
    val feed =
        selectedFeed?.takeIf {
            canBackfillYoutubeScope(
                selectedFeed = it,
                activeFilter = state.activeFilter,
                selectedTag = selectedTag,
                isInitialLoading = state.isInitialLoading,
                activeFormatFilter = state.activeFormatFilter,
            )
        } ?: return null
    val cursor = state.feedBackfillCursors.cursorForFeed(feed.id, feed.url, feed.includeShorts)
    val isLoading = state.backfillingFeedId == feed.id
    return YoutubeBackfillFooterState(
        feedId = feed.id,
        isLoading = isLoading,
        isDisabled = state.backfillingFeedId != null && !isLoading,
        hasMore = cursor?.hasMore != false,
        lastFailed = cursor?.lastFailed == true,
    )
}

private fun LazyListScope.youtubeBackfillFooterItem(
    selectedFeed: FeedItem?,
    selectedTag: String?,
    state: InboxUiState,
    onAction: (MainAction) -> Unit,
) {
    val footer = resolveYoutubeBackfillFooterState(selectedFeed, selectedTag, state) ?: return
    item(key = "yt_backfill_footer_${footer.feedId}") {
        YoutubeBackfillFooter(
            footerState = footer,
            onLoadOlder = { onAction(MainAction.BackfillYoutubeFeed(footer.feedId)) },
        )
    }
}

@Composable
private fun InboxEmptyOrLoadingPane(
    state: InboxUiState,
    selectedFeed: FeedItem?,
    selectedTag: String?,
    onAction: (MainAction) -> Unit,
) {
    if (state.isInitialLoading) {
        RocheTabLoadingState(label = "Loading inbox…", testTag = "inbox_loading_state")
    } else {
        val footer = resolveYoutubeBackfillFooterState(selectedFeed, selectedTag, state)
        val hasEntriesAtAll = resolveHasEntriesInInboxScope(state, selectedFeed, selectedTag)
        val footerSlot: (@Composable () -> Unit)? = footer?.let { footerState ->
            {
                YoutubeBackfillFooter(
                    footerState = footerState,
                    onLoadOlder = {
                        onAction(MainAction.BackfillYoutubeFeed(footerState.feedId))
                    },
                )
            }
        }
        if (selectedFeed != null && selectedTag == null) {
            ScopedFeedEmptyState(
                feed = selectedFeed,
                model =
                    resolveScopedFeedEmptyState(
                        feed = selectedFeed,
                        hasEntriesAtAll = hasEntriesAtAll,
                        activeFilter = state.activeFilter,
                        activeFormatFilter = state.activeFormatFilter,
                        isRefreshing = selectedFeed.id in state.refreshingFeedIds,
                    ),
                onAction = onAction,
                content = footerSlot,
            )
        } else {
            InboxEmptyState(
                hasEntriesAtAll = hasEntriesAtAll,
                canResetFilter =
                    state.activeFilter != InboxFilter.ALL ||
                        state.activeFormatFilter != InboxFormatFilter.ALL,
                onShowAllClick = {
                    onAction(MainAction.SelectFilter(InboxFilter.ALL))
                    onAction(MainAction.SelectInboxFormatFilter(InboxFormatFilter.ALL))
                },
                onManageFeedsClick = { onAction(MainAction.SelectTab(AppTab.FEEDS)) },
                onSyncClick = { onAction(MainAction.SyncNow) },
                content = footerSlot,
            )
        }
    }
}

private fun resolveHasEntriesInInboxScope(
    state: InboxUiState,
    selectedFeed: FeedItem?,
    selectedTag: String?,
): Boolean =
    state.hasAnyEntriesInScope
        ?: hasEntriesInCurrentInboxScope(
            allEntries = state.allEntries,
            selectedFeed = selectedFeed,
            selectedTag = selectedTag,
        )

internal fun hasEntriesInCurrentInboxScope(
    allEntries: List<InboxEntry>,
    selectedFeed: FeedItem?,
    selectedTag: String?,
): Boolean =
    when {
        selectedTag != null ->
            allEntries.any { entry -> entry.tags.any { it.equals(selectedTag, ignoreCase = true) } }
        selectedFeed != null -> allEntries.any { it.feedId == selectedFeed.id }
        else -> allEntries.any { it.visibleInFeedInbox }
    }

@Composable
internal fun YoutubeBackfillFooter(
    footerState: YoutubeBackfillFooterState,
    onLoadOlder: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Box(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (!footerState.hasMore) {
            Text(
                text = "All available videos loaded",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                modifier = Modifier.testTag("youtube_backfill_done_label"),
            )
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (footerState.lastFailed && !footerState.isLoading) {
                    Text(
                        text = "Could not load older videos",
                        color = colors.textMuted,
                        fontSize = 12.sp,
                        modifier = Modifier.testTag("youtube_backfill_error_label"),
                    )
                }
                YoutubeBackfillButton(
                    isLoading = footerState.isLoading,
                    enabled = !footerState.isLoading && !footerState.isDisabled,
                    label = if (footerState.lastFailed) "Retry" else "Load older videos",
                    onClick = onLoadOlder,
                )
            }
        }
    }
}

@Composable
private fun YoutubeBackfillButton(
    isLoading: Boolean,
    enabled: Boolean,
    label: String,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Control
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier =
            Modifier.minimumInteractiveComponentSize()
                .heightIn(min = 40.dp)
                .clip(shape)
                .background(colors.surfaceElevated)
                .border(1.dp, colors.controlOutline, shape)
                .clickable(enabled = enabled, onClick = onClick)
                .semantics {
                    role = Role.Button
                    if (!enabled) {
                        disabled()
                    }
                }
                .padding(horizontal = 18.dp, vertical = 9.dp)
                .testTag("youtube_load_older_videos_btn"),
    ) {
        if (isLoading) {
            CircularProgressIndicator(
                color = colors.accentBlue,
                strokeWidth = 2.dp,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = "Loading older videos…",
                color = colors.textSecondary,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
            )
        } else {
            Text(
                text = label,
                color = if (enabled) colors.textPrimary else colors.textMuted,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun InboxDayDivider(label: String) {
    val colors = LocalRocheColors.current
    Box(
        modifier =
            Modifier.fillMaxWidth()
                .background(colors.background)
                .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 5.dp)
    ) {
        Text(
            text = label.uppercase(),
            color = colors.textMuted,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.8.sp,
            modifier = Modifier.semantics { heading() },
        )
    }
}

internal fun resolveInboxDayBucket(
    entry: InboxEntry,
    today: LocalDate,
    zoneId: ZoneId,
): String? {
    val instant =
        parseIsoInstant(entry.publishedAt) ?: parseIsoInstant(entry.createdAt) ?: return null
    val entryDate = instant.atZone(zoneId).toLocalDate()
    val daysAgo = ChronoUnit.DAYS.between(entryDate, today)
    return when {
        daysAgo <= 0L -> "Today"
        daysAgo == 1L -> "Yesterday"
        daysAgo <= DAYS_IN_WEEK -> "This Week"
        else -> "Earlier"
    }
}

@Composable
private fun InboxHeaderSection(
    state: InboxUiState,
    entries: List<InboxEntry>,
    selectedFeedId: String?,
    selectedTag: String?,
    showFilterDrawer: Boolean,
    activeFilterCount: Int,
    viewModePresentation: ViewModePresentation,
    onToggleFilterDrawer: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val hasScopeFilter = selectedFeedId != null || selectedTag != null
    val selectedFeed = selectedFeedId?.let { id -> state.feeds.firstOrNull { it.id == id } }
    val dismissSummary =
        resolveInboxBatchDismissSummary(state, entries, selectedFeedId, selectedTag)
    val isSummaryPending = isInboxBatchDismissSummaryPending(state, selectedFeedId, selectedTag)
    var pendingConfirm by
        rememberSaveable(
            state.activeFilter,
            state.activeFormatFilter,
            selectedFeedId,
            selectedTag,
            stateSaver = pendingBatchDismissConfirmSaver,
        ) {
            mutableStateOf(null)
        }
    val title = resolveInboxHeaderTitle(state, selectedFeedId, selectedTag)
    RocheTabTopHeader(
        title = title,
        badgeText =
            resolveInboxHeaderBadgeText(state, entries, selectedFeedId, selectedFeed, selectedTag),
        showCastButton = false,
        onBackToHome = resolveInboxBackToHomeAction(hasScopeFilter, state, onAction),
        navigationAction = resolveInboxScopeBackAction(hasScopeFilter, onAction),
        titleLeadingContent = resolveInboxHeaderLeadingBadge(selectedFeed, title),
    ) {
        InboxHeaderActions(
            selectedFeedId = selectedFeedId,
            dismissSummary = dismissSummary,
            isBatchDismissSummaryPending = isSummaryPending,
            hasOverflowCandidates = entries.isNotEmpty() || state.hasMore,
            showFilterDrawer = showFilterDrawer,
            activeFilterCount = activeFilterCount,
            viewModePresentation = viewModePresentation,
            onToggleFilterDrawer = onToggleFilterDrawer,
            onOpenFeedSettings =
                selectedFeed?.let { feed ->
                    { onAction(MainAction.OpenFeedContextSheet(feed.id)) }
                },
            onRequestBatchDismiss = { days ->
                pendingConfirm =
                    resolvePendingConfirmIfReady(isSummaryPending, dismissSummary, days)
                        ?: pendingConfirm
            },
            onAction = onAction,
        )
    }
    InboxScopedFeedHeaderBanners(state, entries, selectedFeed, selectedTag, onAction)
    pendingConfirm?.let { confirm ->
        ArchiveAllConfirmDialog(
            confirm = confirm,
            scopeTitle = title,
            onDismiss = { pendingConfirm = null },
            onConfirmAction = { action ->
                pendingConfirm = null
                onAction(action)
            },
        )
    }
}

@Composable
private fun InboxScopedFeedHeaderBanners(
    state: InboxUiState,
    entries: List<InboxEntry>,
    selectedFeed: FeedItem?,
    selectedTag: String?,
    onAction: (MainAction) -> Unit,
) {
    if (selectedFeed == null || selectedTag != null) return
    val showBanners =
        shouldShowScopedFeedStatusBanners(
            entriesEmpty = entries.isEmpty(),
            isInitialLoading = state.isInitialLoading,
            hasEntriesAtAll = resolveHasEntriesInInboxScope(state, selectedFeed, selectedTag),
        )
    ScopedFeedStatusBanners(
        feed = selectedFeed,
        isRefreshing = selectedFeed.id in state.refreshingFeedIds,
        showPausedAndErrorBanners = showBanners,
        onAction = onAction,
    )
}

private fun resolvePendingConfirmIfReady(
    isSummaryPending: Boolean,
    dismissSummary: InboxBatchDismissSummary,
    days: Int?,
): PendingBatchDismissConfirm? {
    if (isSummaryPending) return null
    return dismissSummary.toPendingConfirm(days).takeIf { it.count > 0 }
}

private fun resolveInboxBackToHomeAction(
    hasScopeFilter: Boolean,
    state: InboxUiState,
    onAction: (MainAction) -> Unit,
): (() -> Unit)? =
    if (!hasScopeFilter && state.settings.isUnpinnedDestination(AppTab.INBOX)) {
        { onAction(MainAction.SelectTab(AppTab.HOME)) }
    } else {
        null
    }

private fun resolveInboxHeaderLeadingBadge(
    selectedFeed: FeedItem?,
    title: String,
): (@Composable () -> Unit)? = selectedFeed?.let { feed ->
    {
        SiteFaviconBadge(
            faviconCandidates = feed.faviconCandidates,
            domain = feed.displayDomain,
            title = title,
            feedType = feed.feedType,
            size = 22.dp,
        )
    }
}

private fun resolveInboxScopeBackAction(
    hasScopeFilter: Boolean,
    onAction: (MainAction) -> Unit,
): (@Composable () -> Unit)? =
    if (hasScopeFilter) {
        {
            val colors = LocalRocheColors.current
            RocheIconActionButton(
                contentDescription = "Back",
                outlined = false,
                onClick = { onAction(MainAction.NavigateBackFromScope) },
                modifier = Modifier.testTag("clear_scope_btn"),
            ) {
                BackArrowIcon(tint = colors.accentBlue, size = 19.dp)
            }
        }
    } else {
        null
    }

private fun resolveInboxHeaderTitle(
    state: InboxUiState,
    selectedFeedId: String?,
    selectedTag: String?,
): String =
    when {
        selectedFeedId != null -> resolveSelectedFeedTitle(state, selectedFeedId)
        selectedTag != null -> "#$selectedTag"
        else -> "Inbox"
    }

private fun resolveSelectedFeedTitle(state: InboxUiState, selectedFeedId: String): String {
    val rawTitle = state.feeds.firstOrNull { it.id == selectedFeedId }?.title
    return rawTitle?.let(::stripInlineMathDelimiters)?.takeIf { it.isNotBlank() } ?: "Feed"
}

internal enum class InboxHeaderActionSlot {
    TAG_FILTER,
    FEED_SETTINGS,
    OVERFLOW_MENU,
}

internal fun resolveInboxHeaderActionSlots(
    hasTags: Boolean,
    hasScopedFeedSettings: Boolean,
    unarchivedCount: Int,
    keepOverflowMounted: Boolean = false,
    isFeedScoped: Boolean = hasScopedFeedSettings,
): List<InboxHeaderActionSlot> = buildList {
    if (hasTags) {
        add(InboxHeaderActionSlot.TAG_FILTER)
    }
    if (hasScopedFeedSettings) {
        add(InboxHeaderActionSlot.FEED_SETTINGS)
    } else if (!isFeedScoped && (unarchivedCount > 0 || keepOverflowMounted)) {
        add(InboxHeaderActionSlot.OVERFLOW_MENU)
    }
}

@Composable
private fun InboxHeaderActions(
    selectedFeedId: String? = null,
    dismissSummary: InboxBatchDismissSummary,
    isBatchDismissSummaryPending: Boolean = false,
    hasOverflowCandidates: Boolean = false,
    showFilterDrawer: Boolean,
    activeFilterCount: Int,
    viewModePresentation: ViewModePresentation,
    onToggleFilterDrawer: () -> Unit,
    onOpenFeedSettings: (() -> Unit)? = null,
    onRequestBatchDismiss: (Int?) -> Unit,
    onAction: (MainAction) -> Unit,
) {
    var overflowMenuExpanded by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(isBatchDismissSummaryPending, dismissSummary.dismissibleCount) {
        if (!isBatchDismissSummaryPending && dismissSummary.dismissibleCount <= 0) {
            overflowMenuExpanded = false
        }
    }
    val slots =
        resolveInboxHeaderActionSlots(
            hasTags = true,
            hasScopedFeedSettings = selectedFeedId != null && onOpenFeedSettings != null,
            unarchivedCount = dismissSummary.dismissibleCount,
            keepOverflowMounted =
                overflowMenuExpanded || isBatchDismissSummaryPending && hasOverflowCandidates,
            isFeedScoped = selectedFeedId != null,
        )
    slots.forEach { slot ->
        when (slot) {
            InboxHeaderActionSlot.TAG_FILTER -> {
                RocheFilterFunnelButton(
                    expanded = showFilterDrawer,
                    activeCount = activeFilterCount,
                    contentDescription = "Filter inbox",
                    onClick = onToggleFilterDrawer,
                    modifier = Modifier.testTag("inbox_tag_filter_btn"),
                )
                ViewModeMenuButton(
                    config = viewModePresentation.config,
                    defaultConfig = viewModePresentation.defaultConfig,
                    aspectBucket = viewModePresentation.aspectBucket,
                    onViewModeChange = { change ->
                        onAction(
                            MainAction.UpdateViewMode(
                                scopeKey = viewModePresentation.scopeKey,
                                change = change,
                            )
                        )
                    },
                    testTagPrefix = "inbox_view_mode",
                )
            }
            InboxHeaderActionSlot.FEED_SETTINGS -> {
                InboxScopedFeedSettingsButton(onClick = requireNotNull(onOpenFeedSettings))
            }
            InboxHeaderActionSlot.OVERFLOW_MENU -> {
                InboxOverflowMenuButton(
                    dismissSummary = dismissSummary,
                    isSummaryPending = isBatchDismissSummaryPending,
                    menuExpanded = overflowMenuExpanded,
                    onMenuExpandedChange = { overflowMenuExpanded = it },
                    onRequestBatchDismiss = onRequestBatchDismiss,
                )
            }
        }
    }
}

@Composable
private fun InboxScopedFeedSettingsButton(onClick: () -> Unit) {
    val colors = LocalRocheColors.current
    RocheIconActionButton(
        contentDescription = "Feed settings",
        outlined = false,
        onClick = onClick,
        modifier = Modifier.testTag("inbox_scoped_feed_settings_btn"),
    ) {
        MoreDotsIcon(tint = colors.textSecondary, size = 18.dp)
    }
}

@Composable
private fun InboxOverflowMenuButton(
    dismissSummary: InboxBatchDismissSummary,
    isSummaryPending: Boolean = false,
    menuExpanded: Boolean,
    onMenuExpandedChange: (Boolean) -> Unit,
    onRequestBatchDismiss: (Int?) -> Unit,
) {
    val colors = LocalRocheColors.current
    Box {
        RocheIconActionButton(
            contentDescription = "More inbox actions",
            outlined = false,
            onClick = { onMenuExpandedChange(true) },
            modifier = Modifier.testTag("inbox_more_btn"),
        ) {
            MoreDotsIcon(tint = colors.textSecondary, size = 18.dp)
        }
        RocheDropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { onMenuExpandedChange(false) },
        ) {
            if (isSummaryPending) {
                DropdownMenuItem(
                    text = {
                        Text(
                            text = "Counting items…",
                            color = colors.textMuted,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    },
                    enabled = false,
                    onClick = {},
                    modifier = Modifier.testTag("archive_counting_items_btn"),
                )
            } else {
                InboxOverflowMenuItems(
                    dismissSummary = dismissSummary,
                    onSelectDays = { days ->
                        onMenuExpandedChange(false)
                        onRequestBatchDismiss(days)
                    },
                )
            }
        }
    }
}

@Composable
private fun InboxOverflowMenuItems(
    dismissSummary: InboxBatchDismissSummary,
    onSelectDays: (Int?) -> Unit,
) {
    val colors = LocalRocheColors.current
    val hasOlder7d = dismissSummary.olderThan7DaysCount > 0
    val hasOlder30d = dismissSummary.olderThan30DaysCount > 0
    if (hasOlder7d) {
        InboxOlderThanMenuItem(
            days = BATCH_DISMISS_OLDER_THAN_7_DAYS,
            count = dismissSummary.olderThan7DaysCount,
            testTag = "archive_older_7d_btn",
            onClick = { onSelectDays(BATCH_DISMISS_OLDER_THAN_7_DAYS) },
        )
    }
    if (hasOlder30d) {
        InboxOlderThanMenuItem(
            days = BATCH_DISMISS_OLDER_THAN_30_DAYS,
            count = dismissSummary.olderThan30DaysCount,
            testTag = "archive_older_30d_btn",
            onClick = { onSelectDays(BATCH_DISMISS_OLDER_THAN_30_DAYS) },
        )
    }
    if (hasOlder7d || hasOlder30d) {
        HorizontalDivider(color = colors.border, thickness = 1.dp)
    }
    if (dismissSummary.dismissibleCount > 0) {
        DropdownMenuItem(
            text = { Text("Dismiss All", color = colors.accentIndianRed) },
            onClick = { onSelectDays(null) },
            modifier = Modifier.testTag("archive_all_btn"),
        )
    }
}

@Composable
private fun InboxOlderThanMenuItem(
    days: Int,
    count: Int,
    testTag: String,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    DropdownMenuItem(
        text = {
            Text(
                "Dismiss Older Than $days Days (${formatIntegerCount(count)})",
                color = colors.textPrimary,
            )
        },
        onClick = onClick,
        modifier = Modifier.testTag(testTag),
    )
}

private fun resolveInboxActiveFilterCount(
    state: InboxUiState,
    selectedTag: String?,
): Int {
    var count = 0
    if (state.activeFilter != InboxFilter.UNREAD) count += 1
    if (state.activeFormatFilter != InboxFormatFilter.ALL) count += 1
    if (selectedTag != null) count += 1
    return count
}

private fun resetInboxFilters(
    state: InboxUiState,
    selectedTag: String?,
    onAction: (MainAction) -> Unit,
) {
    if (state.activeFilter != InboxFilter.UNREAD) {
        onAction(MainAction.SelectFilter(InboxFilter.UNREAD))
    }
    if (state.activeFormatFilter != InboxFormatFilter.ALL) {
        onAction(MainAction.SelectInboxFormatFilter(InboxFormatFilter.ALL))
    }
    if (selectedTag != null) {
        onAction(MainAction.FilterByTag(null))
    }
}

@Composable
private fun InboxActiveFiltersBar(
    state: InboxUiState,
    selectedTag: String?,
    onAction: (MainAction) -> Unit,
) {
    val chips = buildList {
        if (state.activeFilter != InboxFilter.UNREAD) {
            add(
                ActiveFilterChipSpec(
                    label = state.activeFilter.label,
                    testTag = "inbox_active_status_chip",
                    onRemove = { onAction(MainAction.SelectFilter(InboxFilter.UNREAD)) },
                )
            )
        }
        if (state.activeFormatFilter != InboxFormatFilter.ALL) {
            add(
                ActiveFilterChipSpec(
                    label = state.activeFormatFilter.label,
                    testTag = "inbox_active_format_chip",
                    onRemove = {
                        onAction(MainAction.SelectInboxFormatFilter(InboxFormatFilter.ALL))
                    },
                )
            )
        }
        if (selectedTag != null) {
            add(
                ActiveFilterChipSpec(
                    label = "#$selectedTag",
                    testTag = "inbox_active_tag_chip",
                    onRemove = { onAction(MainAction.FilterByTag(null)) },
                )
            )
        }
    }
    RocheActiveFiltersBar(
        chips = chips,
        onResetAll = { resetInboxFilters(state, selectedTag, onAction) },
    )
}

@Composable
private fun InboxFilterDrawer(
    visible: Boolean,
    state: InboxUiState,
    selectedTag: String?,
    formatFilters: List<InboxFormatFilter>,
    hasActiveFilters: Boolean,
    onDismiss: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    RocheFilterDrawerPanel(
        visible = visible,
        hasActiveFilters = hasActiveFilters,
        onResetFilters = { resetInboxFilters(state, selectedTag, onAction) },
        onDismiss = onDismiss,
        testTag = "inbox_tag_filter_drawer",
    ) {
        RocheFilterSection(title = "Status") {
            InboxFilter.statusStripFilters.forEach { filter ->
                FilterChipPill(
                    label = filter.label,
                    selected = state.activeFilter == filter,
                    role = Role.RadioButton,
                    onClick = { onAction(MainAction.SelectFilter(filter)) },
                    modifier = Modifier.testTag("inbox_status_${filter.name.lowercase()}"),
                )
            }
        }
        if (formatFilters.isNotEmpty()) {
            RocheFilterSection(title = "Format") {
                formatFilters.forEach { format ->
                    FilterChipPill(
                        label = format.label,
                        selected = state.activeFormatFilter == format,
                        role = Role.RadioButton,
                        onClick = { onAction(MainAction.SelectInboxFormatFilter(format)) },
                        modifier = Modifier.testTag("inbox_format_${format.name.lowercase()}"),
                    )
                }
            }
        }
        if (state.tags.isNotEmpty()) {
            RocheFilterSection(title = "Tags") {
                state.tags.forEach { tag ->
                    val isSelected = selectedTag == tag.name
                    FilterChipPill(
                        label = "#${tag.name} (${tag.unreadCount})",
                        selected = isSelected,
                        role = Role.RadioButton,
                        onClick = {
                            onDismiss()
                            onAction(MainAction.FilterByTag(if (isSelected) null else tag.name))
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ArchiveAllConfirmDialog(
    confirm: PendingBatchDismissConfirm,
    scopeTitle: String,
    onDismiss: () -> Unit,
    onConfirmAction: (MainAction) -> Unit,
) {
    val copy = buildBatchDismissDialogCopy(confirm, scopeTitle)
    BulkDismissConfirmDialog(
        count = confirm.count,
        protectedCount = confirm.protectedCount,
        title = copy.title,
        message = copy.message,
        confirmLabel = copy.confirmLabel,
        confirmTestTag = "confirm_archive_all_btn",
        onDismiss = onDismiss,
        onConfirm = {
            onConfirmAction(
                MainAction.ArchiveVisibleEntries(
                    olderThanDays = confirm.olderThanDays,
                    cutoffIso = confirm.cutoffIso,
                    expectedMaxCount = confirm.count,
                )
            )
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InboxEmptyState(
    hasEntriesAtAll: Boolean,
    canResetFilter: Boolean,
    onShowAllClick: () -> Unit,
    onManageFeedsClick: () -> Unit,
    onSyncClick: () -> Unit,
    content: (@Composable () -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    Box(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text =
                    if (hasEntriesAtAll) {
                        "No feed items match this filter."
                    } else {
                        "Your feed inbox is empty."
                    },
                color = colors.textSecondary,
                fontSize = 14.sp,
                fontWeight = FontWeight.Normal,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (canResetFilter) {
                    HeaderActionButton(
                        label = "Show All",
                        onClick = onShowAllClick,
                        modifier = Modifier.testTag("inbox_show_all_btn"),
                    )
                }
                HeaderActionButton(label = "Manage Feeds", onClick = onManageFeedsClick)
                HeaderActionButton(label = "Sync", onClick = onSyncClick)
            }
            content?.invoke()
        }
    }
}

internal fun resolveInboxFormatFilters(
    state: InboxUiState,
    selectedFeedId: String? = state.selectedFeedId,
): List<InboxFormatFilter> {
    val feedId = selectedFeedId ?: return InboxFormatFilter.chipFilters
    val distinctShapes =
        state.allEntries
            .asSequence()
            .filter { it.feedId == feedId }
            .map { it.contentType to it.isPlayableAudio }
            .distinct()
            .take(2)
            .count()
    return if (distinctShapes > 1 || state.activeFormatFilter != InboxFormatFilter.ALL) {
        InboxFormatFilter.chipFilters
    } else {
        emptyList()
    }
}

@Composable
internal fun InboxEntryRowItem(
    entry: InboxEntry,
    ultraDense: Boolean,
    swipeToArchiveEnabled: Boolean,
    onOpen: () -> Unit,
    onLongPress: () -> Unit,
    onToggleStar: () -> Unit,
    onToggleArchive: () -> Unit,
    feedAffinity: FeedAffinity = FeedAffinity.Empty,
    isCompactWidth: Boolean = true,
    alwaysShowLeadingStarButton: Boolean = false,
    showArchiveButtonOverride: Boolean? = null,
    isPlayingAudio: Boolean = false,
    isQueuedNextAudio: Boolean = false,
    isDownloadingOffline: Boolean = false,
    downloadProgress: OfflineDownloadProgress? = null,
    deArrowEnabled: Boolean? = null,
    onPlayAudio: (() -> Unit)? = null,
    onDownloadOffline: (() -> Unit)? = null,
    onCancelDownloadOffline: (() -> Unit)? = null,
) {
    val layout =
        resolveInboxRowLayout(
            isCompactWidth = isCompactWidth,
            swipeToArchiveEnabled = swipeToArchiveEnabled,
            alwaysShowLeadingStarButton = alwaysShowLeadingStarButton,
            showArchiveButtonOverride = showArchiveButtonOverride,
        )
    val rowContent: @Composable () -> Unit = {
        InboxEntryRowSurface(
            entry = entry,
            feedAffinity = feedAffinity,
            ultraDense = ultraDense,
            layout = layout,
            isPlayingAudio = isPlayingAudio,
            isQueuedNextAudio = isQueuedNextAudio,
            isDownloadingOffline = isDownloadingOffline,
            downloadProgress = downloadProgress,
            deArrowEnabled = deArrowEnabled,
            onOpen = onOpen,
            onLongPress = onLongPress,
            onToggleStar = onToggleStar,
            onToggleArchive = onToggleArchive,
            onPlayAudio = onPlayAudio,
            onDownloadOffline = onDownloadOffline,
            onCancelDownloadOffline = onCancelDownloadOffline,
        )
    }
    RocheSwipeToDismissRow(
        resetKey = entry.status to entry.isFinished,
        onSwipeDismiss = onToggleArchive,
        dismissLabel = if (entry.isDismissed) "Mark New" else "Dismiss",
        isDismissed = entry.isDismissed,
        enabled = swipeToArchiveEnabled,
        content = rowContent,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun InboxEntryRowSurface(
    entry: InboxEntry,
    feedAffinity: FeedAffinity,
    ultraDense: Boolean,
    layout: InboxRowLayout,
    isPlayingAudio: Boolean,
    isQueuedNextAudio: Boolean,
    isDownloadingOffline: Boolean,
    downloadProgress: OfflineDownloadProgress?,
    deArrowEnabled: Boolean?,
    onOpen: () -> Unit,
    onLongPress: () -> Unit,
    onToggleStar: () -> Unit,
    onToggleArchive: () -> Unit,
    onPlayAudio: (() -> Unit)?,
    onDownloadOffline: (() -> Unit)?,
    onCancelDownloadOffline: (() -> Unit)?,
) {
    val deArrow = rememberInboxEntryDeArrow(entry, enabledOverride = deArrowEnabled)
    val hasThumb = rememberHasThumbnailSource(entry) || !deArrow.primaryThumbnailUrl.isNullOrBlank()
    val contentVerticalPadding = if (ultraDense) 6.dp else 10.dp
    Row(
        modifier =
            Modifier.inboxRowSurfaceModifier(
                entry = entry,
                feedAffinity = feedAffinity,
                layout = layout,
                isPlayingAudio = isPlayingAudio,
                isQueuedNextAudio = isQueuedNextAudio,
                onOpen = onOpen,
                onLongPress = onLongPress,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        InboxEntryLeadingVisuals(
            entry = entry,
            deArrow = deArrow,
            hasThumbnail = hasThumb,
            ultraDense = ultraDense,
            thumbnailVerticalPadding = contentVerticalPadding,
            showLeadingStarButton = layout.showLeadingStarButton,
            onToggleStar = onToggleStar,
        )
        InboxEntryTextColumn(
            entry = entry,
            displayTitle = deArrow.displayTitle,
            feedAffinity = feedAffinity,
            ultraDense = ultraDense,
            showCompactStarDot = layout.showCompactStarDot,
            modifier = Modifier.weight(1f).padding(vertical = contentVerticalPadding),
        )
        EntryTrailingActionButtons(
            entry = entry,
            displayTitle = deArrow.displayTitle,
            isPlayingAudio = isPlayingAudio,
            showArchiveButton = layout.showTrailingArchiveButton,
            isDownloadingOffline = isDownloadingOffline,
            downloadProgress = downloadProgress,
            onPlayAudio = onPlayAudio,
            onDownloadOffline = onDownloadOffline,
            onCancelDownloadOffline = onCancelDownloadOffline,
            onToggleArchive = onToggleArchive,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Modifier.inboxRowSurfaceModifier(
    entry: InboxEntry,
    feedAffinity: FeedAffinity,
    layout: InboxRowLayout,
    isPlayingAudio: Boolean,
    isQueuedNextAudio: Boolean,
    onOpen: () -> Unit,
    onLongPress: () -> Unit,
): Modifier {
    val colors = LocalRocheColors.current
    val startPadding = if (layout.showLeadingStarButton) 4.dp else 14.dp
    val endPadding = if (layout.showTrailingArchiveButton) 4.dp else 14.dp
    val highlight =
        resolveInboxRowHighlight(colors, isPlayingAudio, isQueuedNextAudio, feedAffinity)
    val rowStateLabel = buildInboxRowStateLabel(entry, isPlayingAudio, isQueuedNextAudio)
    return fillMaxWidth()
        .heightIn(min = 48.dp)
        .background(highlight.background)
        .drawAffinityLeftWash(highlight.washColor)
        .drawLeftAccentBar(highlight.leftAccentColor, width = highlight.leftAccentWidth)
        .combinedClickable(
            onClick = onOpen,
            onLongClick = onLongPress,
            onLongClickLabel = "More entry actions",
        )
        .semantics {
            if (rowStateLabel.isNotEmpty()) {
                stateDescription = rowStateLabel
            }
        }
        .padding(start = startPadding, end = endPadding)
        .testTag("entry_row_${entry.id}")
}

internal fun InboxEntry.hasThumbnailSource(): Boolean =
    !thumbnailMediaId.isNullOrBlank() ||
        !effectiveThumbnailUrl.isNullOrBlank() ||
        resolvePodcastFeedCoverFallback(this) != null ||
        contentType == ContentType.EPUB && isCachedOffline

@Composable
private fun rememberHasThumbnailSource(entry: InboxEntry): Boolean =
    remember(
        entry.thumbnailMediaId,
        entry.thumbnailUrl,
        entry.contentHtml,
        entry.url,
        entry.entryKind,
        entry.contentType,
        entry.isCachedOffline,
        entry.feedThumbnailUrl,
    ) {
        entry.hasThumbnailSource()
    }

@Composable
private fun InboxEntryLeadingVisuals(
    entry: InboxEntry,
    deArrow: DeArrowUiResult,
    hasThumbnail: Boolean,
    ultraDense: Boolean,
    thumbnailVerticalPadding: androidx.compose.ui.unit.Dp,
    showLeadingStarButton: Boolean,
    onToggleStar: () -> Unit,
) {
    if (showLeadingStarButton) {
        EntryLeadingStarButton(
            entry = entry,
            displayTitle = deArrow.displayTitle,
            onToggleStar = onToggleStar,
        )
    }
    if (hasThumbnail) {
        EntryLandscapeThumbnail(
            entry = entry,
            width = if (ultraDense) 64.dp else 88.dp,
            height = if (ultraDense) 44.dp else 62.dp,
            cornerRadius = if (ultraDense) RocheCornerRadius.Micro else RocheCornerRadius.Small,
            showBorder = true,
            deArrow = deArrow,
            modifier = Modifier.padding(vertical = thumbnailVerticalPadding),
        )
    }
}

internal data class InboxRowHighlight(
    val background: Color,
    val washColor: Color? = null,
    val leftAccentColor: Color? = null,
    val leftAccentWidth: Dp = 3.dp,
)

internal fun resolveInboxRowHighlight(
    colors: RocheColors,
    isPlayingAudio: Boolean,
    isQueuedNextAudio: Boolean,
    feedAffinity: FeedAffinity,
): InboxRowHighlight =
    when {
        isPlayingAudio ->
            InboxRowHighlight(
                background =
                    colors.accentBlue
                        .copy(alpha = PLAYING_ROW_BG_ALPHA)
                        .compositeOver(colors.background),
                leftAccentColor = colors.accentBlue,
            )
        isQueuedNextAudio ->
            InboxRowHighlight(
                background =
                    colors.accentVerdigris
                        .copy(alpha = QUEUED_ROW_BG_ALPHA)
                        .compositeOver(colors.background),
                leftAccentColor = colors.accentVerdigris,
            )
        feedAffinity.hasVisualHint ->
            InboxRowHighlight(
                background = colors.background,
                washColor = resolveAffinityWashColor(colors, feedAffinity),
                leftAccentColor = resolveAffinityBarColor(colors, feedAffinity),
                leftAccentWidth = AFFINITY_LEFT_BAR_WIDTH,
            )
        else -> InboxRowHighlight(background = colors.background)
    }

private fun buildInboxRowStateLabel(
    entry: InboxEntry,
    isPlayingAudio: Boolean,
    isQueuedNextAudio: Boolean,
): String = buildList {
    when {
        isPlayingAudio -> add("Now playing")
        isQueuedNextAudio -> add("Queued next")
    }
    when {
        entry.isFinished -> add("Finished")
        entry.isDismissed -> add("Dismissed")
        entry.isNew -> add("New")
    }
    if (entry.isFavorite) add("Starred")
}
    .joinToString(", ")

@Composable
private fun EntryLeadingStarButton(
    entry: InboxEntry,
    displayTitle: String,
    onToggleStar: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val cleanTitle = remember(displayTitle) { stripInlineMathDelimiters(displayTitle) }
    val starDescription = if (entry.isFavorite) "Unstar $cleanTitle" else "Star $cleanTitle"
    val starTint = if (entry.isFavorite) colors.accentEcru else colors.textMuted

    RocheIconActionButton(
        contentDescription = starDescription,
        onClick = onToggleStar,
        outlined = false,
        modifier = Modifier.testTag("star_btn_${entry.id}"),
    ) {
        StarIcon(
            tint = starTint,
            isStarred = entry.isFavorite,
            size = 16.dp,
        )
    }
}

@Composable
private fun EntryTrailingActionButtons(
    entry: InboxEntry,
    displayTitle: String,
    isPlayingAudio: Boolean,
    showArchiveButton: Boolean,
    isDownloadingOffline: Boolean,
    downloadProgress: OfflineDownloadProgress?,
    onPlayAudio: (() -> Unit)?,
    onDownloadOffline: (() -> Unit)?,
    onCancelDownloadOffline: (() -> Unit)?,
    onToggleArchive: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val showInlinePlay =
        entry.isPlayableAudio && entry.contentType != ContentType.AUDIO && onPlayAudio != null
    val showAudioDownload =
        entry.isPlayableAudio && !entry.isCachedOffline && onDownloadOffline != null
    if (!showInlinePlay && !showAudioDownload && !showArchiveButton) return

    val cleanTitle = remember(displayTitle) { stripInlineMathDelimiters(displayTitle) }
    val dismissDescription =
        if (entry.isDismissed) "Mark $cleanTitle new" else "Dismiss $cleanTitle"

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        if (showInlinePlay) {
            EntryInlinePlayActionButton(
                entry = entry,
                cleanTitle = cleanTitle,
                isPlayingAudio = isPlayingAudio,
                onPlayAudio = onPlayAudio,
            )
        }
        if (showAudioDownload) {
            EntryDownloadActionButton(
                entry = entry,
                cleanTitle = cleanTitle,
                isDownloadingOffline = isDownloadingOffline,
                downloadProgress = downloadProgress,
                onDownloadOffline = onDownloadOffline,
                onCancelDownloadOffline = onCancelDownloadOffline,
            )
        }
        if (showArchiveButton) {
            RocheIconActionButton(
                contentDescription = dismissDescription,
                onClick = onToggleArchive,
                outlined = false,
                modifier = Modifier.testTag("archive_btn_${entry.id}"),
            ) {
                DismissIcon(
                    tint = colors.textMuted,
                    isDismissed = entry.isDismissed,
                    size = 16.dp,
                )
            }
        }
    }
}

@Composable
private fun EntryInlinePlayActionButton(
    entry: InboxEntry,
    cleanTitle: String,
    isPlayingAudio: Boolean,
    onPlayAudio: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val playingFlag = LocalIsAudioActuallyPlaying.current ?: true
    val showPause = isPlayingAudio && playingFlag
    RocheIconActionButton(
        contentDescription = if (showPause) "Pause $cleanTitle" else "Play $cleanTitle",
        onClick = onPlayAudio,
        outlined = false,
        modifier = Modifier.testTag("play_audio_btn_${entry.id}"),
    ) {
        PlayPauseIcon(isPlaying = showPause, tint = colors.accentBlue, size = 15.dp)
    }
}

internal val LocalIsAudioActuallyPlaying = compositionLocalOf<Boolean?> { null }

@Composable
private fun EntryDownloadActionButton(
    entry: InboxEntry,
    cleanTitle: String,
    isDownloadingOffline: Boolean,
    downloadProgress: OfflineDownloadProgress?,
    onDownloadOffline: () -> Unit,
    onCancelDownloadOffline: (() -> Unit)?,
) {
    if (isDownloadingOffline) {
        EntryDownloadingProgressButton(
            entryId = entry.id,
            cleanTitle = cleanTitle,
            downloadProgress = downloadProgress,
            onCancelDownloadOffline = onCancelDownloadOffline,
        )
    } else {
        val colors = LocalRocheColors.current
        RocheIconActionButton(
            contentDescription = "Download $cleanTitle",
            onClick = onDownloadOffline,
            outlined = false,
            modifier = Modifier.testTag("download_btn_${entry.id}"),
        ) {
            DownloadTrayIcon(tint = colors.accentBlue, size = 16.dp)
        }
    }
}

@Composable
private fun EntryDownloadingProgressButton(
    entryId: String,
    cleanTitle: String,
    downloadProgress: OfflineDownloadProgress?,
    onCancelDownloadOffline: (() -> Unit)?,
) {
    val colors = LocalRocheColors.current
    val statusText = formatOfflineDownloadStatusLabel(downloadProgress)
    val badgeText = resolveEntryDownloadBadgeText(downloadProgress)
    val clickModifier =
        if (onCancelDownloadOffline != null) {
            Modifier.clickable(
                role = Role.Button,
                onClickLabel = "Cancel download",
                onClick = onCancelDownloadOffline,
            )
        } else {
            Modifier
        }
    val accessibilityLabel =
        if (onCancelDownloadOffline != null) {
            "Cancel download of $cleanTitle, $statusText"
        } else {
            "$statusText $cleanTitle"
        }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier =
            Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .clip(RocheShapes.Small)
                .then(clickModifier)
                .semantics { contentDescription = accessibilityLabel }
                .padding(horizontal = 4.dp, vertical = 2.dp)
                .testTag("download_spinner_$entryId"),
    ) {
        Box(contentAlignment = Alignment.Center) {
            OfflineDownloadRingIndicator(
                progress = downloadProgress,
                size = 22.dp,
                strokeWidth = 2.dp,
            )
            if (onCancelDownloadOffline != null) {
                Box(
                    modifier =
                        Modifier.size(7.dp)
                            .clip(RoundedCornerShape(1.5.dp))
                            .background(colors.accentBlue)
                )
            }
        }
        if (badgeText != null) {
            Text(
                text = badgeText,
                color = colors.accentBlue,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                lineHeight = 12.sp,
                maxLines = 1,
                modifier = Modifier.padding(top = 2.dp).clearAndSetSemantics {},
            )
        }
    }
}

private fun resolveEntryDownloadBadgeText(progress: OfflineDownloadProgress?): String? {
    val active = progress?.takeIf { it.bytesDownloaded > 0L } ?: return null
    return active.percent?.let { "$it%" } ?: formatHumanByteSize(active.bytesDownloaded)
}

@Composable
private fun InboxEntryTextColumn(
    entry: InboxEntry,
    displayTitle: String,
    feedAffinity: FeedAffinity,
    ultraDense: Boolean,
    showCompactStarDot: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val snippet =
        remember(entry.summary, ultraDense) {
            if (ultraDense) "" else extractInboxSnippet(entry.summary.orEmpty())
        }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        InboxEntryHeadlineRow(
            entry = entry,
            displayTitle = displayTitle,
            feedAffinity = feedAffinity,
            ultraDense = ultraDense,
        )
        val (trailingBadge, trailingBadgeColor) = resolveInboxTrailingBadge(entry, colors)
        EntrySourceMetadataRow(
            entry = entry,
            feedTitleColorOverride = resolveAffinityFeedLabelColor(colors, feedAffinity.tier),
            feedTitleFontWeightOverride = resolveAffinityFeedLabelWeight(feedAffinity.tier),
            trailingMetaText = buildInboxEntryMetaText(entry),
            trailingMetaFontSize = 11.sp,
            trailingBadge = trailingBadge,
            trailingBadgeColor = trailingBadgeColor,
            showOfflineIndicator = true,
            showStarDot = showCompactStarDot && entry.isFavorite,
        )
        if (snippet.isNotBlank()) {
            Text(
                text = remember(snippet) { formatInlineMathAnnotated(snippet) },
                color = colors.textMuted,
                fontSize = 12.5.sp,
                lineHeight = 17.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (entry.contentType == ContentType.AUDIO) {
            entry.formattedListeningHistoryLabel?.let { historyLabel ->
                Text(
                    text = historyLabel,
                    color = colors.accentVerdigris,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("listening_history_badge_${entry.id}"),
                )
            }
        }
    }
}

private fun resolveInboxTrailingBadge(
    entry: InboxEntry,
    colors: com.grayvines.roche.ui.theme.RocheColors,
): Pair<String?, Color> =
    when {
        entry.isFinished -> "✓ Finished" to colors.accentVerdigris
        entry.isDismissed -> "✕ Dismissed" to colors.textMuted
        entry.isUpdatedRebroadcast -> "Updated rebroadcast" to colors.accentBlue
        entry.isRebroadcast -> "Rebroadcast" to colors.textSecondary
        entry.hasDualAudioVideoFormat -> "Audio + Video" to colors.accentBlue
        entry.linkedCount > 0 -> "Linked (${entry.linkedCount + 1})" to colors.textSecondary
        entry.contentType != ContentType.AUDIO && entry.isPlayableAudio ->
            "AUDIO" to colors.accentBlue
        else -> null to colors.accentBlue
    }

@Composable
private fun InboxEntryHeadlineRow(
    entry: InboxEntry,
    displayTitle: String,
    feedAffinity: FeedAffinity,
    ultraDense: Boolean,
) {
    val colors = LocalRocheColors.current
    val headlineFamily = currentHeadlineFontFamily()
    val titleColor =
        when {
            entry.isNew -> colors.textPrimary
            entry.isDismissed -> colors.textMuted
            else -> colors.textSecondary
        }
    val (titleSize, titleLineHeight, maxTitleLines) =
        if (ultraDense) Triple(14.sp, 19.sp, 1) else Triple(15.sp, 20.sp, 2)

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (entry.isNew) {
            Box(
                modifier =
                    Modifier.size(6.dp)
                        .clip(CircleShape)
                        .background(resolveAffinityUnreadDotColor(colors, feedAffinity.tier))
                        .testTag("unread_dot_${entry.id}")
            )
        }
        Text(
            text = remember(displayTitle) { formatInlineMathAnnotated(displayTitle) },
            color = titleColor,
            fontFamily = headlineFamily,
            fontSize = titleSize,
            lineHeight = titleLineHeight,
            fontWeight = if (entry.isNew) FontWeight.Medium else FontWeight.Normal,
            maxLines = maxTitleLines,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

internal val COMPACT_ROW_BREAKPOINT = 480.dp
private const val PLAYING_ROW_BG_ALPHA = 0.12f
private const val QUEUED_ROW_BG_ALPHA = 0.11f
private const val DAYS_IN_WEEK = 7L

internal fun buildInboxEntryMetaText(entry: InboxEntry): String {
    val durationSuffix =
        entry.duration
            ?.trim()
            ?.takeIf { entry.isVideo && it.isNotEmpty() }
            ?.let { " · $it" }
            .orEmpty()
    val progressSuffix = resolveEntryProgressSuffix(entry)
    return "· ${entry.formattedPublishedLabel}$durationSuffix$progressSuffix"
}

private fun resolveEntryProgressSuffix(entry: InboxEntry): String {
    val showsAudioHistoryLabel =
        entry.contentType == ContentType.AUDIO && entry.formattedListeningHistoryLabel != null
    if (showsAudioHistoryLabel || !entry.isInProgress) return ""
    val verb =
        when {
            entry.isPlayableAudio -> "played"
            entry.isVideo -> "watched"
            else -> "read"
        }
    return " · ${entry.formattedProgressPct}% $verb"
}
