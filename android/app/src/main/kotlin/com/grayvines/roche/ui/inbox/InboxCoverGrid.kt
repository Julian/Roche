package com.grayvines.roche.ui.inbox

import androidx.compose.foundation.Canvas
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.isHttpsUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.DisplayViewMode
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.buildInboxTileContentDescription
import com.grayvines.roche.model.isLikelySmallFaviconUrl
import com.grayvines.roche.model.resolveInboxAspectBucket
import com.grayvines.roche.ui.components.ArchivalTypographicSleeve
import com.grayvines.roche.ui.components.AutoLoadMoreGridEffect
import com.grayvines.roche.ui.components.CoverArtworkFrame
import com.grayvines.roche.ui.components.CoverDurationBadge
import com.grayvines.roche.ui.components.CoverProgressHairline
import com.grayvines.roche.ui.components.CoverStatusDot
import com.grayvines.roche.ui.components.GALLERY_TILE_SHAPE
import com.grayvines.roche.ui.components.GridMonogramArtworkFallback
import com.grayvines.roche.ui.components.PlayPauseIcon
import com.grayvines.roche.ui.components.RocheCoverLazyGrid
import com.grayvines.roche.ui.components.RocheLoadingMoreFooter
import com.grayvines.roche.ui.components.SINGLE_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.StarIcon
import com.grayvines.roche.ui.components.drawPodcastArtworkCanvas
import com.grayvines.roche.ui.components.rememberGridCoverPainter
import com.grayvines.roche.ui.components.resolveInboxEntryOpenAction
import com.grayvines.roche.ui.components.resolveVideoOpenCallback
import com.grayvines.roche.ui.shell.InboxUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

private val AUDIO_BADGE_SCRIM = Color(0xCC141413)

@Composable
internal fun InboxEntryCoverGrid(
    state: InboxUiState,
    entries: List<InboxEntry>,
    selectedFeed: FeedItem?,
    selectedTag: String?,
    viewMode: DisplayViewMode,
    gridState: LazyGridState,
    activeAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val isGallery = viewMode == DisplayViewMode.GALLERY
    val aspectBucket =
        remember(selectedFeed?.feedType, state.activeFormatFilter) {
            resolveInboxAspectBucket(selectedFeed?.feedType, state.activeFormatFilter)
        }
    val showChannelName = selectedFeed == null

    InboxCoverGridScrollEffects(state, entries.size, selectedFeed, selectedTag, gridState, onAction)
    RocheCoverLazyGrid(
        viewMode = viewMode,
        aspectBucket = aspectBucket,
        gridState = gridState,
        bottomPadding = SINGLE_FAB_LIST_BOTTOM_PADDING,
        testTag = if (isGallery) "inbox_gallery_grid" else "inbox_cover_grid",
    ) {
        items(items = entries, key = { item -> item.id }) { entry ->
            InboxCoverGridTileHost(
                entry = entry,
                isGallery = isGallery,
                aspectRatio = aspectBucket.ratio,
                showChannelName = showChannelName,
                isPlayingAudio = entry.id == activeAudioEntryId,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        }
        if (state.isLoadingMore) {
            item(key = "inbox_grid_loading_more", span = { GridItemSpan(maxLineSpan) }) {
                RocheLoadingMoreFooter(isLoadingMore = true)
            }
        }
        youtubeBackfillFooterGridItem(selectedFeed, selectedTag, state, onAction)
    }
}

@Composable
private fun InboxCoverGridScrollEffects(
    state: InboxUiState,
    loadedCount: Int,
    selectedFeed: FeedItem?,
    selectedTag: String?,
    gridState: LazyGridState,
    onAction: (MainAction) -> Unit,
) {
    YoutubeAutoBackfillObserver(
        scrollStateKey = gridState,
        readLayoutBounds = {
            val layout = gridState.layoutInfo
            (layout.visibleItemsInfo.lastOrNull()?.index ?: -1) to layout.totalItemsCount
        },
        selectedFeed = selectedFeed,
        activeFilter = state.activeFilter,
        activeFormatFilter = state.activeFormatFilter,
        selectedTag = selectedTag,
        isInitialLoading = state.isInitialLoading,
        loadedCount = loadedCount,
        backfillingFeedId = state.backfillingFeedId,
        cursor = selectedFeed?.id?.let { state.feedBackfillCursors[it] },
        onAutoBackfill = { feedId ->
            onAction(MainAction.BackfillYoutubeFeed(feedId = feedId, silent = true))
        },
    )
    AutoLoadMoreGridEffect(
        gridState = gridState,
        loadedCount = loadedCount,
        hasMore = state.hasMore,
        isLoadingMore = state.isLoadingMore,
        onLoadMore = { onAction(MainAction.LoadMoreInbox) },
    )
}

@Composable
private fun InboxCoverGridTileHost(
    entry: InboxEntry,
    isGallery: Boolean,
    aspectRatio: Float,
    showChannelName: Boolean,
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
    if (isGallery) {
        InboxGalleryTile(
            entry = entry,
            aspectRatio = aspectRatio,
            showChannelName = showChannelName,
            isPlayingAudio = isPlayingAudio,
            onClick = onOpen,
            onLongClick = onLongPress,
        )
    } else {
        InboxBookplateGridTile(
            entry = entry,
            aspectRatio = aspectRatio,
            showChannelName = showChannelName,
            isPlayingAudio = isPlayingAudio,
            onClick = onOpen,
            onLongClick = onLongPress,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun InboxBookplateGridTile(
    entry: InboxEntry,
    aspectRatio: Float,
    showChannelName: Boolean,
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
        remember(entry, showChannelName, isPlayingAudio) {
            buildInboxTileContentDescription(
                entry = entry,
                includeFeedTitle = showChannelName,
                isPlayingAudio = isPlayingAudio,
            )
        }

    Column(
        verticalArrangement = Arrangement.spacedBy(5.dp),
        modifier =
            Modifier.fillMaxWidth()
                .clip(RocheShapes.Card)
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = onLongClick,
                    onLongClickLabel = "More entry actions",
                )
                .semantics {
                    role = Role.Button
                    contentDescription = accessibilityLabel
                }
                .testTag("entry_tile_${entry.id}"),
    ) {
        CoverArtworkFrame(
            aspectRatio = aspectRatio,
            painter = painter,
            shape = RocheShapes.Card,
            fallbackContent = { InboxGridArtworkFallback(entry = entry) },
            overlayContent = {
                InboxCoverOverlays(
                    entry = entry,
                    isPlayingAudio = isPlayingAudio,
                    showUnreadCornerDot = false,
                )
            },
        )
        InboxGridCaptionBlock(entry = entry, showChannelName = showChannelName)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun InboxGalleryTile(
    entry: InboxEntry,
    aspectRatio: Float,
    showChannelName: Boolean,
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
        remember(entry, showChannelName, isPlayingAudio) {
            buildInboxTileContentDescription(entry, showChannelName, isPlayingAudio)
        }
    val sleeveKicker =
        remember(entry.feedTitle, entry.publishedAt, entry.createdAt) {
            buildInboxSleeveKicker(entry)
        }
    val bottomClearance = if (hasInboxGalleryBottomOverlay(entry)) 30.dp else 8.dp
    val topEndClearance = if (entry.isNew) 14.dp else 0.dp

    CoverArtworkFrame(
        aspectRatio = aspectRatio,
        painter = painter,
        shape = GALLERY_TILE_SHAPE,
        contentScale = ContentScale.Crop,
        showBorderWhenLoaded = false,
        showBorderWhenFallback = true,
        modifier =
            Modifier.combinedClickable(
                    onClick = onClick,
                    onLongClick = onLongClick,
                    onLongClickLabel = "More entry actions",
                )
                .semantics {
                    role = Role.Button
                    contentDescription = accessibilityLabel
                }
                .testTag("entry_tile_${entry.id}"),
        fallbackContent = {
            ArchivalTypographicSleeve(
                kicker = sleeveKicker,
                title = entry.title,
                creator = entry.author.orEmpty(),
                bottomPadding = bottomClearance,
                topEndPadding = topEndClearance,
            )
        },
        overlayContent = {
            InboxCoverOverlays(
                entry = entry,
                isPlayingAudio = isPlayingAudio,
                showUnreadCornerDot = true,
            )
        },
    )
}

private fun hasInboxGalleryBottomOverlay(entry: InboxEntry): Boolean =
    entry.isPlayableAudio || resolveInboxCoverDurationLabel(entry) != null || entry.isInProgress

private fun buildInboxSleeveKicker(entry: InboxEntry): String {
    val cleanFeed = stripInlineMathDelimiters(entry.feedTitle)
    return if (cleanFeed.isNotBlank()) {
        "$cleanFeed · ${entry.formattedPublishedLabel}"
    } else {
        entry.formattedPublishedLabel
    }
}

internal fun resolveInboxCoverThumbnailUrls(entry: InboxEntry): Pair<String?, String?> {
    if (entry.isPodcastEpisode || entry.contentType == ContentType.AUDIO) {
        val episodeArt = entry.effectiveThumbnailUrl
        val showArt =
            entry.feedThumbnailUrl?.trim()?.takeIf {
                isHttpsUrl(it) && isSyncablePublicUrl(it) && !isLikelySmallFaviconUrl(it)
            }
        return if (episodeArt != null) {
            episodeArt to showArt?.takeIf { it != episodeArt }
        } else {
            showArt to null
        }
    }
    return entry.effectiveThumbnailUrl to null
}

@Composable
private fun rememberInboxCoverThumbnailUrls(entry: InboxEntry): Pair<String?, String?> =
    remember(
        entry.thumbnailUrl,
        entry.contentHtml,
        entry.url,
        entry.feedThumbnailUrl,
        entry.entryKind,
        entry.contentType,
    ) {
        resolveInboxCoverThumbnailUrls(entry)
    }

@Composable
private fun InboxGridArtworkFallback(entry: InboxEntry) {
    val colors = LocalRocheColors.current
    if (entry.isPlayableAudio) {
        Canvas(modifier = Modifier.fillMaxSize().clearAndSetSemantics {}) {
            drawPodcastArtworkCanvas(colors)
        }
    } else {
        GridMonogramArtworkFallback(title = entry.title, kind = entry.entryKind)
    }
}

@Composable
private fun BoxScope.InboxCoverOverlays(
    entry: InboxEntry,
    isPlayingAudio: Boolean,
    showUnreadCornerDot: Boolean,
) {
    val colors = LocalRocheColors.current
    val durationBadgeText =
        remember(entry.duration, entry.isVideo, entry.isPlayableAudio) {
            resolveInboxCoverDurationLabel(entry)
        }
    if (showUnreadCornerDot && entry.isNew) {
        CoverStatusDot(color = colors.accentBlue, modifier = Modifier.align(Alignment.TopEnd))
    }
    if (entry.isPlayableAudio) {
        InboxAudioPlayBadge(
            isPlayingAudio = isPlayingAudio,
            isInProgress = entry.isInProgress,
            modifier = Modifier.align(Alignment.BottomStart),
        )
    }
    if (durationBadgeText != null) {
        CoverDurationBadge(
            durationText = durationBadgeText,
            modifier =
                Modifier.align(Alignment.BottomEnd)
                    .padding(bottom = if (entry.isInProgress) 3.dp else 0.dp),
        )
    }
    if (entry.isInProgress) {
        CoverProgressHairline(
            progressFraction = entry.readProgress.toFloat(),
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

@Composable
private fun InboxAudioPlayBadge(
    isPlayingAudio: Boolean,
    isInProgress: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val isActuallyPlaying = LocalIsAudioActuallyPlaying.current ?: true
    val showPause = isPlayingAudio && isActuallyPlaying
    val bgColor = if (isPlayingAudio) colors.accentBlueFilled else AUDIO_BADGE_SCRIM
    val borderColor = if (isPlayingAudio) colors.accentBlueFilled else colors.border
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .padding(
                    start = 4.dp,
                    end = 4.dp,
                    top = 4.dp,
                    bottom = if (isInProgress) 7.dp else 4.dp,
                )
                .size(22.dp)
                .clip(CircleShape)
                .background(bgColor)
                .border(width = 0.75.dp, color = borderColor, shape = CircleShape)
                .clearAndSetSemantics {},
    ) {
        PlayPauseIcon(isPlaying = showPause, tint = Color.White, size = 11.dp)
    }
}

private fun resolveInboxCoverDurationLabel(entry: InboxEntry): String? {
    val raw = entry.duration?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return when {
        entry.isVideo -> raw
        entry.isPlayableAudio -> entry.readEstimateLabel.takeIf { it.isNotBlank() } ?: raw
        else -> null
    }
}

@Composable
private fun InboxGridCaptionBlock(entry: InboxEntry, showChannelName: Boolean) {
    val colors = LocalRocheColors.current
    val metaLine =
        remember(entry, showChannelName) { buildInboxGridMetaText(entry, showChannelName) }

    Column(
        verticalArrangement = Arrangement.spacedBy(3.dp),
        modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
    ) {
        InboxGridTitleRow(entry = entry)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = metaLine,
                color = colors.textMuted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (entry.isFavorite) {
                StarIcon(tint = colors.accentEcru, isStarred = true, size = 11.dp)
            }
            if (entry.isCachedOffline) {
                Text(
                    text = "↓",
                    color = colors.accentVerdigris,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                )
            }
        }
    }
}

@Composable
private fun InboxGridTitleRow(entry: InboxEntry) {
    val colors = LocalRocheColors.current
    val titleColor =
        when {
            entry.isNew -> colors.textPrimary
            entry.isDismissed -> colors.textMuted
            else -> colors.textSecondary
        }
    val formattedTitle = remember(entry.title) { formatInlineMathAnnotated(entry.title) }
    Row(
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.Top,
    ) {
        if (entry.isNew) {
            Box(
                modifier =
                    Modifier.padding(top = 6.dp)
                        .size(5.5.dp)
                        .clip(CircleShape)
                        .background(colors.accentBlue)
                        .testTag("unread_dot_${entry.id}")
            )
        }
        Text(
            text = formattedTitle,
            color = titleColor,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 13.5.sp,
            lineHeight = 17.5.sp,
            fontWeight = FontWeight.Normal,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

internal fun buildInboxGridMetaText(entry: InboxEntry, showChannelName: Boolean): String =
    buildList {
        if (showChannelName) {
            val cleanFeed = stripInlineMathDelimiters(entry.feedTitle)
            if (cleanFeed.isNotBlank()) add(cleanFeed)
        }
        add(entry.formattedPublishedLabel)
        when {
            entry.isFinished -> add("✓")
            entry.isDismissed -> add("Dismissed")
        }
    }
    .joinToString(" · ")

private fun LazyGridScope.youtubeBackfillFooterGridItem(
    selectedFeed: FeedItem?,
    selectedTag: String?,
    state: InboxUiState,
    onAction: (MainAction) -> Unit,
) {
    if (
        !canBackfillYoutubeScope(
            selectedFeed = selectedFeed,
            activeFilter = state.activeFilter,
            selectedTag = selectedTag,
            isInitialLoading = state.isInitialLoading,
            activeFormatFilter = state.activeFormatFilter,
        )
    ) {
        return
    }
    val feed = selectedFeed ?: return
    val cursor = state.feedBackfillCursors[feed.id]
    val isBackfilling = state.backfillingFeedId == feed.id
    item(
        key = "yt_backfill_footer_${feed.id}",
        span = { GridItemSpan(maxLineSpan) },
    ) {
        YoutubeBackfillFooter(
            isLoading = isBackfilling,
            isDisabled = state.backfillingFeedId != null && !isBackfilling,
            hasMore = cursor?.hasMore != false,
            lastFailed = cursor?.lastFailed == true,
            onLoadOlder = { onAction(MainAction.BackfillYoutubeFeed(feed.id)) },
        )
    }
}
