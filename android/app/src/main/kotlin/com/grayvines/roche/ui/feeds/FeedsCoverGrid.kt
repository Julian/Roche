package com.grayvines.roche.ui.feeds

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.model.CoverAspectBucket
import com.grayvines.roche.model.DisplayViewMode
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.buildFeedTileContentDescription
import com.grayvines.roche.model.resolveFeedFullCoverUrl
import com.grayvines.roche.ui.components.CoverArtworkFrame
import com.grayvines.roche.ui.components.CoverStatusDot
import com.grayvines.roche.ui.components.CoverUnreadCountPill
import com.grayvines.roche.ui.components.GALLERY_SECTION_H_PADDING
import com.grayvines.roche.ui.components.GALLERY_TILE_SHAPE
import com.grayvines.roche.ui.components.GalleryEditorialSectionHeader
import com.grayvines.roche.ui.components.PORTRAIT_FOCAL_ALIGNMENT
import com.grayvines.roche.ui.components.RocheCoverLazyGrid
import com.grayvines.roche.ui.components.STACKED_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.SiteFaviconBadge
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.components.formatRelativeTimeAgo
import com.grayvines.roche.ui.components.rememberGridCoverPainter
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

private const val ARCHIVED_TILE_ALPHA = 0.78f

@Composable
internal fun SubscribedFeedsCoverGrid(
    feeds: List<FeedItem>,
    refreshingFeedIds: Set<String>,
    viewMode: DisplayViewMode,
    gridState: LazyGridState,
    onAction: (MainAction) -> Unit,
) {
    val activeRows = remember(feeds) { feeds.filter { !it.isArchived } }
    val archivedRows = remember(feeds) { feeds.filter { it.isArchived } }
    val isGallery = viewMode == DisplayViewMode.GALLERY

    RocheCoverLazyGrid(
        viewMode = viewMode,
        aspectBucket = CoverAspectBucket.SQUARE,
        gridState = gridState,
        bottomPadding = STACKED_FAB_LIST_BOTTOM_PADDING,
        gridTopPadding = 14.dp,
        testTag = if (isGallery) "feeds_gallery_grid" else "feeds_cover_grid",
    ) {
        feedCoverGridItems(
            feeds = activeRows,
            refreshingFeedIds = refreshingFeedIds,
            isGallery = isGallery,
            isArchivedSection = false,
            onAction = onAction,
        )
        if (archivedRows.isNotEmpty()) {
            item(key = "archived_feeds_grid_header", span = { GridItemSpan(maxLineSpan) }) {
                GalleryEditorialSectionHeader(
                    label = "Paused Feeds",
                    count = archivedRows.size,
                    isFirst = activeRows.isEmpty(),
                    horizontalPadding = if (isGallery) GALLERY_SECTION_H_PADDING else 0.dp,
                    modifier = Modifier.testTag("archived_feeds_section_header"),
                )
            }
            feedCoverGridItems(
                feeds = archivedRows,
                refreshingFeedIds = refreshingFeedIds,
                isGallery = isGallery,
                isArchivedSection = true,
                onAction = onAction,
            )
        }
    }
}

private fun LazyGridScope.feedCoverGridItems(
    feeds: List<FeedItem>,
    refreshingFeedIds: Set<String>,
    isGallery: Boolean,
    isArchivedSection: Boolean,
    onAction: (MainAction) -> Unit,
) {
    items(items = feeds, key = { feed -> feed.id }) { feed ->
        val isRefreshing = feed.id in refreshingFeedIds
        if (isGallery) {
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

@OptIn(ExperimentalFoundationApi::class)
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
    val painter =
        rememberGridCoverPainter(thumbnailUrl = fullCoverUrl, contentScale = ContentScale.Crop)
    val alignment =
        if (feed.feedType == FeedType.YOUTUBE) PORTRAIT_FOCAL_ALIGNMENT else Alignment.Center
    val accessibilityLabel =
        remember(feed, isRefreshing) { buildFeedTileContentDescription(feed, isRefreshing) }
    val testTag = if (isArchived) "archived_feed_tile_${feed.id}" else "feed_tile_${feed.id}"

    Column(
        verticalArrangement = Arrangement.spacedBy(5.dp),
        modifier =
            Modifier.fillMaxWidth()
                .clip(RocheShapes.Card)
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = onLongClick,
                    onLongClickLabel = "More feed actions",
                )
                .semantics {
                    role = Role.Button
                    contentDescription = accessibilityLabel
                }
                .testTag(testTag),
    ) {
        CoverArtworkFrame(
            aspectRatio = CoverAspectBucket.SQUARE.ratio,
            painter = painter,
            shape = RocheShapes.Card,
            alignment = alignment,
            modifier = if (isArchived) Modifier.alpha(ARCHIVED_TILE_ALPHA) else Modifier,
            fallbackContent = { FeedGridFaviconPlate(feed = feed, cleanTitle = cleanTitle) },
            overlayContent =
                if (isRefreshing) {
                    { FeedRefreshingSpinnerOverlay(modifier = Modifier.align(Alignment.BottomEnd)) }
                } else {
                    null
                },
        )
        FeedBookplateCaptionBlock(feed = feed, cleanTitle = cleanTitle, isArchived = isArchived)
    }
}

@Composable
private fun FeedBookplateCaptionBlock(
    feed: FeedItem,
    cleanTitle: String,
    isArchived: Boolean,
) {
    val colors = LocalRocheColors.current
    Column(
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
    ) {
        Text(
            text = cleanTitle,
            color = if (isArchived) colors.textSecondary else colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 13.5.sp,
            lineHeight = 17.5.sp,
            fontWeight = FontWeight.Normal,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        FeedBookplateMetaLine(feed = feed, isArchived = isArchived)
    }
}

@Composable
private fun FeedBookplateMetaLine(feed: FeedItem, isArchived: Boolean) {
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
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
        Text(
            text = metaText,
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
    }
}

internal fun buildFeedGridMetaText(feed: FeedItem, isArchived: Boolean): String = buildList {
    if (isArchived) add("Paused")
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

@OptIn(ExperimentalFoundationApi::class)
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
    val painter =
        rememberGridCoverPainter(thumbnailUrl = fullCoverUrl, contentScale = ContentScale.Crop)
    val alignment =
        if (feed.feedType == FeedType.YOUTUBE) PORTRAIT_FOCAL_ALIGNMENT else Alignment.Center
    val accessibilityLabel =
        remember(feed, isRefreshing) { buildFeedTileContentDescription(feed, isRefreshing) }
    val testTag = if (isArchived) "archived_feed_tile_${feed.id}" else "feed_tile_${feed.id}"

    CoverArtworkFrame(
        aspectRatio = CoverAspectBucket.SQUARE.ratio,
        painter = painter,
        shape = GALLERY_TILE_SHAPE,
        contentScale = ContentScale.Crop,
        alignment = alignment,
        showBorderWhenLoaded = false,
        showBorderWhenFallback = true,
        modifier =
            Modifier.combinedClickable(
                    onClick = onClick,
                    onLongClick = onLongClick,
                    onLongClickLabel = "More feed actions",
                )
                .semantics {
                    role = Role.Button
                    contentDescription = accessibilityLabel
                }
                .then(if (isArchived) Modifier.alpha(ARCHIVED_TILE_ALPHA) else Modifier)
                .testTag(testTag),
        fallbackContent = { FeedGalleryArchivalPlate(feed = feed, cleanTitle = cleanTitle) },
        overlayContent = {
            FeedGalleryStatusOverlays(
                feed = feed,
                showPausedBadge = isArchived,
                isRefreshing = isRefreshing,
            )
        },
    )
}

/** Warm 1:1 bookplate backing for RSS / arXiv or artwork-less feeds in `GRID` mode. */
@Composable
private fun FeedGridFaviconPlate(feed: FeedItem, cleanTitle: String) {
    val colors = LocalRocheColors.current
    Column(
        modifier = Modifier.fillMaxSize().padding(12.dp).clearAndSetSemantics {},
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        SiteFaviconBadge(
            faviconCandidates = feed.faviconCandidates,
            domain = feed.displayDomain,
            title = cleanTitle,
            feedType = feed.feedType,
            size = 40.dp,
        )
        if (feed.displayDomain.isNotBlank()) {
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

/**
 * Archival plate rendered inside `GALLERY` tiles for RSS / arXiv or artwork-less feeds so every
 * tile stays identifiable without upscaling tiny site favicons.
 */
@Composable
private fun FeedGalleryArchivalPlate(feed: FeedItem, cleanTitle: String) {
    val colors = LocalRocheColors.current
    Column(
        modifier = Modifier.fillMaxSize().padding(8.dp).clearAndSetSemantics {},
        verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        SiteFaviconBadge(
            faviconCandidates = feed.faviconCandidates,
            domain = feed.displayDomain,
            title = cleanTitle,
            feedType = feed.feedType,
            size = 36.dp,
        )
        Text(
            text = cleanTitle.ifBlank { feed.displayDomain },
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 11.5.sp,
            lineHeight = 14.5.sp,
            maxLines = 2,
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
        Box(
            modifier =
                Modifier.align(Alignment.BottomStart)
                    .padding(5.dp)
                    .clip(RocheShapes.Pill)
                    .background(colors.surface.copy(alpha = 0.90f))
                    .border(0.75.dp, colors.border, RocheShapes.Pill)
                    .padding(horizontal = 5.dp, vertical = 1.dp)
                    .clearAndSetSemantics {}
        ) {
            Text(
                text = "Paused",
                color = colors.textSecondary,
                fontFamily = FontFamily.Monospace,
                fontSize = 9.sp,
                maxLines = 1,
            )
        }
    }
    if (isRefreshing) {
        FeedRefreshingSpinnerOverlay(modifier = Modifier.align(Alignment.BottomEnd))
    }
}

@Composable
private fun FeedRefreshingSpinnerOverlay(modifier: Modifier = Modifier) {
    val colors = LocalRocheColors.current
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .padding(5.dp)
                .size(24.dp)
                .clip(CircleShape)
                .background(colors.surface.copy(alpha = 0.92f))
                .border(0.75.dp, colors.border, CircleShape)
                .clearAndSetSemantics {},
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(14.dp),
            strokeWidth = 1.8.dp,
            color = colors.accentBlue,
        )
    }
}
