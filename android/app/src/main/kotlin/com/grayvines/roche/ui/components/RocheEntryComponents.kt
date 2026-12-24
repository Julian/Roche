package com.grayvines.roche.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.isHttpsUrl
import com.grayvines.roche.core.isNonThumbnailUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.sanitizePublicHttpUrl
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.media.TARGET_THUMBNAIL_PX
import com.grayvines.roche.media.buildEntryImageModels
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.hasValidArtworkUrl
import com.grayvines.roche.model.isLikelySmallFaviconUrl
import com.grayvines.roche.model.resolveFeedFullCoverUrl
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes

private val PodcastArtworkFallbackBg = Color(0xFF1A242D)
private val VideoDurationBadgeScrim = Color(0xD9000000)

@Composable
internal fun EntrySourceMetadataRow(
    entry: InboxEntry,
    modifier: Modifier = Modifier,
    showUnreadDot: Boolean = false,
    unreadDotTestTag: String? = null,
    showStarDot: Boolean = false,
    faviconSize: Dp = 14.dp,
    feedLabelFontSize: TextUnit = 11.sp,
    emphasizeFeedTitleWhenUnread: Boolean = false,
    trailingMetaText: String? = null,
    trailingMetaFontSize: TextUnit = 11.sp,
    trailingBadge: String? = null,
    trailingBadgeColor: Color? = null,
    showOfflineIndicator: Boolean = false,
) {
    val colors = LocalRocheColors.current
    val hasBadge = trailingBadge != null
    Row(
        modifier = if (hasBadge) modifier.fillMaxWidth() else modifier,
        horizontalArrangement =
            if (hasBadge) Arrangement.SpaceBetween else Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        EntrySourceLeadingCluster(
            entry = entry,
            showUnreadDot = showUnreadDot,
            unreadDotTestTag = unreadDotTestTag,
            showStarDot = showStarDot,
            faviconSize = faviconSize,
            feedLabelFontSize = feedLabelFontSize,
            emphasizeFeedTitleWhenUnread = emphasizeFeedTitleWhenUnread,
            trailingMetaText = trailingMetaText,
            trailingMetaFontSize = trailingMetaFontSize,
            showOfflineIndicator = showOfflineIndicator,
            modifier = if (hasBadge) Modifier.weight(1f).padding(end = 8.dp) else Modifier,
        )
        if (trailingBadge != null) {
            Text(
                text = trailingBadge,
                color = trailingBadgeColor ?: colors.accentVerdigris,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun EntrySourceLeadingCluster(
    entry: InboxEntry,
    showUnreadDot: Boolean,
    unreadDotTestTag: String?,
    showStarDot: Boolean,
    faviconSize: Dp,
    feedLabelFontSize: TextUnit,
    emphasizeFeedTitleWhenUnread: Boolean,
    trailingMetaText: String?,
    trailingMetaFontSize: TextUnit,
    showOfflineIndicator: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val highlightFeed = emphasizeFeedTitleWhenUnread && entry.isNew
    val cleanFeedTitle = remember(entry.feedTitle) { stripInlineMathDelimiters(entry.feedTitle) }
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        EntryLeadingStatusDots(
            entry = entry,
            showUnreadDot = showUnreadDot,
            unreadDotTestTag = unreadDotTestTag,
            showStarDot = showStarDot,
        )
        val faviconCandidates =
            remember(entry.feedThumbnailUrl, entry.feedSiteUrl, entry.feedUrl, entry.url) {
                entry.faviconCandidates
            }
        val displayDomain = remember(entry.url) { entry.displayDomain }
        SiteFaviconBadge(
            faviconCandidates = faviconCandidates,
            domain = displayDomain,
            title = cleanFeedTitle,
            size = faviconSize,
        )
        Text(
            text = cleanFeedTitle,
            color = if (highlightFeed) colors.textPrimary else colors.textSecondary,
            fontSize = feedLabelFontSize,
            fontWeight = if (highlightFeed) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        EntryTrailingMetaAndOffline(
            trailingMetaText = trailingMetaText,
            trailingMetaFontSize = trailingMetaFontSize,
            showOfflineBadge = showOfflineIndicator && entry.isCachedOffline,
        )
    }
}

@Composable
private fun EntryLeadingStatusDots(
    entry: InboxEntry,
    showUnreadDot: Boolean,
    unreadDotTestTag: String?,
    showStarDot: Boolean,
) {
    val colors = LocalRocheColors.current
    if (showUnreadDot && entry.isNew) {
        EntryUnreadDot(testTag = unreadDotTestTag)
    }
    if (showStarDot && entry.isFavorite) {
        Box(
            modifier =
                Modifier.size(6.dp)
                    .clip(CircleShape)
                    .background(colors.accentEcru)
                    .semantics { contentDescription = "Starred" }
                    .testTag("compact_star_dot_${entry.id}")
        )
    }
}

@Composable
private fun EntryTrailingMetaAndOffline(
    trailingMetaText: String?,
    trailingMetaFontSize: TextUnit,
    showOfflineBadge: Boolean,
) {
    val colors = LocalRocheColors.current
    if (trailingMetaText != null) {
        Text(
            text = trailingMetaText,
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = trailingMetaFontSize,
            maxLines = 1,
        )
    }
    if (showOfflineBadge) {
        Text(
            text = "↓",
            color = colors.accentVerdigris,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            modifier = Modifier.semantics { contentDescription = "Cached offline" },
        )
    }
}

@Composable
internal fun CompactStarAndArchiveButtons(
    entry: InboxEntry,
    tagPrefix: String,
    onToggleStar: () -> Unit,
    onToggleArchive: () -> Unit,
    outlined: Boolean = true,
) {
    val colors = LocalRocheColors.current
    val starTint = if (entry.isFavorite) colors.accentEcru else colors.textSecondary
    val starDesc = if (entry.isFavorite) "Remove Star" else "Star Entry"
    val dismissDesc = if (entry.isDismissed) "Mark New" else "Dismiss Entry"

    Row(horizontalArrangement = Arrangement.spacedBy(if (outlined) 6.dp else 0.dp)) {
        RocheIconActionButton(
            contentDescription = starDesc,
            outlined = outlined,
            onClick = onToggleStar,
            modifier = Modifier.testTag("${tagPrefix}_star_btn"),
        ) {
            StarIcon(tint = starTint, isStarred = entry.isFavorite, size = 16.dp)
        }
        RocheIconActionButton(
            contentDescription = dismissDesc,
            outlined = outlined,
            onClick = onToggleArchive,
            modifier = Modifier.testTag("${tagPrefix}_archive_btn"),
        ) {
            DismissIcon(
                tint = colors.textSecondary,
                isDismissed = entry.isDismissed,
                size = 16.dp,
            )
        }
    }
}

@Composable
private fun EntryUnreadDot(testTag: String?) {
    val colors = LocalRocheColors.current
    val dotMod =
        Modifier.size(6.dp).clip(CircleShape).background(colors.accentBlue).let { base ->
            if (testTag != null) base.testTag(testTag) else base
        }
    Box(modifier = dotMod)
}

internal fun resolvePodcastArtworkFallbackUrl(entry: InboxEntry): String? =
    entry.effectiveThumbnailUrl ?: resolvePodcastFeedCoverFallback(entry)

@Composable
internal fun PodcastArtworkBox(
    entry: InboxEntry,
    size: Dp,
    cornerRadius: Dp,
    modifier: Modifier = Modifier,
    artworkOverrideUrl: String? = null,
    targetSizePx: Int = TARGET_THUMBNAIL_PX,
    filterQuality: FilterQuality = FilterQuality.Low,
    showBorder: Boolean = true,
    content: @Composable BoxScope.() -> Unit = {},
) {
    PodcastArtworkBox(
        entry = entry,
        modifier = modifier.size(size),
        cornerRadius = cornerRadius,
        artworkOverrideUrl = artworkOverrideUrl,
        targetSizePx = targetSizePx,
        filterQuality = filterQuality,
        showBorder = showBorder,
        content = content,
    )
}

@Composable
internal fun PodcastArtworkBox(
    entry: InboxEntry,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 0.dp,
    artworkOverrideUrl: String? = null,
    targetSizePx: Int = TARGET_THUMBNAIL_PX,
    filterQuality: FilterQuality = FilterQuality.Low,
    showBorder: Boolean = true,
    content: @Composable BoxScope.() -> Unit = {},
) {
    val colors = LocalRocheColors.current
    val shape = if (cornerRadius > 0.dp) RoundedCornerShape(cornerRadius) else RectangleShape
    val safeOverrideUrl = remember(artworkOverrideUrl) { sanitizePublicHttpUrl(artworkOverrideUrl) }
    val episodeFallbackUrl =
        remember(
            entry.thumbnailUrl,
            entry.contentHtml,
            entry.url,
            entry.feedThumbnailUrl,
            entry.entryKind,
        ) {
            resolvePodcastArtworkFallbackUrl(entry)
        }
    val artworkModels =
        remember(safeOverrideUrl, entry.thumbnailMediaId, episodeFallbackUrl, entry.id) {
            buildEntryImageModels(
                leadingPublicUrls = listOf(safeOverrideUrl),
                serverMediaId = entry.thumbnailMediaId,
                fallbackPublicUrls = listOf(episodeFallbackUrl),
                offlineItemId = entry.id,
            )
        }
    val painter =
        rememberFallbackImagePainter(
            models = artworkModels,
            targetSizePx = targetSizePx,
            filterQuality = filterQuality,
        )
    val borderModifier = if (showBorder) Modifier.border(1.dp, colors.border, shape) else Modifier
    Box(modifier = modifier.clip(shape).background(PodcastArtworkFallbackBg).then(borderModifier)) {
        if (painter != null) {
            Image(
                painter = painter,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
            )
        } else {
            Canvas(modifier = Modifier.matchParentSize()) { drawPodcastArtworkCanvas(colors) }
        }
        content()
    }
}

@Composable
internal fun EntryLandscapeThumbnail(
    entry: InboxEntry,
    width: Dp,
    modifier: Modifier = Modifier,
    height: Dp? = null,
    minHeight: Dp = 48.dp,
    cornerRadius: Dp = 0.dp,
    showBorder: Boolean = false,
    showDurationBadge: Boolean = true,
    deArrow: DeArrowUiResult? = null,
) {
    val colors = LocalRocheColors.current
    val shape = if (cornerRadius > 0.dp) RoundedCornerShape(cornerRadius) else RectangleShape
    val resolvedDeArrow = deArrow ?: rememberInboxEntryDeArrow(entry)
    val painter = rememberLandscapeThumbnailPainter(entry = entry, deArrow = resolvedDeArrow)
    val borderModifier = if (showBorder) Modifier.border(1.dp, colors.border, shape) else Modifier
    val videoDuration = entry.duration?.trim()?.takeIf { entry.isVideo && it.isNotEmpty() }
    val isAudioPlaceholder = painter == null && entry.usesAudioPlaceholder()
    val boxBg = if (isAudioPlaceholder) PodcastArtworkFallbackBg else colors.surfaceElevated
    Box(
        modifier =
            modifier
                .landscapeThumbnailSize(width = width, height = height, minHeight = minHeight)
                .clip(shape)
                .background(boxBg)
                .then(borderModifier)
    ) {
        EntryLandscapeThumbnailArtwork(
            painter = painter,
            isAudioPlaceholder = isAudioPlaceholder,
            modifier = Modifier.matchParentSize(),
        )
        if (showDurationBadge && videoDuration != null) {
            VideoDurationOverlayBadge(
                videoDuration = videoDuration,
                entryId = entry.id,
                modifier = Modifier.align(Alignment.BottomEnd),
            )
        }
    }
}

private fun Modifier.landscapeThumbnailSize(width: Dp, height: Dp?, minHeight: Dp): Modifier =
    if (height != null) {
        this.size(width = width, height = height)
    } else {
        this.width(width).fillMaxHeight().heightIn(min = minHeight)
    }

@Composable
private fun EntryLandscapeThumbnailArtwork(
    painter: Painter?,
    isAudioPlaceholder: Boolean,
    modifier: Modifier = Modifier,
) {
    if (painter != null) {
        Image(
            painter = painter,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier,
        )
    } else {
        EntryLandscapeThumbnailPlaceholder(
            isAudioPlaceholder = isAudioPlaceholder,
            modifier = modifier,
        )
    }
}

@Composable
private fun rememberLandscapeThumbnailPainter(
    entry: InboxEntry,
    deArrow: DeArrowUiResult,
): Painter? {
    val podcastFeedArt =
        remember(entry.entryKind, entry.contentType, entry.feedThumbnailUrl) {
            resolvePodcastFeedCoverFallback(entry)
        }
    val primaryUrl = deArrow.primaryThumbnailUrl ?: podcastFeedArt
    val fallbackUrl = deArrow.fallbackThumbnailUrl ?: podcastFeedArt?.takeIf { it != primaryUrl }
    val secondaryFallbackUrl = podcastFeedArt?.takeIf { it != primaryUrl && it != fallbackUrl }
    return rememberEntryThumbnailPainter(
        serverMediaId = entry.thumbnailMediaId,
        thumbnailUrl = primaryUrl,
        fallbackThumbnailUrl = fallbackUrl,
        secondaryFallbackThumbnailUrl = secondaryFallbackUrl,
        preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
        offlineItemId = entry.id,
    )
}

@Composable
private fun EntryLandscapeThumbnailPlaceholder(
    isAudioPlaceholder: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val landscapePath = remember { Path() }
    Canvas(modifier = modifier) {
        if (isAudioPlaceholder) {
            drawPodcastArtworkCanvas(colors)
        } else {
            drawArticleImagePlaceholder(colors, landscapePath)
        }
    }
}

private fun InboxEntry.usesAudioPlaceholder(): Boolean =
    isPlayableAudio || isPodcastEpisode || contentType == ContentType.AUDIO

internal fun resolvePodcastFeedCoverFallback(entry: InboxEntry): String? {
    if (!entry.isPodcastEpisode) return null
    return entry.feedThumbnailUrl?.trim()?.takeIf {
        isHttpsUrl(it) &&
            isSyncablePublicUrl(it) &&
            !isNonThumbnailUrl(it) &&
            !isLikelySmallFaviconUrl(it)
    }
}

@Composable
internal fun FeedListAvatar(
    feed: FeedItem,
    coverSize: Dp,
    modifier: Modifier = Modifier,
    fallbackFaviconSize: Dp = coverSize,
) {
    val cleanTitle = remember(feed.title) { stripInlineMathDelimiters(feed.title) }
    val coverUrl = remember(feed.feedType, feed.thumbnailUrl) { resolveFeedFullCoverUrl(feed) }
    FeedListAvatar(
        feedType = feed.feedType,
        coverUrl = coverUrl,
        faviconCandidates = feed.faviconCandidates,
        domain = feed.displayDomain,
        title = cleanTitle,
        coverSize = coverSize,
        modifier = modifier,
        fallbackFaviconSize = fallbackFaviconSize,
    )
}

@Composable
internal fun FeedListAvatar(
    feedType: FeedType,
    coverUrl: String?,
    faviconCandidates: List<String>,
    domain: String,
    title: String,
    coverSize: Dp,
    modifier: Modifier = Modifier,
    fallbackFaviconSize: Dp = coverSize,
) {
    val colors = LocalRocheColors.current
    val validCoverUrl =
        remember(feedType, coverUrl) {
            if (feedType == FeedType.PODCAST || feedType == FeedType.YOUTUBE) {
                coverUrl?.trim()?.takeIf(::hasValidArtworkUrl)
            } else {
                null
            }
        }
    val painter = validCoverUrl?.let { rememberEntryThumbnailPainter(thumbnailUrl = it) }
    if (painter != null) {
        val shape = RocheShapes.Small
        Image(
            painter = painter,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier =
                modifier
                    .size(coverSize)
                    .clip(shape)
                    .background(colors.surfaceElevated)
                    .border(1.dp, colors.border, shape),
        )
    } else {
        SiteFaviconBadge(
            faviconCandidates = faviconCandidates,
            domain = domain,
            title = title,
            feedType = feedType,
            size = fallbackFaviconSize,
            modifier = modifier,
        )
    }
}

@Composable
private fun VideoDurationOverlayBadge(
    videoDuration: String,
    entryId: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = videoDuration,
        color = Color.White,
        fontFamily = FontFamily.Monospace,
        fontSize = 9.5.sp,
        lineHeight = 11.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        modifier =
            modifier
                .padding(3.dp)
                .clip(RocheShapes.Pill)
                .background(VideoDurationBadgeScrim)
                .padding(horizontal = 4.dp, vertical = 1.dp)
                .testTag("video_duration_badge_$entryId"),
    )
}
