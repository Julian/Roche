package com.grayvines.roche.ui.queue

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.model.CoverAspectBucket
import com.grayvines.roche.model.DisplayViewMode
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ViewModeConfig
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
import com.grayvines.roche.ui.components.ArchivalTypographicSleeve
import com.grayvines.roche.ui.components.AutoLoadMoreGridEffect
import com.grayvines.roche.ui.components.CoverArtworkFrame
import com.grayvines.roche.ui.components.GALLERY_TILE_SHAPE
import com.grayvines.roche.ui.components.GridMonogramArtworkFallback
import com.grayvines.roche.ui.components.PORTRAIT_FOCAL_ALIGNMENT
import com.grayvines.roche.ui.components.RocheCoverLazyGrid
import com.grayvines.roche.ui.components.RocheLoadingMoreFooter
import com.grayvines.roche.ui.components.STACKED_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.StarIcon
import com.grayvines.roche.ui.components.TierBadgePill
import com.grayvines.roche.ui.components.buildCatalogSleeveKicker
import com.grayvines.roche.ui.components.coverTileInteraction
import com.grayvines.roche.ui.components.rememberBookplateCaptionTypography
import com.grayvines.roche.ui.components.rememberGridCoverPainter
import com.grayvines.roche.ui.components.resolveCatalogBookplateArtworkStyle
import com.grayvines.roche.ui.components.resolveCatalogEntryOpenAction
import com.grayvines.roche.ui.components.resolveInboxEntryOpenAction
import com.grayvines.roche.ui.components.resolveVideoOpenCallback
import com.grayvines.roche.ui.components.usesPortraitFocalAlignment
import com.grayvines.roche.ui.inbox.InboxCoverOverlays
import com.grayvines.roche.ui.inbox.InboxGridArtworkFallback
import com.grayvines.roche.ui.inbox.buildInboxGridMetaText
import com.grayvines.roche.ui.inbox.buildInboxSleeveKicker
import com.grayvines.roche.ui.inbox.hasInboxGalleryBottomOverlay
import com.grayvines.roche.ui.inbox.rememberInboxCoverThumbnailUrls
import com.grayvines.roche.ui.inbox.resolveInboxCoverThumbnailUrls
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.StarredUiState
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

private const val STARRED_COLLECTION_LABEL = "Starred"

internal data class StarredViewPresentation(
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

internal fun resolveStarredRowKind(row: StarredDisplayRow): EntryKind =
    when (row) {
        is StarredDisplayRow.ReaderRow -> row.entry.entryKind
        is StarredDisplayRow.CatalogRow -> row.item.entry.kind
    }

private fun resolveReaderPrimaryOrFallbackCoverUrl(entry: InboxEntry): String? {
    val (primary, fallback) = resolveInboxCoverThumbnailUrls(entry)
    return primary ?: fallback
}

internal fun resolveStarredRowCoverUrl(row: StarredDisplayRow): String? =
    when (row) {
        is StarredDisplayRow.ReaderRow -> resolveReaderPrimaryOrFallbackCoverUrl(row.entry)
        is StarredDisplayRow.CatalogRow -> row.item.entry.thumbnailUrl
    }

internal fun hasStarredRowValidArtwork(row: StarredDisplayRow): Boolean =
    when (row) {
        is StarredDisplayRow.ReaderRow ->
            !row.entry.thumbnailMediaId.isNullOrBlank() ||
                hasValidArtworkUrl(resolveReaderPrimaryOrFallbackCoverUrl(row.entry))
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
): StarredViewPresentation {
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
    val savedOverride = overrides[scopeKey]
    return StarredViewPresentation(
        scopeKey = scopeKey,
        dominantKind = dominantKind,
        aspectBucket = aspectBucket,
        defaultConfig = defaultConfig,
        config = resolveViewModeConfig(defaultConfig, savedOverride),
        savedOverride = savedOverride,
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
    canRankInStars: Boolean,
    state: StarredUiState,
    presentation: StarredViewPresentation,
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
            StarredCoverGridTileHost(
                row = row,
                canRankInStars = canRankInStars,
                state = state,
                presentation = presentation,
                activeAudioEntryId = activeAudioEntryId,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
            )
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
    canRankInStars: Boolean,
    state: StarredUiState,
    presentation: StarredViewPresentation,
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
                canRankInStars = canRankInStars,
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
    presentation: StarredViewPresentation,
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
    if (presentation.config.isCoverWall) {
        StarredReaderGalleryTile(
            entry = entry,
            aspectRatio = presentation.aspectBucket.ratio,
            isPlayingAudio = isPlayingAudio,
            onClick = onOpen,
            onLongClick = onLongPress,
        )
    } else {
        StarredReaderBookplateTile(
            entry = entry,
            presentation = presentation,
            isPlayingAudio = isPlayingAudio,
            onClick = onOpen,
            onLongClick = onLongPress,
        )
    }
}

@Composable
private fun StarredCatalogTileHost(
    item: RankedCatalogEntry,
    canRankInStars: Boolean,
    state: StarredUiState,
    presentation: StarredViewPresentation,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val onOpenContextSheet = {
        onAction(buildStarredCatalogContextAction(item, canRankInStars))
    }
    val onOpen =
        resolveStarredCatalogOpenAction(item, state, onAction, onOpenExternalUrl)
            ?: onOpenContextSheet
    if (presentation.config.isCoverWall) {
        StarredCatalogGalleryTile(
            item = item,
            aspectRatio = presentation.aspectBucket.ratio,
            onClick = onOpen,
            onLongClick = onOpenContextSheet,
        )
    } else {
        StarredCatalogBookplateTile(
            item = item,
            presentation = presentation,
            onClick = onOpen,
            onLongClick = onOpenContextSheet,
        )
    }
}

private fun buildStarredCatalogContextAction(
    item: RankedCatalogEntry,
    canRankInStars: Boolean,
): MainAction =
    MainAction.OpenCatalogEntryContextSheet(
        CatalogEntryContextTarget(
            entry = item.entry,
            sourceCollectionId = STARRED_COLLECTION_ID,
            sourceCollectionTitle = STARRED_COLLECTION_LABEL,
            canModifySourceList = false,
            canRankInSourceList = canRankInStars,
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
        onOpenCatalogDetail = { entryId -> onAction(MainAction.OpenCatalogDetailSheet(entryId)) },
        title = item.entry.title,
        channel = inboxMatch?.feedTitle ?: item.entry.creators.firstOrNull(),
        readProgress = inboxMatch?.readProgress ?: 0.0,
        durationSeconds = parseDurationToSecondsLong(inboxMatch?.duration),
        onOpenVideo = onOpenVideo,
        subscribedFeedIds = state.subscribedFeedIds,
        onOpenFeed = { feedId -> onAction(MainAction.FilterByFeed(feedId)) },
    )
}

@Composable
private fun StarredReaderBookplateTile(
    entry: InboxEntry,
    presentation: StarredViewPresentation,
    isPlayingAudio: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val (primaryThumb, fallbackThumb) = rememberInboxCoverThumbnailUrls(entry)
    val needsMatteFit = aspectBucketForKind(entry.entryKind) != presentation.aspectBucket
    val contentScale = if (needsMatteFit) ContentScale.Fit else ContentScale.Crop
    val painter =
        rememberGridCoverPainter(
            serverMediaId = entry.thumbnailMediaId,
            thumbnailUrl = primaryThumb,
            fallbackThumbnailUrl = fallbackThumb,
            offlineItemId = entry.id,
            contentScale = contentScale,
        )
    val accessibilityLabel =
        remember(entry, isPlayingAudio) {
            buildStarredReaderTileContentDescription(entry, isPlayingAudio)
        }
    Column(
        verticalArrangement = Arrangement.spacedBy(5.dp),
        modifier =
            Modifier.fillMaxWidth()
                .clip(RocheShapes.Card)
                .coverTileInteraction(
                    testTag = "starred_entry_tile_${entry.id}",
                    accessibilityLabel = accessibilityLabel,
                    onClick = onClick,
                    onLongClick = onLongClick,
                ),
    ) {
        CoverArtworkFrame(
            aspectRatio = presentation.aspectBucket.ratio,
            painter = painter,
            shape = RocheShapes.Card,
            contentScale = contentScale,
            fallbackContent = { InboxGridArtworkFallback(entry = entry) },
            overlayContent = {
                InboxCoverOverlays(
                    entry = entry,
                    isPlayingAudio = isPlayingAudio,
                    showUnreadCornerDot = false,
                )
            },
        )
        StarredReaderCaptionBlock(entry = entry)
    }
}

@Composable
private fun StarredReaderGalleryTile(
    entry: InboxEntry,
    aspectRatio: Float,
    isPlayingAudio: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val (primaryThumb, fallbackThumb) = rememberInboxCoverThumbnailUrls(entry)
    val painter =
        rememberGridCoverPainter(
            serverMediaId = entry.thumbnailMediaId,
            thumbnailUrl = primaryThumb,
            fallbackThumbnailUrl = fallbackThumb,
            offlineItemId = entry.id,
            contentScale = ContentScale.Crop,
        )
    val accessibilityLabel =
        remember(entry, isPlayingAudio) {
            buildStarredReaderTileContentDescription(entry, isPlayingAudio)
        }
    val sleeveKicker =
        remember(entry.feedTitle, entry.publishedAt, entry.createdAt) {
            buildInboxSleeveKicker(entry)
        }
    val bottomClearance = if (hasInboxGalleryBottomOverlay(entry)) 30.dp else 8.dp
    CoverArtworkFrame(
        aspectRatio = aspectRatio,
        painter = painter,
        shape = GALLERY_TILE_SHAPE,
        contentScale = ContentScale.Crop,
        showBorderWhenLoaded = false,
        showBorderWhenFallback = true,
        modifier =
            Modifier.coverTileInteraction(
                testTag = "starred_entry_tile_${entry.id}",
                accessibilityLabel = accessibilityLabel,
                onClick = onClick,
                onLongClick = onLongClick,
            ),
        fallbackContent = {
            ArchivalTypographicSleeve(
                kicker = sleeveKicker,
                title = entry.title,
                creator = entry.author.orEmpty(),
                bottomPadding = bottomClearance,
            )
        },
        overlayContent = {
            InboxCoverOverlays(
                entry = entry,
                isPlayingAudio = isPlayingAudio,
                showUnreadCornerDot = false,
            )
        },
    )
}

@Composable
private fun StarredReaderCaptionBlock(entry: InboxEntry) {
    val colors = LocalRocheColors.current
    val captionType = rememberBookplateCaptionTypography()
    val formattedTitle = remember(entry.title) { formatInlineMathAnnotated(entry.title) }
    val metaLine = remember(entry) { buildInboxGridMetaText(entry, showChannelName = true) }
    Column(
        verticalArrangement = Arrangement.spacedBy(3.dp),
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
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = metaLine,
                color = colors.textMuted,
                fontSize = captionType.metaFontSize,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            StarIcon(tint = colors.accentEcru, isStarred = true, size = 11.dp)
            if (entry.isCachedOffline) {
                Text(
                    text = "↓",
                    color = colors.accentVerdigris,
                    fontFamily = FontFamily.Monospace,
                    fontSize = captionType.metaFontSize,
                )
            }
        }
    }
}

@Composable
private fun StarredCatalogBookplateTile(
    item: RankedCatalogEntry,
    presentation: StarredViewPresentation,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val entry = item.entry
    val style =
        resolveCatalogBookplateArtworkStyle(
            kind = entry.kind,
            dominantKind = presentation.dominantKind,
            aspectBucket = presentation.aspectBucket,
        )
    val painter =
        rememberGridCoverPainter(
            thumbnailUrl = entry.thumbnailUrl,
            contentScale = style.contentScale,
        )
    val accessibilityLabel = remember(item) { buildStarredCatalogTileContentDescription(item) }
    Column(
        horizontalAlignment =
            if (style.isCircularArtist) Alignment.CenterHorizontally else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(5.dp),
        modifier =
            Modifier.fillMaxWidth()
                .clip(RocheShapes.Card)
                .coverTileInteraction(
                    testTag = "starred_catalog_tile_${entry.id}",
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
            fallbackContent = {
                GridMonogramArtworkFallback(title = entry.title, kind = entry.kind)
            },
        )
        StarredCatalogCaptionBlock(item = item, centered = style.isCircularArtist)
    }
}

@Composable
private fun StarredCatalogCaptionBlock(item: RankedCatalogEntry, centered: Boolean) {
    val colors = LocalRocheColors.current
    val captionType = rememberBookplateCaptionTypography()
    val formattedTitle = remember(item.entry.title) { formatInlineMathAnnotated(item.entry.title) }
    val subtitle = item.entry.subtitleLine.ifBlank { item.entry.kind.displayLabel }
    val effectiveTier = item.effectiveTier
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
            Text(
                text = subtitle,
                color = colors.textMuted,
                fontSize = captionType.metaFontSize,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (effectiveTier != null) {
                TierBadgePill(tier = effectiveTier)
            }
        }
    }
}

@Composable
private fun StarredCatalogGalleryTile(
    item: RankedCatalogEntry,
    aspectRatio: Float,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val entry = item.entry
    val alignment =
        if (usesPortraitFocalAlignment(entry.kind)) PORTRAIT_FOCAL_ALIGNMENT else Alignment.Center
    val painter =
        rememberGridCoverPainter(
            thumbnailUrl = entry.thumbnailUrl,
            contentScale = ContentScale.Crop,
        )
    val accessibilityLabel = remember(item) { buildStarredCatalogTileContentDescription(item) }
    val sleeveKicker =
        remember(entry.kind, entry.releaseYear) {
            buildCatalogSleeveKicker(entry.kind, entry.releaseYear)
        }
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
                testTag = "starred_catalog_tile_${entry.id}",
                accessibilityLabel = accessibilityLabel,
                onClick = onClick,
                onLongClick = onLongClick,
            ),
        fallbackContent = {
            ArchivalTypographicSleeve(
                kicker = sleeveKicker,
                title = entry.title,
                creator = entry.primaryCreator,
            )
        },
    )
}
