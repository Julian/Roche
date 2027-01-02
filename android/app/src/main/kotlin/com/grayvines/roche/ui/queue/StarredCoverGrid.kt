package com.grayvines.roche.ui.queue

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ViewModeOverride
import com.grayvines.roche.model.aspectBucketForKind
import com.grayvines.roche.model.buildInboxTileContentDescription
import com.grayvines.roche.model.defaultStarredViewConfig
import com.grayvines.roche.model.hasValidArtworkUrl
import com.grayvines.roche.model.resolveStarredAspectBucket
import com.grayvines.roche.model.resolveStarredDominantKind
import com.grayvines.roche.model.resolveViewModeConfig
import com.grayvines.roche.model.starredViewScopeKey
import com.grayvines.roche.ui.catalog.CatalogEntryContextTarget
import com.grayvines.roche.ui.catalog.effectiveTier
import com.grayvines.roche.ui.catalog.resolveMatchedCoverUrls
import com.grayvines.roche.ui.components.AutoLoadMoreGridEffect
import com.grayvines.roche.ui.components.CatalogCoverBookplateTile
import com.grayvines.roche.ui.components.CatalogCoverGalleryTile
import com.grayvines.roche.ui.components.CatalogCoverTileSpec
import com.grayvines.roche.ui.components.CatalogGallerySleeveSpec
import com.grayvines.roche.ui.components.RocheCoverLazyGrid
import com.grayvines.roche.ui.components.RocheLoadingMoreFooter
import com.grayvines.roche.ui.components.STACKED_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.TierBadgePill
import com.grayvines.roche.ui.components.ViewModePresentation
import com.grayvines.roche.ui.components.buildCatalogSleeveKicker
import com.grayvines.roche.ui.components.resolveCatalogEntryOpenAction
import com.grayvines.roche.ui.components.resolveInboxEntryOpenAction
import com.grayvines.roche.ui.components.resolveVideoOpenCallback
import com.grayvines.roche.ui.components.rocheAnimateItem
import com.grayvines.roche.ui.inbox.ReaderCoverBookplateTile
import com.grayvines.roche.ui.inbox.ReaderCoverGalleryTile
import com.grayvines.roche.ui.inbox.ReaderCoverTileStyle
import com.grayvines.roche.ui.inbox.resolveInboxCoverThumbnailUrls
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.StarredUiState

private const val STARRED_COLLECTION_LABEL = "Starred"

internal fun resolveStarredRowKind(row: StarredDisplayRow): EntryKind =
    when (row) {
        is StarredDisplayRow.ReaderRow -> row.entry.entryKind
        is StarredDisplayRow.CatalogRow -> row.item.entry.kind
    }

private fun resolveReaderPrimaryOrFallbackCoverUrl(entry: InboxEntry): String? {
    val (primary, fallback) = resolveInboxCoverThumbnailUrls(entry)
    return primary ?: fallback
}

internal fun hasStarredRowValidArtwork(row: StarredDisplayRow): Boolean =
    when (row) {
        is StarredDisplayRow.ReaderRow ->
            !row.entry.thumbnailMediaId.isNullOrBlank() ||
                hasValidArtworkUrl(resolveReaderPrimaryOrFallbackCoverUrl(row.entry)) ||
                row.entry.contentType == ContentType.EPUB && row.entry.isCachedOffline
        is StarredDisplayRow.CatalogRow -> hasValidArtworkUrl(row.item.entry.thumbnailUrl)
    }

internal fun computeStarredRowsArtworkCoverage(rows: List<StarredDisplayRow>): Float {
    if (rows.isEmpty()) return 0f
    return rows.count(::hasStarredRowValidArtwork).toFloat() / rows.size.toFloat()
}

internal fun resolveStarredViewPresentation(
    activeChip: StarredFilterChipSpec,
    visibleRows: List<StarredDisplayRow>,
    overrides: Map<String, ViewModeOverride>,
    collectionKindCounts: List<Pair<EntryKind, Int>> = emptyList(),
    baselineArtworkCoverage: Float? = null,
): ViewModePresentation {
    val scopeKey = starredViewScopeKey(activeChip.key)
    val sqlKinds = activeChip.sqlKinds.toList()
    val filteredCollectionCounts =
        if (activeChip.sqlKinds.isNotEmpty()) {
            collectionKindCounts.filter { (kind, count) ->
                kind in activeChip.sqlKinds && count > 0
            }
        } else {
            collectionKindCounts.filter { it.second > 0 }
        }
    val rowKinds = visibleRows.map(::resolveStarredRowKind)
    val effectiveKindCounts = filteredCollectionCounts.ifEmpty {
        rowKinds.groupingBy { it }.eachCount().toList()
    }
    val dominantKind =
        resolveStarredDominantKind(
            sqlKinds = sqlKinds,
            entries = rowKinds,
            kindCounts = effectiveKindCounts,
        )
    val aspectBucket =
        resolveStarredAspectBucket(
            sqlKinds = sqlKinds,
            kindCounts = effectiveKindCounts,
            dominantKind = dominantKind,
        )
    val artworkCoverage = baselineArtworkCoverage ?: computeStarredRowsArtworkCoverage(visibleRows)
    val defaultConfig = defaultStarredViewConfig(dominantKind, artworkCoverage, sqlKinds)
    return ViewModePresentation(
        scopeKey = scopeKey,
        aspectBucket = aspectBucket,
        defaultConfig = defaultConfig,
        config = resolveViewModeConfig(defaultConfig, overrides[scopeKey]),
        dominantKind = dominantKind,
    )
}

internal fun buildStarredReaderTileContentDescription(
    entry: InboxEntry,
    isPlayingAudio: Boolean = false,
): String =
    buildInboxTileContentDescription(
        entry = if (entry.isFavorite) entry else entry.copy(isFavorite = true),
        includeFeedTitle = true,
        isPlayingAudio = isPlayingAudio,
    )

internal fun buildStarredCatalogTileContentDescription(item: RankedCatalogEntry): String =
    buildList {
        val tier = item.effectiveTier
        if (tier != null) add("$tier tier")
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
        add(STARRED_COLLECTION_LABEL)
    }
    .joinToString(", ")

@Composable
internal fun StarredCoverGrid(
    rows: List<StarredDisplayRow>,
    state: StarredUiState,
    presentation: ViewModePresentation,
    activeAudioEntryId: String?,
    gridState: LazyGridState,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val isCoverWall = presentation.config.isCoverWall
    AutoLoadMoreGridEffect(
        gridState = gridState,
        loadedCount = state.starredCollection.entries.size,
        hasMore = state.starredCollection.hasMore,
        isLoadingMore = state.starredCollection.isLoadingMore,
        onLoadMore = { onAction(MainAction.LoadMoreStarredCollection) },
    )
    RocheCoverLazyGrid(
        config = presentation.config,
        aspectBucket = presentation.aspectBucket,
        gridState = gridState,
        bottomPadding = STACKED_FAB_LIST_BOTTOM_PADDING,
        testTag = if (isCoverWall) "starred_gallery_grid" else "starred_cover_grid",
    ) {
        items(items = rows, key = { row -> row.stableKey }) { row ->
            Box(modifier = Modifier.rocheAnimateItem(this)) {
                StarredCoverGridTileHost(
                    row = row,
                    state = state,
                    presentation = presentation,
                    activeAudioEntryId = activeAudioEntryId,
                    onAction = onAction,
                    onOpenExternalUrl = onOpenExternalUrl,
                )
            }
        }
        if (state.starredCollection.isLoadingMore) {
            item(key = "starred_grid_loading_more", span = { GridItemSpan(maxLineSpan) }) {
                RocheLoadingMoreFooter(isLoadingMore = true)
            }
        }
    }
}

@Composable
private fun StarredCoverGridTileHost(
    row: StarredDisplayRow,
    state: StarredUiState,
    presentation: ViewModePresentation,
    activeAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    when (row) {
        is StarredDisplayRow.ReaderRow ->
            StarredReaderTileHost(
                entry = row.entry,
                presentation = presentation,
                isPlayingAudio = row.entry.id == activeAudioEntryId,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        is StarredDisplayRow.CatalogRow ->
            StarredCatalogTileHost(
                item = row.item,
                state = state,
                presentation = presentation,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
            )
    }
}

@Composable
private fun StarredReaderTileHost(
    entry: InboxEntry,
    presentation: ViewModePresentation,
    isPlayingAudio: Boolean,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val onOpenVideo = resolveVideoOpenCallback(onOpenExternalUrl)
    val onOpen =
        resolveInboxEntryOpenAction(
            entry = entry,
            onOpenReader = { onAction(MainAction.OpenReader(it)) },
            onOpenExternalUrl = onOpenExternalUrl,
            onOpenVideo = onOpenVideo,
        )
    val onLongPress = { onAction(MainAction.OpenContextSheet(entry.id)) }
    val accessibilityLabel =
        remember(entry, isPlayingAudio) {
            buildStarredReaderTileContentDescription(entry, isPlayingAudio)
        }
    val testTag = "starred_entry_tile_${entry.id}"
    if (presentation.config.isCoverWall) {
        ReaderCoverGalleryTile(
            entry = entry,
            aspectRatio = presentation.aspectBucket.ratio,
            testTag = testTag,
            accessibilityLabel = accessibilityLabel,
            isPlayingAudio = isPlayingAudio,
            showUnreadCornerDot = false,
            onClick = onOpen,
            onLongClick = onLongPress,
        )
    } else {
        val needsMatteFit = aspectBucketForKind(entry.entryKind) != presentation.aspectBucket
        ReaderCoverBookplateTile(
            entry = entry,
            aspectRatio = presentation.aspectBucket.ratio,
            testTag = testTag,
            accessibilityLabel = accessibilityLabel,
            isPlayingAudio = isPlayingAudio,
            style =
                ReaderCoverTileStyle(
                    showChannelName = true,
                    showUnreadState = false,
                    alwaysShowStar = true,
                    bookplateContentScale =
                        if (needsMatteFit) ContentScale.Fit else ContentScale.Crop,
                ),
            onClick = onOpen,
            onLongClick = onLongPress,
        )
    }
}

@Composable
private fun StarredCatalogTileHost(
    item: RankedCatalogEntry,
    state: StarredUiState,
    presentation: ViewModePresentation,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val onOpenContextSheet = { onAction(buildStarredCatalogContextAction(item)) }
    val onOpen =
        resolveStarredCatalogOpenAction(item, state, onAction, onOpenExternalUrl)
            ?: onOpenContextSheet
    val entry = item.entry
    val matchedEntry = state.entryById[entry.id]
    val (primaryThumb, fallbackThumb) =
        remember(entry.thumbnailUrl, matchedEntry) {
            resolveMatchedCoverUrls(entry.thumbnailUrl, matchedEntry)
        }
    val accessibilityLabel = remember(item) { buildStarredCatalogTileContentDescription(item) }
    val isReadable = entry.id in state.readableEntryIds
    val offlineItemId = matchedEntry?.id ?: entry.id.takeIf { isReadable }
    val includeLocalOfflineCover =
        com.grayvines.roche.ui.components.shouldIncludeLocalOfflineCover(
            matchedEntry = matchedEntry,
            isReadable = isReadable,
            entryKind = entry.kind,
        )
    val tileSpec =
        CatalogCoverTileSpec(
            testTag = "starred_catalog_tile_${entry.id}",
            title = entry.title,
            kind = entry.kind,
            thumbnailUrl = primaryThumb,
            fallbackThumbnailUrl = fallbackThumb,
            serverMediaId = matchedEntry?.thumbnailMediaId,
            offlineItemId = offlineItemId,
            includeLocalOfflineCover = includeLocalOfflineCover,
            accessibilityLabel = accessibilityLabel,
            url = entry.url,
        )
    if (presentation.config.isCoverWall) {
        val sleeveKicker =
            remember(entry.kind, entry.releaseYear) {
                buildCatalogSleeveKicker(entry.kind, entry.releaseYear)
            }
        CatalogCoverGalleryTile(
            spec = tileSpec,
            sleeve =
                CatalogGallerySleeveSpec(kicker = sleeveKicker, creator = entry.primaryCreator),
            aspectRatio = presentation.aspectBucket.ratio,
            onClick = onOpen,
            onLongClick = onOpenContextSheet,
        )
    } else {
        val effectiveTier = item.effectiveTier
        CatalogCoverBookplateTile(
            spec = tileSpec,
            subtitle = entry.subtitleLine.ifBlank { entry.kind.displayLabel },
            dominantKind = presentation.dominantKind,
            aspectBucket = presentation.aspectBucket,
            onClick = onOpen,
            onLongClick = onOpenContextSheet,
            trailingMeta = effectiveTier?.let { tier -> { TierBadgePill(tier = tier) } },
        )
    }
}

private fun buildStarredCatalogContextAction(item: RankedCatalogEntry): MainAction =
    MainAction.OpenCatalogEntryContextSheet(
        CatalogEntryContextTarget(
            entry = item.entry,
            sourceCollectionId = STARRED_COLLECTION_ID,
            sourceCollectionTitle = STARRED_COLLECTION_LABEL,
            canModifySourceList = false,
            canRankInSourceList = false,
            tier = item.tier,
        )
    )

@Composable
private fun resolveStarredCatalogOpenAction(
    item: RankedCatalogEntry,
    state: StarredUiState,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
): (() -> Unit)? {
    val onOpenVideo = resolveVideoOpenCallback(onOpenExternalUrl)
    val inboxMatch = state.entryById[item.entry.id]
    return resolveCatalogEntryOpenAction(
        entryId = item.entry.id,
        externalUrl = item.entry.url,
        readableIds = state.readableEntryIds,
        onOpenReader = { entryId -> onAction(MainAction.OpenReader(entryId)) },
        onOpenExternalUrl = onOpenExternalUrl,
        entryKind = item.entry.kind,
        onOpenCatalogDetail = { entryId -> onAction(MainAction.OpenCatalogDetail(entryId)) },
        title = item.entry.title,
        channel = inboxMatch?.feedTitle ?: item.entry.creators.firstOrNull(),
        readProgress = inboxMatch?.readProgress ?: 0.0,
        durationSeconds = parseDurationToSecondsLong(inboxMatch?.duration),
        onOpenVideo = onOpenVideo,
        subscribedFeedIds = state.subscribedFeedIds,
        onOpenFeed = { feedId -> onAction(MainAction.FilterByFeed(feedId)) },
    )
}
