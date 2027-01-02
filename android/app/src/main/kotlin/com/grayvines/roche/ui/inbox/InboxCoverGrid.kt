package com.grayvines.roche.ui.inbox

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.isHttpsUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.feeds.cursorForFeed
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ViewModeConfig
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
import com.grayvines.roche.ui.components.LoadedImageState
import com.grayvines.roche.ui.components.LocalGridTileMetrics
import com.grayvines.roche.ui.components.PlayPauseIcon
import com.grayvines.roche.ui.components.RocheCoverLazyGrid
import com.grayvines.roche.ui.components.RocheLoadingMoreFooter
import com.grayvines.roche.ui.components.SINGLE_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.StarIcon
import com.grayvines.roche.ui.components.coverTileInteraction
import com.grayvines.roche.ui.components.drawPodcastArtworkCanvas
import com.grayvines.roche.ui.components.rememberBookplateCaptionTypography
import com.grayvines.roche.ui.components.rememberDeArrowEnabled
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.components.rememberGridCoverState
import com.grayvines.roche.ui.components.replaceAccessibilityTitle
import com.grayvines.roche.ui.components.resolveInboxEntryOpenAction
import com.grayvines.roche.ui.components.resolveVideoOpenCallback
import com.grayvines.roche.ui.components.rocheAnimateItem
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
    isSingleFeedScope: Boolean = selectedFeed != null,
    selectedTag: String?,
    config: ViewModeConfig,
    gridState: LazyGridState,
    activeAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val isCoverWall = config.isCoverWall
    val aspectBucket =
        remember(selectedFeed?.feedType, state.activeFormatFilter) {
            resolveInboxAspectBucket(selectedFeed?.feedType, state.activeFormatFilter)
        }
    val showChannelName = !isSingleFeedScope
    val deArrowEnabled = rememberDeArrowEnabled()
    val feedAffinityById =
        remember(state.feeds, isSingleFeedScope) {
            if (isSingleFeedScope) emptyMap() else buildFeedAffinityMap(state.feeds)
        }

    InboxCoverGridScrollEffects(state, entries.size, selectedFeed, selectedTag, gridState, onAction)
    RocheCoverLazyGrid(
        config = config,
        aspectBucket = aspectBucket,
        gridState = gridState,
        bottomPadding = SINGLE_FAB_LIST_BOTTOM_PADDING,
        testTag = if (isCoverWall) "inbox_gallery_grid" else "inbox_cover_grid",
    ) {
        items(items = entries, key = { item -> item.id }) { entry ->
            val entryAffinity =
                entry.feedId?.let { feedAffinityById[it] }?.takeIf { entry.isNew }
                    ?: FeedAffinity.Empty
            Box(modifier = Modifier.rocheAnimateItem(this)) {
                InboxCoverGridTileHost(
                    entry = entry,
                    feedAffinity = entryAffinity,
                    isCoverWall = isCoverWall,
                    aspectRatio = aspectBucket.ratio,
                    showChannelName = showChannelName,
                    isPlayingAudio = entry.id == activeAudioEntryId,
                    deArrowEnabled = deArrowEnabled,
                    onAction = onAction,
                    onOpenExternalUrl = onOpenExternalUrl,
                )
            }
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
        cursor =
            selectedFeed?.let {
                state.feedBackfillCursors.cursorForFeed(it.id, it.url, it.includeShorts)
            },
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

internal data class ReaderCoverTileStyle(
    val showChannelName: Boolean,
    val showUnreadState: Boolean = true,
    val alwaysShowStar: Boolean = false,
    val bookplateContentScale: ContentScale = ContentScale.Crop,
)

@Composable
private fun InboxCoverGridTileHost(
    entry: InboxEntry,
    feedAffinity: FeedAffinity,
    isCoverWall: Boolean,
    aspectRatio: Float,
    showChannelName: Boolean,
    isPlayingAudio: Boolean,
    deArrowEnabled: Boolean,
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
        remember(entry, showChannelName, isPlayingAudio) {
            buildInboxTileContentDescription(
                entry = entry,
                includeFeedTitle = showChannelName,
                isPlayingAudio = isPlayingAudio,
            )
        }
    val testTag = "entry_tile_${entry.id}"
    if (isCoverWall) {
        ReaderCoverGalleryTile(
            entry = entry,
            aspectRatio = aspectRatio,
            testTag = testTag,
            accessibilityLabel = accessibilityLabel,
            isPlayingAudio = isPlayingAudio,
            showUnreadCornerDot = true,
            feedAffinity = feedAffinity,
            deArrowEnabled = deArrowEnabled,
            onClick = onOpen,
            onLongClick = onLongPress,
        )
    } else {
        ReaderCoverBookplateTile(
            entry = entry,
            aspectRatio = aspectRatio,
            testTag = testTag,
            accessibilityLabel = accessibilityLabel,
            isPlayingAudio = isPlayingAudio,
            style = ReaderCoverTileStyle(showChannelName = showChannelName),
            feedAffinity = feedAffinity,
            deArrowEnabled = deArrowEnabled,
            onClick = onOpen,
            onLongClick = onLongPress,
        )
    }
}

private data class ReaderCoverArtwork(
    val displayTitle: String,
    val effectiveAccessibility: String,
    val imageState: LoadedImageState,
)

@Composable
private fun rememberReaderCoverArtwork(
    entry: InboxEntry,
    accessibilityLabel: String,
    contentScale: ContentScale,
    deArrowEnabled: Boolean? = null,
): ReaderCoverArtwork {
    val (primaryThumb, fallbackThumb) = rememberInboxCoverThumbnailUrls(entry)
    val deArrow =
        rememberDeArrowUi(
            url = entry.url,
            originalTitle = entry.title,
            originalThumbnailUrl = primaryThumb,
            enabledOverride = deArrowEnabled,
        )
    val effectiveAccessibility =
        replaceAccessibilityTitle(accessibilityLabel, entry.title, deArrow.displayTitle)
    val imageState =
        rememberGridCoverState(
            serverMediaId = entry.thumbnailMediaId,
            thumbnailUrl = deArrow.primaryThumbnailUrl,
            fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
            secondaryFallbackThumbnailUrl = fallbackThumb,
            preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
            offlineItemId = entry.id,
            includeLocalOfflineCover = entry.contentType == ContentType.EPUB,
            contentScale = contentScale,
        )
    return ReaderCoverArtwork(
        displayTitle = deArrow.displayTitle,
        effectiveAccessibility = effectiveAccessibility,
        imageState = imageState,
    )
}

@Composable
internal fun ReaderCoverBookplateTile(
    entry: InboxEntry,
    aspectRatio: Float,
    testTag: String,
    accessibilityLabel: String,
    isPlayingAudio: Boolean,
    style: ReaderCoverTileStyle,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    feedAffinity: FeedAffinity = FeedAffinity.Empty,
    deArrowEnabled: Boolean? = null,
) {
    val colors = LocalRocheColors.current
    val (displayTitle, effectiveAccessibility, imageState) =
        rememberReaderCoverArtwork(
            entry = entry,
            accessibilityLabel = accessibilityLabel,
            contentScale = style.bookplateContentScale,
            deArrowEnabled = deArrowEnabled,
        )

    Column(
        verticalArrangement = Arrangement.spacedBy(5.dp),
        modifier =
            Modifier.fillMaxWidth()
                .clip(RocheShapes.Control)
                .coverTileInteraction(
                    testTag = testTag,
                    accessibilityLabel = effectiveAccessibility,
                    onClick = onClick,
                    onLongClick = onLongClick,
                ),
    ) {
        CoverArtworkFrame(
            aspectRatio = aspectRatio,
            painter = imageState.painter,
            skipFadeIn = imageState.skipFadeIn,
            shape = RocheShapes.Control,
            contentScale = style.bookplateContentScale,
            borderColorOverride = resolveAffinityGridBorderColor(colors, feedAffinity),
            fallbackContent = {
                InboxGridArtworkFallback(entry = entry, displayTitle = displayTitle)
            },
            overlayContent = {
                InboxCoverOverlays(
                    entry = entry,
                    isPlayingAudio = isPlayingAudio,
                    showUnreadCornerDot = false,
                    feedAffinity = feedAffinity,
                )
            },
        )
        ReaderGridCaptionBlock(
            entry = entry,
            displayTitle = displayTitle,
            style = style,
            feedAffinity = feedAffinity,
        )
    }
}

@Composable
internal fun ReaderCoverGalleryTile(
    entry: InboxEntry,
    aspectRatio: Float,
    testTag: String,
    accessibilityLabel: String,
    isPlayingAudio: Boolean,
    showUnreadCornerDot: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    feedAffinity: FeedAffinity = FeedAffinity.Empty,
    deArrowEnabled: Boolean? = null,
) {
    val colors = LocalRocheColors.current
    val (displayTitle, effectiveAccessibility, imageState) =
        rememberReaderCoverArtwork(
            entry = entry,
            accessibilityLabel = accessibilityLabel,
            contentScale = ContentScale.Crop,
            deArrowEnabled = deArrowEnabled,
        )
    val sleeveKicker =
        remember(entry.feedTitle, entry.publishedAt, entry.createdAt) {
            buildInboxSleeveKicker(entry)
        }
    val bottomClearance = if (hasInboxGalleryBottomOverlay(entry)) 30.dp else 8.dp
    val topEndClearance = if (showUnreadCornerDot && entry.isNew) 14.dp else 0.dp

    CoverArtworkFrame(
        aspectRatio = aspectRatio,
        painter = imageState.painter,
        skipFadeIn = imageState.skipFadeIn,
        shape = GALLERY_TILE_SHAPE,
        contentScale = ContentScale.Crop,
        showBorderWhenLoaded = false,
        showBorderWhenFallback = true,
        borderColorOverride = resolveAffinityGridBorderColor(colors, feedAffinity),
        modifier =
            Modifier.coverTileInteraction(
                testTag = testTag,
                accessibilityLabel = effectiveAccessibility,
                onClick = onClick,
                onLongClick = onLongClick,
            ),
        fallbackContent = {
            ArchivalTypographicSleeve(
                kicker = sleeveKicker,
                title = displayTitle,
                creator = entry.author.orEmpty(),
                bottomPadding = bottomClearance,
                topEndPadding = topEndClearance,
            )
        },
        overlayContent = {
            InboxCoverOverlays(
                entry = entry,
                isPlayingAudio = isPlayingAudio,
                showUnreadCornerDot = showUnreadCornerDot,
                feedAffinity = feedAffinity,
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
private fun InboxGridArtworkFallback(entry: InboxEntry, displayTitle: String = entry.title) {
    val colors = LocalRocheColors.current
    if (entry.isPlayableAudio) {
        Canvas(modifier = Modifier.fillMaxSize().clearAndSetSemantics {}) {
            drawPodcastArtworkCanvas(colors)
        }
    } else {
        GridMonogramArtworkFallback(title = displayTitle, kind = entry.entryKind)
    }
}

@Composable
private fun BoxScope.InboxCoverOverlays(
    entry: InboxEntry,
    isPlayingAudio: Boolean,
    showUnreadCornerDot: Boolean,
    feedAffinity: FeedAffinity,
) {
    val colors = LocalRocheColors.current
    val metrics = LocalGridTileMetrics.current
    val durationBadgeText =
        remember(entry.duration, entry.isVideo, entry.isPlayableAudio) {
            resolveInboxCoverDurationLabel(entry)
        }
    val showDurationBadge =
        durationBadgeText != null &&
            !(metrics.isMicroWidth && entry.isPlayableAudio) &&
            !(metrics.isMicroHeight && showUnreadCornerDot && entry.isNew)
    if (showUnreadCornerDot && entry.isNew) {
        CoverStatusDot(
            color = resolveAffinityUnreadDotColor(colors, feedAffinity.tier),
            modifier = Modifier.align(Alignment.TopEnd),
        )
    }
    if (entry.isPlayableAudio) {
        InboxAudioPlayBadge(
            isPlayingAudio = isPlayingAudio,
            isInProgress = entry.isInProgress,
            modifier = Modifier.align(Alignment.BottomStart),
        )
    }
    if (showDurationBadge) {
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
    val isMicro = LocalGridTileMetrics.current.isMicro
    val isActuallyPlaying = LocalIsAudioActuallyPlaying.current ?: true
    val showPause = isPlayingAudio && isActuallyPlaying
    val bgColor = if (isPlayingAudio) colors.accentBlueFilled else AUDIO_BADGE_SCRIM
    val borderColor = if (isPlayingAudio) colors.accentBlueFilled else colors.border
    val sidePadding = if (isMicro) 2.5.dp else 4.dp
    val bottomPadding =
        when {
            isInProgress && isMicro -> 5.dp
            isInProgress -> 7.dp
            else -> sidePadding
        }
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .padding(
                    start = sidePadding,
                    end = sidePadding,
                    top = sidePadding,
                    bottom = bottomPadding,
                )
                .size(if (isMicro) 18.dp else 22.dp)
                .clip(CircleShape)
                .background(bgColor)
                .border(width = 0.75.dp, color = borderColor, shape = CircleShape)
                .clearAndSetSemantics {},
    ) {
        PlayPauseIcon(
            isPlaying = showPause,
            tint = Color.White,
            size = if (isMicro) 9.dp else 11.dp,
        )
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
private fun ReaderGridCaptionBlock(
    entry: InboxEntry,
    displayTitle: String,
    style: ReaderCoverTileStyle,
    feedAffinity: FeedAffinity,
) {
    val colors = LocalRocheColors.current
    val captionType = rememberBookplateCaptionTypography()
    val feedLabelColor = resolveAffinityFeedLabelColor(colors, feedAffinity.tier)
    val feedLabelWeight = resolveAffinityFeedLabelWeight(feedAffinity.tier)
    val metaLine =
        remember(entry, style.showChannelName, feedLabelColor, feedLabelWeight) {
            buildInboxGridMetaAnnotated(
                entry = entry,
                showChannelName = style.showChannelName,
                feedLabelColor = feedLabelColor,
                feedLabelWeight = feedLabelWeight,
            )
        }

    Column(
        verticalArrangement = Arrangement.spacedBy(3.dp),
        modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
    ) {
        ReaderGridTitleRow(
            entry = entry,
            displayTitle = displayTitle,
            showUnreadState = style.showUnreadState,
            feedAffinity = feedAffinity,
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
            if (style.alwaysShowStar || entry.isFavorite) {
                StarIcon(tint = colors.accentEcru, isStarred = true, size = 11.dp)
            }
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
private fun ReaderGridTitleRow(
    entry: InboxEntry,
    displayTitle: String,
    showUnreadState: Boolean,
    feedAffinity: FeedAffinity,
) {
    val colors = LocalRocheColors.current
    val captionType = rememberBookplateCaptionTypography()
    val titleColor =
        when {
            !showUnreadState || entry.isNew -> colors.textPrimary
            entry.isDismissed -> colors.textMuted
            else -> colors.textSecondary
        }
    val formattedTitle = remember(displayTitle) { formatInlineMathAnnotated(displayTitle) }
    Row(
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.Top,
    ) {
        if (showUnreadState && entry.isNew) {
            Box(
                modifier =
                    Modifier.padding(top = if (captionType.isMicroWidth) 4.dp else 6.dp)
                        .size(5.5.dp)
                        .clip(CircleShape)
                        .background(resolveAffinityUnreadDotColor(colors, feedAffinity.tier))
                        .testTag("unread_dot_${entry.id}")
            )
        }
        Text(
            text = formattedTitle,
            color = titleColor,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = captionType.titleFontSize,
            lineHeight = captionType.titleLineHeight,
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
            entry.isUpdatedRebroadcast -> add("Updated rebroadcast")
            entry.isRebroadcast -> add("Rebroadcast")
        }
        when {
            entry.isFinished -> add("✓")
            entry.isDismissed -> add("Dismissed")
        }
    }
    .joinToString(" · ")

internal fun buildInboxGridMetaAnnotated(
    entry: InboxEntry,
    showChannelName: Boolean,
    feedLabelColor: Color?,
    feedLabelWeight: FontWeight?,
): AnnotatedString {
    val fullText = buildInboxGridMetaText(entry, showChannelName)
    if (!showChannelName || feedLabelColor == null && feedLabelWeight == null) {
        return AnnotatedString(fullText)
    }
    val cleanFeed = stripInlineMathDelimiters(entry.feedTitle)
    if (cleanFeed.isBlank() || !fullText.startsWith(cleanFeed)) {
        return AnnotatedString(fullText)
    }
    return buildAnnotatedString {
        withStyle(
            SpanStyle(color = feedLabelColor ?: Color.Unspecified, fontWeight = feedLabelWeight)
        ) {
            append(cleanFeed)
        }
        append(fullText.substring(cleanFeed.length))
    }
}

private fun LazyGridScope.youtubeBackfillFooterGridItem(
    selectedFeed: FeedItem?,
    selectedTag: String?,
    state: InboxUiState,
    onAction: (MainAction) -> Unit,
) {
    val footer = resolveYoutubeBackfillFooterState(selectedFeed, selectedTag, state) ?: return
    item(
        key = "yt_backfill_footer_${footer.feedId}",
        span = { GridItemSpan(maxLineSpan) },
    ) {
        YoutubeBackfillFooter(
            footerState = footer,
            onLoadOlder = { onAction(MainAction.BackfillYoutubeFeed(footer.feedId)) },
        )
    }
}
