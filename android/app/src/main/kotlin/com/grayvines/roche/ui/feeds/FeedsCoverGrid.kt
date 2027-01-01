package com.grayvines.roche.ui.feeds

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.model.CoverAspectBucket
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.ViewModeConfig
import com.grayvines.roche.model.buildFeedTileContentDescription
import com.grayvines.roche.model.resolveFeedFullCoverUrl
import com.grayvines.roche.ui.components.CoverArtworkFrame
import com.grayvines.roche.ui.components.CoverStatusDot
import com.grayvines.roche.ui.components.CoverUnreadCountPill
import com.grayvines.roche.ui.components.GALLERY_SECTION_H_PADDING
import com.grayvines.roche.ui.components.GALLERY_TILE_SHAPE
import com.grayvines.roche.ui.components.GalleryEditorialSectionHeader
import com.grayvines.roche.ui.components.LocalGridTileMetrics
import com.grayvines.roche.ui.components.MoreDotsIcon
import com.grayvines.roche.ui.components.PORTRAIT_FOCAL_ALIGNMENT
import com.grayvines.roche.ui.components.RocheCoverLazyGrid
import com.grayvines.roche.ui.components.STACKED_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.SiteFaviconBadge
import com.grayvines.roche.ui.components.coverTileInteraction
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.components.formatRelativeTimeAgo
import com.grayvines.roche.ui.components.rememberBookplateCaptionTypography
import com.grayvines.roche.ui.components.rememberGridCoverState
import com.grayvines.roche.ui.components.rocheAnimateItem
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

private const val ARCHIVED_TILE_ALPHA = 0.78f
private const val FEED_TILE_LONG_CLICK_LABEL = "More feed actions"
private const val LABEL_FINISHED = "Finished"

@Composable
internal fun SubscribedFeedsCoverGrid(
    feeds: List<FeedItem>,
    refreshingFeedIds: Set<String>,
    config: ViewModeConfig,
    gridState: LazyGridState,
    onAction: (MainAction) -> Unit,
    hiddenFinishedMatchCount: Int = 0,
    showSearchFinishedHint: Boolean = false,
    onShowFinished: () -> Unit = {},
) {
    val sections = remember(feeds) { partitionFeedSections(feeds) }
    val isCoverWall = config.isCoverWall

    RocheCoverLazyGrid(
        config = config,
        aspectBucket = CoverAspectBucket.SQUARE,
        gridState = gridState,
        bottomPadding = STACKED_FAB_LIST_BOTTOM_PADDING,
        gridTopPadding = 14.dp,
        testTag = if (isCoverWall) "feeds_gallery_grid" else "feeds_cover_grid",
    ) {
        feedCoverGridItems(
            feeds = sections.ongoing,
            refreshingFeedIds = refreshingFeedIds,
            isCoverWall = isCoverWall,
            isArchivedSection = false,
            onAction = onAction,
        )
        feedCoverGridTitledSection(
            key = "finished_podcasts_grid_header",
            label = "Finished Podcasts",
            testTag = "finished_podcasts_section_header",
            feeds = sections.finished,
            isFirst = sections.ongoing.isEmpty(),
            refreshingFeedIds = refreshingFeedIds,
            isCoverWall = isCoverWall,
            isArchivedSection = false,
            onAction = onAction,
        )
        feedCoverGridTitledSection(
            key = "archived_feeds_grid_header",
            label = "Paused Feeds",
            testTag = "archived_feeds_section_header",
            feeds = sections.archived,
            isFirst = sections.ongoing.isEmpty() && sections.finished.isEmpty(),
            refreshingFeedIds = refreshingFeedIds,
            isCoverWall = isCoverWall,
            isArchivedSection = true,
            onAction = onAction,
        )
        feedCoverGridSearchFinishedHint(
            showHint = showSearchFinishedHint && hiddenFinishedMatchCount > 0,
            hiddenCount = hiddenFinishedMatchCount,
            isCoverWall = isCoverWall,
            onShowFinished = onShowFinished,
        )
    }
}

private fun LazyGridScope.feedCoverGridTitledSection(
    key: String,
    label: String,
    testTag: String,
    feeds: List<FeedItem>,
    isFirst: Boolean,
    refreshingFeedIds: Set<String>,
    isCoverWall: Boolean,
    isArchivedSection: Boolean,
    onAction: (MainAction) -> Unit,
) {
    if (feeds.isEmpty()) return
    item(key = key, span = { GridItemSpan(maxLineSpan) }) {
        val headerHorizontalPadding =
            if (isCoverWall) {
                GALLERY_SECTION_H_PADDING
            } else {
                LocalGridTileMetrics.current.fullWidthChromeExtraPadding
            }
        GalleryEditorialSectionHeader(
            label = label,
            count = feeds.size,
            isFirst = isFirst,
            horizontalPadding = headerHorizontalPadding,
            modifier = Modifier.testTag(testTag),
        )
    }
    feedCoverGridItems(
        feeds = feeds,
        refreshingFeedIds = refreshingFeedIds,
        isCoverWall = isCoverWall,
        isArchivedSection = isArchivedSection,
        onAction = onAction,
    )
}

private fun LazyGridScope.feedCoverGridSearchFinishedHint(
    showHint: Boolean,
    hiddenCount: Int,
    isCoverWall: Boolean,
    onShowFinished: () -> Unit,
) {
    if (!showHint) return
    item(key = "feeds_search_hidden_finished_hint", span = { GridItemSpan(maxLineSpan) }) {
        val hintHorizontalPadding =
            if (isCoverWall) {
                GALLERY_SECTION_H_PADDING
            } else {
                LocalGridTileMetrics.current.fullWidthChromeExtraPadding
            }
        FeedsHiddenFinishedSearchHint(
            hiddenCount = hiddenCount,
            onShowFinished = onShowFinished,
            modifier = Modifier.padding(horizontal = hintHorizontalPadding, vertical = 6.dp),
        )
    }
}

private fun LazyGridScope.feedCoverGridItems(
    feeds: List<FeedItem>,
    refreshingFeedIds: Set<String>,
    isCoverWall: Boolean,
    isArchivedSection: Boolean,
    onAction: (MainAction) -> Unit,
) {
    items(items = feeds, key = { feed -> feed.id }) { feed ->
        val isRefreshing = feed.id in refreshingFeedIds
        Box(modifier = Modifier.rocheAnimateItem(this)) {
            if (isCoverWall) {
                FeedGalleryTile(
                    feed = feed,
                    isArchived = isArchivedSection || feed.isArchived,
                    isRefreshing = isRefreshing,
                    onClick = { onAction(MainAction.FilterByFeed(feed.id)) },
                    onLongClick = { onAction(MainAction.OpenFeedContextSheet(feed.id)) },
                )
            } else {
                FeedBookplateGridTile(
                    feed = feed,
                    isArchived = isArchivedSection || feed.isArchived,
                    isRefreshing = isRefreshing,
                    onClick = { onAction(MainAction.FilterByFeed(feed.id)) },
                    onLongClick = { onAction(MainAction.OpenFeedContextSheet(feed.id)) },
                )
            }
        }
    }
}

@Composable
private fun FeedBookplateGridTile(
    feed: FeedItem,
    isArchived: Boolean,
    isRefreshing: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val cleanTitle = remember(feed.title) { stripInlineMathDelimiters(feed.title) }
    val fullCoverUrl = remember(feed.feedType, feed.thumbnailUrl) { resolveFeedFullCoverUrl(feed) }
    val imageState =
        rememberGridCoverState(thumbnailUrl = fullCoverUrl, contentScale = ContentScale.Crop)
    val alignment =
        if (feed.feedType == FeedType.YOUTUBE) PORTRAIT_FOCAL_ALIGNMENT else Alignment.Center
    val accessibilityLabel =
        remember(feed, isRefreshing) { buildFeedTileContentDescription(feed, isRefreshing) }
    val testTag = if (isArchived) "archived_feed_tile_${feed.id}" else "feed_tile_${feed.id}"
    val showMoreButton = !LocalGridTileMetrics.current.isCompactWidth

    val refreshingOverlay: (@Composable BoxScope.() -> Unit)? =
        if (isRefreshing) {
            { FeedRefreshingSpinnerOverlay(modifier = Modifier.align(Alignment.BottomEnd)) }
        } else {
            null
        }

    Box(modifier = Modifier.fillMaxWidth()) {
        Column(
            verticalArrangement = Arrangement.spacedBy(5.dp),
            modifier =
                Modifier.fillMaxWidth()
                    .clip(RocheShapes.Control)
                    .coverTileInteraction(
                        testTag = testTag,
                        accessibilityLabel = accessibilityLabel,
                        onClick = onClick,
                        onLongClick = onLongClick,
                        onLongClickLabel = FEED_TILE_LONG_CLICK_LABEL,
                    ),
        ) {
            CoverArtworkFrame(
                aspectRatio = CoverAspectBucket.SQUARE.ratio,
                painter = imageState.painter,
                skipFadeIn = imageState.skipFadeIn,
                shape = RocheShapes.Control,
                alignment = alignment,
                modifier = if (isArchived) Modifier.alpha(ARCHIVED_TILE_ALPHA) else Modifier,
                fallbackContent = { FeedGridFaviconPlate(feed = feed, cleanTitle = cleanTitle) },
                overlayContent = refreshingOverlay,
            )
            FeedBookplateCaptionBlock(
                feed = feed,
                cleanTitle = cleanTitle,
                isArchived = isArchived,
                reserveTrailingMoreSpace = showMoreButton,
            )
        }
        if (showMoreButton) {
            FeedBookplateCaptionMoreButton(
                cleanTitle = cleanTitle,
                feedId = feed.id,
                onClick = onLongClick,
                modifier = Modifier.align(Alignment.BottomEnd),
            )
        }
    }
}

@Composable
private fun FeedBookplateCaptionBlock(
    feed: FeedItem,
    cleanTitle: String,
    isArchived: Boolean,
    reserveTrailingMoreSpace: Boolean,
) {
    val colors = LocalRocheColors.current
    val captionType = rememberBookplateCaptionTypography()
    Column(
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier =
            Modifier.fillMaxWidth()
                .then(
                    if (reserveTrailingMoreSpace) {
                        Modifier.heightIn(min = 48.dp).padding(end = 30.dp)
                    } else {
                        Modifier
                    }
                )
                .clearAndSetSemantics {},
    ) {
        Text(
            text = cleanTitle,
            color = if (isArchived) colors.textSecondary else colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = captionType.titleFontSize,
            lineHeight = captionType.titleLineHeight,
            fontWeight = FontWeight.Normal,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        FeedBookplateMetaLine(
            feed = feed,
            isArchived = isArchived,
            metaFontSize = captionType.metaFontSize,
        )
    }
}

@Composable
private fun FeedBookplateMetaLine(
    feed: FeedItem,
    isArchived: Boolean,
    metaFontSize: TextUnit,
) {
    val colors = LocalRocheColors.current
    val metaText = remember(feed, isArchived) { buildFeedGridMetaText(feed, isArchived) }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (feed.hasPollError && !isArchived) {
            Text(
                text = "Error",
                color = colors.accentIndianRed,
                fontFamily = FontFamily.Monospace,
                fontSize = metaFontSize,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
        Text(
            text = metaText,
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = metaFontSize,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
    }
}

internal fun buildFeedGridMetaText(feed: FeedItem, isArchived: Boolean): String = buildList {
    if (isArchived) {
        add("Paused")
    } else if (feed.isFinishedPodcast) {
        add(LABEL_FINISHED)
    }
    if (feed.unreadCount > 0) add("${formatIntegerCount(feed.unreadCount)} new")
    val age =
        feed.latestEntryAt
            ?.let { formatRelativeTimeAgo(it, fallback = "") }
            ?.takeIf {
                it.isNotEmpty()
            }
    if (age != null) {
        add(age)
    } else if (feed.entryCount > 0) {
        val noun = if (feed.entryCount == 1) "item" else "items"
        add("${formatIntegerCount(feed.entryCount)} $noun")
    } else if (feed.displayDomain.isNotBlank()) {
        add(feed.displayDomain)
    }
}
    .joinToString(" · ")

@Composable
private fun FeedGalleryTile(
    feed: FeedItem,
    isArchived: Boolean,
    isRefreshing: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val cleanTitle = remember(feed.title) { stripInlineMathDelimiters(feed.title) }
    val fullCoverUrl = remember(feed.feedType, feed.thumbnailUrl) { resolveFeedFullCoverUrl(feed) }
    val imageState =
        rememberGridCoverState(thumbnailUrl = fullCoverUrl, contentScale = ContentScale.Crop)
    val alignment =
        if (feed.feedType == FeedType.YOUTUBE) PORTRAIT_FOCAL_ALIGNMENT else Alignment.Center
    val accessibilityLabel =
        remember(feed, isRefreshing) { buildFeedTileContentDescription(feed, isRefreshing) }
    val testTag = if (isArchived) "archived_feed_tile_${feed.id}" else "feed_tile_${feed.id}"
    val showCornerMoreButton = !isRefreshing && !LocalGridTileMetrics.current.isCompactWidth

    Box(modifier = Modifier.fillMaxWidth()) {
        CoverArtworkFrame(
            aspectRatio = CoverAspectBucket.SQUARE.ratio,
            painter = imageState.painter,
            skipFadeIn = imageState.skipFadeIn,
            shape = GALLERY_TILE_SHAPE,
            contentScale = ContentScale.Crop,
            alignment = alignment,
            showBorderWhenLoaded = false,
            showBorderWhenFallback = true,
            modifier =
                Modifier.coverTileInteraction(
                        testTag = testTag,
                        accessibilityLabel = accessibilityLabel,
                        onClick = onClick,
                        onLongClick = onLongClick,
                        onLongClickLabel = FEED_TILE_LONG_CLICK_LABEL,
                    )
                    .then(if (isArchived) Modifier.alpha(ARCHIVED_TILE_ALPHA) else Modifier),
            fallbackContent = {
                FeedGalleryArchivalPlate(
                    feed = feed,
                    cleanTitle = cleanTitle,
                    hasCornerMoreButton = showCornerMoreButton,
                )
            },
            overlayContent = {
                FeedGalleryStatusOverlays(
                    feed = feed,
                    showPausedBadge = isArchived,
                    isRefreshing = isRefreshing,
                )
            },
        )
        if (showCornerMoreButton) {
            FeedGalleryMoreButton(
                cleanTitle = cleanTitle,
                feedId = feed.id,
                onClick = onLongClick,
                modifier = Modifier.align(Alignment.BottomEnd),
            )
        }
    }
}

@Composable
private fun FeedTileMoreTouchTarget(
    cleanTitle: String,
    feedId: String,
    contentAlignment: Alignment,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        contentAlignment = contentAlignment,
        modifier =
            modifier
                .size(48.dp)
                .clickable(role = Role.Button, onClick = onClick)
                .semantics { contentDescription = "Feed options for $cleanTitle" }
                .testTag("feed_tile_more_$feedId"),
        content = content,
    )
}

@Composable
private fun FeedBookplateCaptionMoreButton(
    cleanTitle: String,
    feedId: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    FeedTileMoreTouchTarget(
        cleanTitle = cleanTitle,
        feedId = feedId,
        contentAlignment = Alignment.TopEnd,
        onClick = onClick,
        modifier = modifier,
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(28.dp).clearAndSetSemantics {},
        ) {
            MoreDotsIcon(tint = colors.textMuted, size = 16.dp)
        }
    }
}

@Composable
private fun FeedGalleryMoreButton(
    cleanTitle: String,
    feedId: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    FeedTileMoreTouchTarget(
        cleanTitle = cleanTitle,
        feedId = feedId,
        contentAlignment = Alignment.BottomEnd,
        onClick = onClick,
        modifier = modifier,
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.padding(5.dp)
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(colors.surface.copy(alpha = 0.88f))
                    .border(0.75.dp, colors.border, CircleShape)
                    .clearAndSetSemantics {},
        ) {
            MoreDotsIcon(tint = colors.textPrimary, size = 14.dp)
        }
    }
}

/** Warm 1:1 bookplate backing for RSS / arXiv or artwork-less feeds in labeled grid mode. */
@Composable
private fun FeedGridFaviconPlate(feed: FeedItem, cleanTitle: String) {
    val colors = LocalRocheColors.current
    val metrics = LocalGridTileMetrics.current
    val platePadding =
        when {
            metrics.isMicro -> 4.dp
            metrics.isCompactWidth -> 8.dp
            else -> 12.dp
        }
    val faviconSize =
        when {
            metrics.isMicro -> 24.dp
            metrics.isCompactWidth -> 32.dp
            else -> 40.dp
        }
    Column(
        modifier = Modifier.fillMaxSize().padding(platePadding).clearAndSetSemantics {},
        verticalArrangement =
            Arrangement.spacedBy(
                if (metrics.isMicro) 4.dp else 8.dp,
                Alignment.CenterVertically,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        SiteFaviconBadge(
            faviconCandidates = feed.faviconCandidates,
            domain = feed.displayDomain,
            title = cleanTitle,
            feedType = feed.feedType,
            size = faviconSize,
        )
        if (!metrics.isMicro && feed.displayDomain.isNotBlank()) {
            Text(
                text = feed.displayDomain,
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

private data class ArchivalPlateLayout(
    val platePadding: Dp,
    val bottomPadding: Dp,
    val spacing: Dp,
    val faviconSize: Dp,
    val fontSize: TextUnit,
    val lineHeight: TextUnit,
    val maxLines: Int,
)

private val MICRO_ARCHIVAL_PLATE_LAYOUT =
    ArchivalPlateLayout(
        platePadding = 4.dp,
        bottomPadding = 4.dp,
        spacing = 3.dp,
        faviconSize = 22.dp,
        fontSize = 9.5.sp,
        lineHeight = 11.5.sp,
        maxLines = 1,
    )

private val COMPACT_ARCHIVAL_PLATE_LAYOUT =
    ArchivalPlateLayout(
        platePadding = 8.dp,
        bottomPadding = 8.dp,
        spacing = 6.dp,
        faviconSize = 28.dp,
        fontSize = 11.5.sp,
        lineHeight = 14.5.sp,
        maxLines = 2,
    )

private val REGULAR_ARCHIVAL_PLATE_LAYOUT = COMPACT_ARCHIVAL_PLATE_LAYOUT.copy(faviconSize = 36.dp)

@Composable
private fun rememberArchivalPlateLayout(
    isMicro: Boolean,
    isCompactWidth: Boolean,
    hasCornerMoreButton: Boolean,
): ArchivalPlateLayout {
    val base =
        when {
            isMicro -> MICRO_ARCHIVAL_PLATE_LAYOUT
            isCompactWidth -> COMPACT_ARCHIVAL_PLATE_LAYOUT
            else -> REGULAR_ARCHIVAL_PLATE_LAYOUT
        }
    return if (hasCornerMoreButton) base.copy(bottomPadding = 28.dp) else base
}

/**
 * Archival plate rendered inside cover-wall tiles for RSS / arXiv or artwork-less feeds so every
 * tile stays identifiable without upscaling tiny site favicons.
 */
@Composable
private fun FeedGalleryArchivalPlate(
    feed: FeedItem,
    cleanTitle: String,
    hasCornerMoreButton: Boolean = false,
) {
    val colors = LocalRocheColors.current
    val metrics = LocalGridTileMetrics.current
    val layout =
        rememberArchivalPlateLayout(
            isMicro = metrics.isMicro,
            isCompactWidth = metrics.isCompactWidth,
            hasCornerMoreButton = hasCornerMoreButton,
        )
    Column(
        modifier =
            Modifier.fillMaxSize()
                .padding(
                    start = layout.platePadding,
                    top = layout.platePadding,
                    end = layout.platePadding,
                    bottom = layout.bottomPadding,
                )
                .clearAndSetSemantics {},
        verticalArrangement = Arrangement.spacedBy(layout.spacing, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        SiteFaviconBadge(
            faviconCandidates = feed.faviconCandidates,
            domain = feed.displayDomain,
            title = cleanTitle,
            feedType = feed.feedType,
            size = layout.faviconSize,
        )
        Text(
            text = cleanTitle.ifBlank { feed.displayDomain },
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = layout.fontSize,
            lineHeight = layout.lineHeight,
            maxLines = layout.maxLines,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun BoxScope.FeedGalleryStatusOverlays(
    feed: FeedItem,
    showPausedBadge: Boolean,
    isRefreshing: Boolean,
) {
    val colors = LocalRocheColors.current
    val isMicroWidth = LocalGridTileMetrics.current.isMicroWidth
    if (feed.unreadCount > 0) {
        CoverUnreadCountPill(
            unreadCount = feed.unreadCount,
            modifier = Modifier.align(Alignment.TopEnd),
        )
    }
    if (feed.hasPollError && !showPausedBadge) {
        CoverStatusDot(
            color = colors.accentIndianRed,
            modifier = Modifier.align(Alignment.TopStart),
        )
    }
    if (showPausedBadge) {
        FeedGalleryBottomStartStatusBadge(
            label = "Paused",
            textColor = colors.textSecondary,
            borderColor = colors.border,
            dotColor = colors.textMuted,
            isMicroWidth = isMicroWidth,
            modifier = Modifier.align(Alignment.BottomStart),
        )
    } else if (feed.isFinishedPodcast) {
        FeedGalleryBottomStartStatusBadge(
            label = LABEL_FINISHED,
            textColor = colors.accentVerdigris,
            borderColor = colors.accentVerdigris.copy(alpha = 0.55f),
            dotColor = colors.accentVerdigris,
            isMicroWidth = isMicroWidth,
            modifier = Modifier.align(Alignment.BottomStart),
        )
    }
    if (isRefreshing) {
        FeedRefreshingSpinnerOverlay(modifier = Modifier.align(Alignment.BottomEnd))
    }
}

@Composable
private fun FeedGalleryBottomStartStatusBadge(
    label: String,
    textColor: Color,
    borderColor: Color,
    dotColor: Color,
    isMicroWidth: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    if (isMicroWidth) {
        CoverStatusDot(color = dotColor, modifier = modifier)
    } else {
        Box(
            modifier =
                modifier
                    .padding(5.dp)
                    .clip(RocheShapes.Pill)
                    .background(colors.surface.copy(alpha = 0.90f))
                    .border(0.75.dp, borderColor, RocheShapes.Pill)
                    .padding(horizontal = 5.dp, vertical = 1.dp)
                    .clearAndSetSemantics {}
        ) {
            Text(
                text = label,
                color = textColor,
                fontFamily = FontFamily.Monospace,
                fontSize = 9.sp,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun FeedRefreshingSpinnerOverlay(modifier: Modifier = Modifier) {
    val colors = LocalRocheColors.current
    val isMicro = LocalGridTileMetrics.current.isMicro
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .padding(if (isMicro) 3.dp else 5.dp)
                .size(if (isMicro) 18.dp else 24.dp)
                .clip(CircleShape)
                .background(colors.surface.copy(alpha = 0.92f))
                .border(0.75.dp, colors.border, CircleShape)
                .clearAndSetSemantics {},
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(if (isMicro) 11.dp else 14.dp),
            strokeWidth = 1.8.dp,
            color = colors.accentBlue,
        )
    }
}
