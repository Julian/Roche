package com.grayvines.roche.ui.queue

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImagePainter
import com.grayvines.roche.core.formatDurationSecondsLabel
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.parseMetadataJsonObject
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.catalog.WantQueueSort
import com.grayvines.roche.model.CoverAspectBucket
import com.grayvines.roche.model.DisplayViewMode
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ViewModeChange
import com.grayvines.roche.model.ViewModeConfig
import com.grayvines.roche.model.ViewModeOverride
import com.grayvines.roche.model.aspectBucketForKind
import com.grayvines.roche.model.defaultWantQueueViewConfig as modelDefaultWantQueueViewConfig
import com.grayvines.roche.model.resolveCatalogAspectBucket
import com.grayvines.roche.model.resolveViewModeConfig
import com.grayvines.roche.model.resolveWantQueueDominantKind
import com.grayvines.roche.model.wantQueueViewScopeKey
import com.grayvines.roche.ui.components.ArchivalTypographicSleeve
import com.grayvines.roche.ui.components.CoverArtworkFrame
import com.grayvines.roche.ui.components.CoverDurationBadge
import com.grayvines.roche.ui.components.CoverProgressHairline
import com.grayvines.roche.ui.components.CoverStatusDot
import com.grayvines.roche.ui.components.GALLERY_TILE_SHAPE
import com.grayvines.roche.ui.components.GridMonogramArtworkFallback
import com.grayvines.roche.ui.components.LocalGridTileMetrics
import com.grayvines.roche.ui.components.PORTRAIT_FOCAL_ALIGNMENT
import com.grayvines.roche.ui.components.RocheCoverLazyGrid
import com.grayvines.roche.ui.components.RocheMetaPill
import com.grayvines.roche.ui.components.STACKED_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.ViewModeMenuButton
import com.grayvines.roche.ui.components.buildCatalogSleeveKicker
import com.grayvines.roche.ui.components.coverTileInteraction
import com.grayvines.roche.ui.components.lazyGroupedCardRow
import com.grayvines.roche.ui.components.rememberBookplateCaptionTypography
import com.grayvines.roche.ui.components.rememberGridCoverPainter
import com.grayvines.roche.ui.components.resolveCatalogBookplateArtworkStyle
import com.grayvines.roche.ui.components.resolveVideoOpenCallback
import com.grayvines.roche.ui.components.usesPortraitFocalAlignment
import com.grayvines.roche.ui.home.InProgressRowDispatcher
import com.grayvines.roche.ui.inbox.resolveInboxCoverThumbnailUrls
import com.grayvines.roche.ui.shell.InProgressItem
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.QueueUiState
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

private val WANT_GALLERY_FIRST_TOP_PADDING = 9.5.dp
private val WANT_GALLERY_SECTION_BOTTOM_PADDING = 12.dp
private val WANT_GALLERY_CHROME_BOTTOM_PADDING = 6.dp
private val WANT_PROGRESS_SCRIM = Color(0xD91E3A5F)

internal data class WantQueueViewPresentation(
    val scopeKey: String,
    val dominantKind: EntryKind?,
    val aspectBucket: CoverAspectBucket,
    val defaultConfig: ViewModeConfig,
    val config: ViewModeConfig,
    val savedOverride: ViewModeOverride?,
) {
    val viewMode: DisplayViewMode
        get() = config.mode

    val showLabels: Boolean
        get() = config.showLabels

    val hasOverride: Boolean
        get() = savedOverride != null
}

internal data class WantQueueGridParams(
    val state: QueueUiState,
    val queues: List<CatalogListSummary>,
    val activeQueue: CatalogListSummary,
    val presentation: WantQueueViewPresentation,
    val viewModeMenuExpanded: Boolean,
    val pickerScrollState: ScrollState,
    val totalLoadedCount: Int,
    val visibleEntries: List<RankedCatalogEntry>,
    val kindCounts: List<Pair<EntryKind, Int>>,
    val selectedKind: EntryKind?,
    val selectedSort: WantQueueSort,
    val filterQuery: String,
    val isLoadingQueue: Boolean,
    val inProgressBadges: Map<String, String>,
    val activeAudioEntryId: String?,
    val isAudioPlaying: Boolean,
    val onSelectKind: (EntryKind?) -> Unit,
    val onClearFilters: () -> Unit,
    val onViewModeMenuExpandedChange: (Boolean) -> Unit,
    val onSelectViewMode: (ViewModeChange) -> Unit,
    val onAction: (MainAction) -> Unit,
    val onOpenExternalUrl: (String) -> Unit,
)

internal fun defaultWantQueueViewConfig(
    queue: CatalogListSummary?,
    kindCounts: List<Pair<EntryKind, Int>>,
    artworkCoverage: Float,
): ViewModeConfig {
    if (queue == null) return ViewModeConfig(mode = DisplayViewMode.LIST, showLabels = true)
    return modelDefaultWantQueueViewConfig(
        collectionId = queue.collectionId,
        slug = queue.slug,
        title = queue.title,
        isDynamic = queue.isDynamic,
        kindCounts = kindCounts,
        artworkCoverage = artworkCoverage,
        singleRuleKind = queue.singleRuleKind,
    )
}

internal fun resolveWantQueueViewPresentation(
    queue: CatalogListSummary?,
    kindCounts: List<Pair<EntryKind, Int>>,
    unfilteredArtworkCoverage: Float,
    overrides: Map<String, ViewModeOverride>,
    selectedKind: EntryKind? = null,
): WantQueueViewPresentation? {
    if (queue == null) return null
    val scopeKey = wantQueueViewScopeKey(queue.collectionId)
    val dominantKind =
        resolveWantQueueDominantKind(
            collectionId = queue.collectionId,
            slug = queue.slug,
            title = queue.title,
            isDynamic = queue.isDynamic,
            kindCounts = kindCounts,
            singleRuleKind = queue.singleRuleKind,
        )
    val framingDominantKind = selectedKind ?: dominantKind
    val aspectBucket =
        if (selectedKind != null) {
            aspectBucketForKind(selectedKind)
        } else {
            resolveCatalogAspectBucket(kindCounts, dominantKind)
        }
    val defaultConfig = defaultWantQueueViewConfig(queue, kindCounts, unfilteredArtworkCoverage)
    val savedOverride = overrides[scopeKey]
    return WantQueueViewPresentation(
        scopeKey = scopeKey,
        dominantKind = framingDominantKind,
        aspectBucket = aspectBucket,
        defaultConfig = defaultConfig,
        config = resolveViewModeConfig(defaultConfig, savedOverride),
        savedOverride = savedOverride,
    )
}

internal fun resolveWantQueueTileDuration(
    entry: CatalogEntryItem,
    matchedEntry: InboxEntry?,
): String? {
    val inboxDuration =
        matchedEntry
            ?.takeIf { it.isVideo || it.isPlayableAudio }
            ?.duration
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    return when {
        inboxDuration != null -> inboxDuration
        entry.kind == EntryKind.VIDEO || entry.kind == EntryKind.PODCAST_EPISODE ->
            extractMetadataDuration(entry.metadataJson)
        else -> null
    }
}

private fun extractMetadataDuration(metadataJson: String): String? {
    val meta = parseMetadataJsonObject(metadataJson) ?: return null
    val rawStr =
        (meta["duration"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    return if (rawStr != null) {
        rawStr.toLongOrNull()?.let(::formatDurationSecondsLabel) ?: rawStr
    } else {
        val secs =
            (meta["duration_secs"] as? JsonPrimitive)?.longOrNull
                ?: (meta["duration_seconds"] as? JsonPrimitive)?.longOrNull
        secs?.let(::formatDurationSecondsLabel)
    }
}

internal fun buildWantQueueTileContentDescription(
    item: RankedCatalogEntry,
    showRankNumber: Boolean,
    inProgressBadge: String? = null,
    duration: String? = null,
): String = buildList {
    if (showRankNumber) add("#${item.rank}")
    val cleanTitle = stripInlineMathDelimiters(item.entry.title)
    if (cleanTitle.isNotEmpty()) add(cleanTitle)
    val cleanCreators =
        item.entry.creators.map(::stripInlineMathDelimiters).filter { it.isNotEmpty() }
    if (cleanCreators.isNotEmpty()) {
        add(cleanCreators.joinToString(", "))
    } else {
        add(item.entry.kind.displayLabel)
    }
    item.entry.releaseYear?.takeIf { it > 0 }?.let { add(it.toString()) }
    if (!inProgressBadge.isNullOrBlank()) add("In progress $inProgressBadge")
    if (!duration.isNullOrBlank()) add(duration.trim())
}
    .joinToString(", ")

@Composable
internal fun WantQueueViewModeButton(
    presentation: WantQueueViewPresentation,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onSelectViewMode: (ViewModeChange) -> Unit,
) {
    ViewModeMenuButton(
        config = presentation.config,
        defaultConfig = presentation.defaultConfig,
        aspectBucket = presentation.aspectBucket,
        onViewModeChange = onSelectViewMode,
        testTagPrefix = "queue_view_mode",
        expandedOverride = expanded,
        onExpandedOverrideChange = onExpandedChange,
    )
}

@Composable
internal fun UnifiedQueueCoverGrid(
    params: WantQueueGridParams,
    gridState: LazyGridState,
) {
    val audioUpNext = params.state.queueEntries
    var showClearDialog by rememberSaveable { mutableStateOf(false) }
    if (showClearDialog && audioUpNext.isNotEmpty()) {
        AudioUpNextClearConfirmDialog(
            episodeCount = audioUpNext.size,
            onDismiss = { showClearDialog = false },
            onConfirm = {
                showClearDialog = false
                params.onAction(MainAction.ClearAudioQueue)
            },
        )
    }
    val isCoverWall = params.presentation.config.isCoverWall
    RocheCoverLazyGrid(
        config = params.presentation.config,
        aspectBucket = params.presentation.aspectBucket,
        gridState = gridState,
        bottomPadding = STACKED_FAB_LIST_BOTTOM_PADDING,
        testTag = if (isCoverWall) "want_queue_gallery_grid" else "want_queue_cover_grid",
    ) {
        wantQueueGridSections(
            params = params,
            onRequestClearAudio = { showClearDialog = true },
        )
    }
}

private fun LazyGridScope.wantQueueGridSections(
    params: WantQueueGridParams,
    onRequestClearAudio: () -> Unit,
) {
    val isCoverWall = params.presentation.config.isCoverWall
    val hasAudio = params.state.queueEntries.isNotEmpty()
    val hasInProgress = params.state.inProgressItems.isNotEmpty()
    if (hasAudio) {
        wantQueueAudioGridItem(params, isCoverWall, onRequestClearAudio)
    }
    if (hasInProgress) {
        wantQueueInProgressGridItem(params, isCoverWall, isFirst = !hasAudio)
    }
    val chromeTop =
        if (isCoverWall && !hasAudio && !hasInProgress) WANT_GALLERY_FIRST_TOP_PADDING else 0.dp
    item(
        key = "queue_grid_want_chrome_${params.activeQueue.collectionId}",
        span = { GridItemSpan(maxLineSpan) },
    ) {
        WantQueueGridChromeBlock(
            params = params,
            horizontalPadding = LocalGridTileMetrics.current.fullWidthChromeExtraPadding,
            topPadding = chromeTop,
            extraBottomPadding = if (isCoverWall) WANT_GALLERY_CHROME_BOTTOM_PADDING else 0.dp,
        )
    }
    wantQueueGridBodyItems(params = params)
}

private fun LazyGridScope.wantQueueAudioGridItem(
    params: WantQueueGridParams,
    isGallery: Boolean,
    onRequestClear: () -> Unit,
) {
    item(key = "queue_grid_audio_up_next", span = { GridItemSpan(maxLineSpan) }) {
        AudioUpNextGridSectionCard(
            entries = params.state.queueEntries,
            activeAudioEntryId = params.activeAudioEntryId,
            isAudioPlaying = params.isAudioPlaying,
            horizontalPadding = LocalGridTileMetrics.current.fullWidthChromeExtraPadding,
            topPadding = if (isGallery) WANT_GALLERY_FIRST_TOP_PADDING else 0.dp,
            extraBottomPadding = if (isGallery) WANT_GALLERY_SECTION_BOTTOM_PADDING else 0.dp,
            onAction = params.onAction,
            onRequestClear = onRequestClear,
        )
    }
}

private fun LazyGridScope.wantQueueInProgressGridItem(
    params: WantQueueGridParams,
    isGallery: Boolean,
    isFirst: Boolean,
) {
    item(key = "queue_grid_in_progress", span = { GridItemSpan(maxLineSpan) }) {
        InProgressGridSectionCard(
            inProgress = params.state.inProgressItems,
            state = params.state,
            activeAudioEntryId = params.activeAudioEntryId,
            horizontalPadding = LocalGridTileMetrics.current.fullWidthChromeExtraPadding,
            topPadding = if (isGallery && isFirst) WANT_GALLERY_FIRST_TOP_PADDING else 0.dp,
            extraBottomPadding = if (isGallery) WANT_GALLERY_SECTION_BOTTOM_PADDING else 0.dp,
            onAction = params.onAction,
            onOpenExternalUrl = params.onOpenExternalUrl,
        )
    }
}

private fun LazyGridScope.wantQueueGridBodyItems(params: WantQueueGridParams) {
    when {
        params.totalLoadedCount == 0 ->
            if (!params.isLoadingQueue) {
                item(
                    key = "want_grid_empty_${params.activeQueue.collectionId}",
                    span = { GridItemSpan(maxLineSpan) },
                ) {
                    val chromeHorizontalPad =
                        LocalGridTileMetrics.current.fullWidthChromeExtraPadding
                    Box(modifier = Modifier.padding(horizontal = chromeHorizontalPad)) {
                        WantQueueEmptySection(params.activeQueue, params.onAction)
                    }
                }
            }
        params.visibleEntries.isEmpty() ->
            item(
                key = "want_grid_filtered_empty_${params.activeQueue.collectionId}",
                span = { GridItemSpan(maxLineSpan) },
            ) {
                val chromeHorizontalPad = LocalGridTileMetrics.current.fullWidthChromeExtraPadding
                Box(modifier = Modifier.padding(horizontal = chromeHorizontalPad)) {
                    WantQueueFilteredEmptySection(
                        filterQuery = params.filterQuery,
                        selectedKind = params.selectedKind,
                        onClearFilters = params.onClearFilters,
                    )
                }
            }
        else ->
            items(
                items = params.visibleEntries,
                key = { item -> "${params.activeQueue.collectionId}_${item.entry.id}" },
            ) { item ->
                WantQueueCoverTileHost(item = item, params = params)
            }
    }
}

@Composable
private fun AudioUpNextGridSectionCard(
    entries: List<InboxEntry>,
    activeAudioEntryId: String?,
    isAudioPlaying: Boolean,
    horizontalPadding: Dp,
    topPadding: Dp,
    extraBottomPadding: Dp,
    onAction: (MainAction) -> Unit,
    onRequestClear: () -> Unit,
) {
    val currentIds = remember(entries) { entries.map { it.id } }
    val remainingLabel = remember(entries) { formatQueueRemainingLabel(entries) }
    val playTargetId =
        activeAudioEntryId?.takeIf { id -> entries.any { it.id == id } } ?: entries.first().id
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .padding(
                    start = horizontalPadding,
                    end = horizontalPadding,
                    top = topPadding,
                    bottom = extraBottomPadding,
                )
    ) {
        AudioUpNextSectionHeader(
            count = entries.size,
            remainingLabel = remainingLabel,
            onPlay = { onAction(MainAction.PlayAudioEntry(playTargetId, openFullscreen = true)) },
            onRequestClear = onRequestClear,
        )
        Spacer(modifier = Modifier.height(8.dp))
        entries.forEachIndexed { idx, entry ->
            key(entry.id) {
                AudioUpNextGridRow(
                    index = idx,
                    lastIndex = entries.lastIndex,
                    entry = entry,
                    currentIds = currentIds,
                    isActive = entry.id == activeAudioEntryId,
                    isAudioPlaying = isAudioPlaying,
                    onAction = onAction,
                )
            }
        }
    }
}

@Composable
private fun AudioUpNextGridRow(
    index: Int,
    lastIndex: Int,
    entry: InboxEntry,
    currentIds: List<String>,
    isActive: Boolean,
    isAudioPlaying: Boolean,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .lazyGroupedCardRow(
                    isFirst = index == 0,
                    isLast = index == lastIndex,
                    surfaceColor = colors.surface,
                    borderColor = colors.border,
                )
    ) {
        if (index > 0) HorizontalDivider(color = colors.border, thickness = 1.dp)
        AudioUpNextEpisodeRow(
            position = index + 1,
            entry = entry,
            isActive = isActive,
            isAudioPlaying = isAudioPlaying,
            canReorder = currentIds.size > 1,
            canMoveUp = index > 0,
            canMoveDown = index < lastIndex,
            isDragging = false,
            dragState = null,
            rowTestTag = "queue_audio_up_next_row_${entry.id}",
            moreTestTag = "queue_audio_up_next_more_${entry.id}",
            onPlay = { onAction(MainAction.PlayAudioEntry(entry.id, openFullscreen = true)) },
            onMoveToTop = { onAction(MainAction.MoveQueueItemToTop(entry.id)) },
            onMoveToEnd = { onAction(MainAction.MoveQueueItemToEnd(entry.id)) },
            onMoveUp = {
                onAction(MainAction.ReorderQueue(moveItemInList(currentIds, index, index - 1)))
            },
            onMoveDown = {
                onAction(MainAction.ReorderQueue(moveItemInList(currentIds, index, index + 1)))
            },
            onRemove = { onAction(MainAction.RemoveFromQueue(entry.id)) },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun InProgressGridSectionCard(
    inProgress: List<InProgressItem>,
    state: QueueUiState,
    activeAudioEntryId: String?,
    horizontalPadding: Dp,
    topPadding: Dp,
    extraBottomPadding: Dp,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .padding(
                    start = horizontalPadding,
                    end = horizontalPadding,
                    top = topPadding,
                    bottom = extraBottomPadding,
                )
    ) {
        InProgressSectionHeader(count = inProgress.size)
        Spacer(modifier = Modifier.height(8.dp))
        inProgress.forEachIndexed { idx, item ->
            key(item.entryId) {
                Column(
                    modifier =
                        Modifier.fillMaxWidth()
                            .lazyGroupedCardRow(
                                isFirst = idx == 0,
                                isLast = idx == inProgress.lastIndex,
                                surfaceColor = colors.surface,
                                borderColor = colors.border,
                            )
                ) {
                    if (idx > 0) HorizontalDivider(color = colors.border, thickness = 1.dp)
                    InProgressRowDispatcher(
                        item = item,
                        readableIds = state.readableEntryIds,
                        activeAudioEntryId = activeAudioEntryId,
                        onAction = onAction,
                        onOpenExternalUrl = onOpenExternalUrl,
                        testTagPrefix = "queue_in_progress",
                        entryById = state.entryById,
                        subscribedFeedIds = state.subscribedFeedIds,
                    )
                }
            }
        }
    }
}

@Composable
private fun WantQueueGridChromeBlock(
    params: WantQueueGridParams,
    horizontalPadding: Dp,
    topPadding: Dp,
    extraBottomPadding: Dp,
) {
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .padding(
                    start = horizontalPadding,
                    end = horizontalPadding,
                    top = topPadding,
                    bottom = extraBottomPadding,
                )
    ) {
        if (params.queues.size > 1) {
            WantQueuePickerRow(
                queues = params.queues,
                activeCollectionId = params.activeQueue.collectionId,
                viewPresentation = params.presentation,
                viewModeMenuExpanded = params.viewModeMenuExpanded,
                scrollState = params.pickerScrollState,
                onSelect = { params.onAction(MainAction.SelectWantCollection(it)) },
                onViewModeMenuExpandedChange = params.onViewModeMenuExpandedChange,
                onSelectViewMode = params.onSelectViewMode,
            )
            Spacer(modifier = Modifier.height(10.dp))
        }
        WantQueueSectionHeader(
            queue = params.activeQueue,
            hasEntries = params.totalLoadedCount > 0,
            prioritizeCollectionId =
                resolvePrioritizeCollectionId(
                    params.activeQueue,
                    params.totalLoadedCount,
                    params.isLoadingQueue,
                ),
            viewPresentation = params.presentation,
            viewModeMenuExpanded = params.viewModeMenuExpanded,
            showViewModeButton = params.queues.size <= 1,
            onAction = params.onAction,
            onViewModeMenuExpandedChange = params.onViewModeMenuExpandedChange,
            onSelectViewMode = params.onSelectViewMode,
        )
        if (params.kindCounts.size >= MIN_KIND_FILTER_TABS) {
            Spacer(modifier = Modifier.height(8.dp))
            WantQueueKindFilterStrip(
                totalCount = params.totalLoadedCount,
                kindCounts = params.kindCounts,
                selectedKind = params.selectedKind,
                onSelectKind = params.onSelectKind,
            )
        }
    }
}

private data class WantTileSpec(
    val item: RankedCatalogEntry,
    val matchedEntry: InboxEntry?,
    val showRankNumber: Boolean,
    val inProgressBadge: String?,
    val duration: String?,
    val progressFraction: Float?,
)

private fun resolveWantTileThumbnailUrls(
    entry: CatalogEntryItem,
    matchedEntry: InboxEntry?,
): Pair<String?, String?> {
    val inboxUrls = matchedEntry?.let(::resolveInboxCoverThumbnailUrls)
    val inboxPrimary = inboxUrls?.first
    val inboxFallback = inboxUrls?.second
    val catalogThumb = entry.thumbnailUrl?.trim()?.takeIf { it.isNotEmpty() }
    val primary = catalogThumb ?: inboxPrimary
    val fallback =
        if (primary == inboxPrimary) {
            inboxFallback
        } else {
            inboxPrimary ?: inboxFallback
        }
    return primary to fallback
}

@Composable
private fun rememberWantTileCoverPainter(
    entry: CatalogEntryItem,
    matchedEntry: InboxEntry?,
    contentScale: ContentScale,
): AsyncImagePainter? {
    val (primaryThumb, fallbackThumb) =
        remember(entry.thumbnailUrl, matchedEntry) {
            resolveWantTileThumbnailUrls(entry, matchedEntry)
        }
    return rememberGridCoverPainter(
        serverMediaId = matchedEntry?.thumbnailMediaId,
        thumbnailUrl = primaryThumb,
        fallbackThumbnailUrl = fallbackThumb,
        offlineItemId = matchedEntry?.id,
        contentScale = contentScale,
    )
}

@Composable
private fun WantQueueCoverTileHost(item: RankedCatalogEntry, params: WantQueueGridParams) {
    val matchedEntry = params.state.entryById[item.entry.id]
    val duration =
        remember(item.entry, matchedEntry) {
            resolveWantQueueTileDuration(item.entry, matchedEntry)
        }
    val onOpenVideo = resolveVideoOpenCallback(params.onOpenExternalUrl)
    val onOpenContextSheet = {
        openWantQueueContextSheet(
            item = item,
            activeQueue = params.activeQueue,
            totalLoadedCount = params.totalLoadedCount,
            readableIds = params.state.readableEntryIds,
            onAction = params.onAction,
        )
    }
    val onOpen =
        resolveWantQueueRowOpenAction(
            item = item,
            readableIds = params.state.readableEntryIds,
            subscribedFeedIds = params.state.subscribedFeedIds,
            duration = duration,
            readProgress = matchedEntry?.readProgress ?: 0.0,
            onAction = params.onAction,
            onOpenExternalUrl = params.onOpenExternalUrl,
            onOpenVideo = onOpenVideo,
        ) ?: onOpenContextSheet
    val spec =
        WantTileSpec(
            item = item,
            matchedEntry = matchedEntry,
            showRankNumber = shouldShowWantQueueRankNumber(params.selectedSort),
            inProgressBadge = params.inProgressBadges[item.entry.id],
            duration = duration,
            progressFraction = matchedEntry?.takeIf { it.isInProgress }?.readProgress?.toFloat(),
        )
    if (params.presentation.config.isCoverWall) {
        WantQueueGalleryTile(
            spec = spec,
            aspectRatio = params.presentation.aspectBucket.ratio,
            onClick = onOpen,
            onLongClick = onOpenContextSheet,
        )
    } else {
        WantQueueBookplateTile(
            spec = spec,
            presentation = params.presentation,
            onClick = onOpen,
            onLongClick = onOpenContextSheet,
        )
    }
}

@Composable
private fun WantQueueBookplateTile(
    spec: WantTileSpec,
    presentation: WantQueueViewPresentation,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val entry = spec.item.entry
    val style =
        resolveCatalogBookplateArtworkStyle(
            kind = entry.kind,
            dominantKind = presentation.dominantKind,
            aspectBucket = presentation.aspectBucket,
        )
    val painter = rememberWantTileCoverPainter(entry, spec.matchedEntry, style.contentScale)
    val accessibilityLabel =
        remember(spec) {
            buildWantQueueTileContentDescription(
                item = spec.item,
                showRankNumber = spec.showRankNumber,
                inProgressBadge = spec.inProgressBadge,
                duration = spec.duration,
            )
        }
    Column(
        horizontalAlignment =
            if (style.isCircularArtist) Alignment.CenterHorizontally else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(5.dp),
        modifier =
            Modifier.fillMaxWidth()
                .clip(RocheShapes.Card)
                .coverTileInteraction(
                    testTag = "want_tile_${entry.id}",
                    accessibilityLabel = accessibilityLabel,
                    onClick = onClick,
                    onLongClick = onLongClick,
                ),
    ) {
        CoverArtworkFrame(
            aspectRatio = presentation.aspectBucket.ratio,
            painter = painter,
            shape = if (style.isCircularArtist) CircleShape else RocheShapes.Card,
            contentScale = style.contentScale,
            alignment = style.alignment,
            fallbackContent = { GridMonogramArtworkFallback(entry.title, kind = entry.kind) },
            overlayContent = {
                WantQueueCoverOverlays(
                    rankBadge = null,
                    inProgressBadge = null,
                    duration = spec.duration,
                    progressFraction = spec.progressFraction,
                )
            },
        )
        WantQueueBookplateCaptionBlock(spec = spec, centered = style.isCircularArtist)
    }
}

@Composable
private fun WantQueueBookplateCaptionBlock(spec: WantTileSpec, centered: Boolean) {
    val colors = LocalRocheColors.current
    val captionType = rememberBookplateCaptionTypography()
    val formattedTitle =
        remember(spec.item.entry.title) { formatInlineMathAnnotated(spec.item.entry.title) }
    Column(
        horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
    ) {
        Text(
            text = formattedTitle,
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = captionType.titleFontSize,
            lineHeight = captionType.titleLineHeight,
            fontWeight = FontWeight.Normal,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = if (centered) TextAlign.Center else TextAlign.Start,
            modifier = Modifier.fillMaxWidth(),
        )
        WantQueueBookplateMetaRow(
            spec = spec,
            centered = centered,
            metaFontSize = captionType.metaFontSize,
            isMicroWidth = captionType.isMicroWidth,
        )
    }
}

@Composable
private fun WantQueueBookplateMetaRow(
    spec: WantTileSpec,
    centered: Boolean,
    metaFontSize: TextUnit,
    isMicroWidth: Boolean,
) {
    val colors = LocalRocheColors.current
    val subtitle = spec.item.entry.subtitleLine.ifBlank { spec.item.entry.kind.displayLabel }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement =
            if (centered) {
                Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally)
            } else {
                Arrangement.spacedBy(5.dp, Alignment.Start)
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (spec.showRankNumber && !isMicroWidth) {
            Text(
                text = "#${spec.item.rank}",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = metaFontSize,
                maxLines = 1,
                softWrap = false,
            )
        }
        if (spec.inProgressBadge != null && !isMicroWidth) {
            RocheMetaPill(text = spec.inProgressBadge, textColor = colors.accentBlue)
        }
        Text(
            text = subtitle,
            color = colors.textMuted,
            fontSize = metaFontSize,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
    }
}

@Composable
private fun WantQueueGalleryTile(
    spec: WantTileSpec,
    aspectRatio: Float,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val entry = spec.item.entry
    val alignment =
        if (usesPortraitFocalAlignment(entry.kind)) PORTRAIT_FOCAL_ALIGNMENT else Alignment.Center
    val painter = rememberWantTileCoverPainter(entry, spec.matchedEntry, ContentScale.Crop)
    val accessibilityLabel =
        remember(spec) {
            buildWantQueueTileContentDescription(
                item = spec.item,
                showRankNumber = spec.showRankNumber,
                inProgressBadge = spec.inProgressBadge,
                duration = spec.duration,
            )
        }
    val sleeveKicker =
        remember(entry.kind, entry.releaseYear) {
            buildCatalogSleeveKicker(entry.kind, entry.releaseYear)
        }
    val topClearance = if (spec.showRankNumber || spec.inProgressBadge != null) 26.dp else 8.dp
    val bottomClearance =
        if (spec.duration != null || spec.progressFraction != null) 28.dp else 8.dp
    CoverArtworkFrame(
        aspectRatio = aspectRatio,
        painter = painter,
        shape = GALLERY_TILE_SHAPE,
        contentScale = ContentScale.Crop,
        alignment = alignment,
        showBorderWhenLoaded = false,
        showBorderWhenFallback = true,
        modifier =
            Modifier.coverTileInteraction(
                testTag = "want_tile_${entry.id}",
                accessibilityLabel = accessibilityLabel,
                onClick = onClick,
                onLongClick = onLongClick,
            ),
        fallbackContent = {
            ArchivalTypographicSleeve(
                kicker = sleeveKicker,
                title = entry.title,
                creator = entry.primaryCreator,
                topPadding = topClearance,
                bottomPadding = bottomClearance,
            )
        },
        overlayContent = {
            WantQueueCoverOverlays(
                rankBadge = if (spec.showRankNumber) "#${spec.item.rank}" else null,
                inProgressBadge = spec.inProgressBadge,
                duration = spec.duration,
                progressFraction = spec.progressFraction,
            )
        },
    )
}

@Composable
private fun BoxScope.WantQueueCoverOverlays(
    rankBadge: String?,
    inProgressBadge: String?,
    duration: String?,
    progressFraction: Float?,
) {
    val colors = LocalRocheColors.current
    val metrics = LocalGridTileMetrics.current
    val hasTopOverlay = rankBadge != null || inProgressBadge != null
    val showDuration = duration != null && !(metrics.isMicroHeight && hasTopOverlay)
    if (rankBadge != null) {
        CoverDurationBadge(durationText = rankBadge, modifier = Modifier.align(Alignment.TopStart))
    }
    if (inProgressBadge != null) {
        if (metrics.isMicroWidth) {
            CoverStatusDot(color = colors.accentBlue, modifier = Modifier.align(Alignment.TopEnd))
        } else {
            Text(
                text = inProgressBadge,
                color = Color.White,
                fontFamily = FontFamily.Monospace,
                fontSize = 9.5.sp,
                lineHeight = 11.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                modifier =
                    Modifier.align(Alignment.TopEnd)
                        .padding(4.dp)
                        .clip(RocheShapes.Pill)
                        .background(WANT_PROGRESS_SCRIM)
                        .padding(horizontal = 5.dp, vertical = 1.5.dp)
                        .clearAndSetSemantics {},
            )
        }
    }
    if (showDuration) {
        CoverDurationBadge(
            durationText = duration,
            modifier =
                Modifier.align(Alignment.BottomEnd)
                    .padding(bottom = if (progressFraction != null) 3.dp else 0.dp),
        )
    }
    if (progressFraction != null) {
        CoverProgressHairline(
            progressFraction = progressFraction,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}
