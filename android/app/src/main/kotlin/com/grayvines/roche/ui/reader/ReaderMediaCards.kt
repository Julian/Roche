@file:Suppress("MagicNumber")

package com.grayvines.roche.ui.reader

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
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
import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.formatAudioDurationEstimate
import com.grayvines.roche.core.isArxivPaperUrl
import com.grayvines.roche.core.isLocalPdfUrl
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.media.OfflineDownloadProgress
import com.grayvines.roche.media.RocheImageModel
import com.grayvines.roche.media.TARGET_INLINE_IMAGE_PX
import com.grayvines.roche.media.buildEntryImageModels
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.playback.PodcastPlayerState
import com.grayvines.roche.playback.smarttube.shouldCastVideoToSmartTube
import com.grayvines.roche.ui.components.DeArrowToggleButton
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.OfflineDownloadCancelPill
import com.grayvines.roche.ui.components.OfflineDownloadLinearBar
import com.grayvines.roche.ui.components.OfflineDownloadRingIndicator
import com.grayvines.roche.ui.components.PlayPauseIcon
import com.grayvines.roche.ui.components.PodcastArtworkBox
import com.grayvines.roche.ui.components.RocheActionPillVisual
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheHairlineDivider
import com.grayvines.roche.ui.components.RocheInlineActionCue
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.formatCompactDownloadActionLabel
import com.grayvines.roche.ui.components.formatOfflineDownloadStatusLabel
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.components.rememberFallbackImagePainter
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheCornerRadius
import com.grayvines.roche.ui.theme.RocheShapes

internal fun isPdfLikeEntry(entry: InboxEntry): Boolean =
    when (entry.contentType) {
        ContentType.PDF -> {
            true
        }
        ContentType.EPUB -> {
            false
        }
        else -> {
            val cleanUrl = entry.url.trim()
            val pathWithoutQuery = cleanUrl.substringBefore('?').substringBefore('#')
            val hasPdfUrl =
                isLocalPdfUrl(cleanUrl) ||
                    isArxivPaperUrl(cleanUrl) ||
                    pathWithoutQuery.endsWith(".pdf", ignoreCase = true)
            cleanUrl.isNotEmpty() && hasPdfUrl
        }
    }

internal fun resolveVideoHeroThumbnailUrl(entry: InboxEntry): String? =
    entry.effectiveThumbnailUrl ?: youtubeFallbackThumbnailUrl(entry.url)

internal fun youtubeFallbackThumbnailUrl(url: String): String? =
    extractYoutubeVideoId(url)
        ?.takeIf { it.length == YOUTUBE_STANDARD_VIDEO_ID_LENGTH }
        ?.let { videoId -> "https://i.ytimg.com/vi/$videoId/hqdefault.jpg" }

@Composable
internal fun ReaderVideoHeroCard(
    entry: InboxEntry,
    onWatchExternal: (String) -> Unit,
    onMarkFinished: () -> Unit,
    modifier: Modifier = Modifier,
    isPrimaryTitleYouTube: Boolean = true,
    onUnfinish: () -> Unit = {},
    isSmartTubeConnected: Boolean = false,
    onQueueOnSmartTube: (() -> Unit)? = null,
) {
    val externalUrl = entry.url.takeIf { it.isNotBlank() }
    val canCastYoutube =
        externalUrl != null &&
            shouldCastVideoToSmartTube(isSmartTubeConnected, externalUrl, entry.entryKind)
    val baseHeroUrl = resolveVideoHeroThumbnailUrl(entry)
    val deArrow =
        rememberDeArrowUi(
            url = entry.url,
            originalTitle = entry.title,
            originalThumbnailUrl = baseHeroUrl,
        )
    val canToggleDeArrow =
        isPrimaryTitleYouTube && deArrow.hasTitleOverride || deArrow.hasThumbnailOverride
    Column(
        modifier = modifier.fillMaxWidth().testTag("reader_video_hero_card"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        VideoHeroThumbnailSurface(
            entry = entry,
            displayTitle = deArrow.displayTitle,
            primaryThumbnailUrl = deArrow.primaryThumbnailUrl,
            fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
            externalUrl = externalUrl,
            canCastYoutube = canCastYoutube,
            onWatchExternal = onWatchExternal,
        )
        VideoHeroActionRow(
            entry = entry,
            externalUrl = externalUrl,
            canCastYoutube = canCastYoutube,
            onWatchExternal = onWatchExternal,
            onQueueOnSmartTube = onQueueOnSmartTube,
            onMarkFinished = onMarkFinished,
            onUnfinish = onUnfinish,
            deArrowShowingOriginal = deArrow.isShowingOriginal,
            onToggleDeArrowOriginal = if (canToggleDeArrow) deArrow.onToggleShowOriginal else null,
        )
    }
}

@Composable
private fun VideoHeroThumbnailSurface(
    entry: InboxEntry,
    displayTitle: String,
    primaryThumbnailUrl: String?,
    fallbackThumbnailUrl: String?,
    externalUrl: String?,
    canCastYoutube: Boolean,
    onWatchExternal: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val heroModels =
        rememberVideoHeroImageModels(
            entry = entry,
            primaryThumbnailUrl = primaryThumbnailUrl,
            fallbackThumbnailUrl = fallbackThumbnailUrl,
        )
    val heroPainter =
        rememberFallbackImagePainter(models = heroModels, targetSizePx = TARGET_INLINE_IMAGE_PX)
    val shape = RocheShapes.Artwork
    val cleanTitle = remember(displayTitle) { stripInlineMathDelimiters(displayTitle) }
    val clickModifier =
        if (externalUrl != null) {
            val desc =
                if (canCastYoutube) {
                    "Cast video to TV: $cleanTitle"
                } else {
                    "Watch video: $cleanTitle"
                }
            Modifier.clickable { onWatchExternal(externalUrl) }
                .semantics {
                    role = Role.Button
                    contentDescription = desc
                }
        } else {
            Modifier
        }

    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.fillMaxWidth()
                .aspectRatio(VIDEO_HERO_ASPECT_RATIO)
                .clip(shape)
                .background(VIDEO_HERO_BG)
                .border(1.dp, colors.border, shape)
                .then(clickModifier),
    ) {
        if (heroPainter != null) {
            Image(
                painter = heroPainter,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            VideoHeroPlaceholderBackdrop()
        }
        VideoHeroOverlayBadges(duration = entry.duration)
    }
}

@Composable
private fun rememberVideoHeroImageModels(
    entry: InboxEntry,
    primaryThumbnailUrl: String?,
    fallbackThumbnailUrl: String?,
): List<RocheImageModel> =
    remember(primaryThumbnailUrl, fallbackThumbnailUrl, entry.thumbnailMediaId, entry.id) {
        buildEntryImageModels(
            leadingPublicUrls = listOf(primaryThumbnailUrl, fallbackThumbnailUrl),
            serverMediaId = entry.thumbnailMediaId,
            offlineItemId = entry.id,
        )
    }

@Composable
private fun androidx.compose.foundation.layout.BoxScope.VideoHeroOverlayBadges(duration: String?) {
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.size(56.dp)
                .clip(CircleShape)
                .background(VIDEO_PLAY_SCRIM)
                .border(1.5.dp, VIDEO_PLAY_RING, CircleShape),
    ) {
        PlayPauseIcon(isPlaying = false, tint = VIDEO_LIGHT_INK, size = 24.dp)
    }
    duration
        ?.takeIf { it.isNotBlank() }
        ?.let { cleanDuration ->
            Text(
                text = cleanDuration,
                color = VIDEO_LIGHT_INK,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                modifier =
                    Modifier.align(Alignment.BottomEnd)
                        .padding(10.dp)
                        .clip(RocheShapes.Pill)
                        .background(VIDEO_BADGE_SCRIM)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
}

@Composable
private fun VideoHeroPlaceholderBackdrop() {
    val colors = LocalRocheColors.current
    val wavePath = remember { Path() }
    Canvas(modifier = Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        wavePath.rewind()
        wavePath.moveTo(0f, h * 0.72f)
        wavePath.lineTo(w * 0.22f, h * 0.56f)
        wavePath.lineTo(w * 0.42f, h * 0.66f)
        wavePath.lineTo(w * 0.64f, h * 0.36f)
        wavePath.lineTo(w * 0.84f, h * 0.48f)
        wavePath.lineTo(w, h * 0.28f)
        drawPath(
            path = wavePath,
            color = colors.accentVerdigris.copy(alpha = 0.42f),
            style = Stroke(width = 3.5f, cap = StrokeCap.Round),
        )
        drawCircle(
            color = colors.accentIndianRed.copy(alpha = 0.22f),
            radius = h * 0.28f,
            center = Offset(w * 0.5f, h * 0.5f),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VideoHeroActionRow(
    entry: InboxEntry,
    externalUrl: String?,
    canCastYoutube: Boolean,
    onWatchExternal: (String) -> Unit,
    onQueueOnSmartTube: (() -> Unit)?,
    onMarkFinished: () -> Unit,
    onUnfinish: () -> Unit,
    deArrowShowingOriginal: Boolean,
    onToggleDeArrowOriginal: (() -> Unit)?,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        VideoHeroWatchButtons(
            externalUrl = externalUrl,
            canCastYoutube = canCastYoutube,
            onWatchExternal = onWatchExternal,
            onQueueOnSmartTube = onQueueOnSmartTube,
        )
        VideoHeroStatusButtons(
            entry = entry,
            hasExternalUrl = externalUrl != null,
            onMarkFinished = onMarkFinished,
            onUnfinish = onUnfinish,
        )
        if (onToggleDeArrowOriginal != null) {
            DeArrowToggleButton(
                isShowingOriginal = deArrowShowingOriginal,
                onToggle = onToggleDeArrowOriginal,
                testTag = "reader_dearrow_toggle_btn",
            )
        }
    }
}

@Composable
private fun VideoHeroWatchButtons(
    externalUrl: String?,
    canCastYoutube: Boolean,
    onWatchExternal: (String) -> Unit,
    onQueueOnSmartTube: (() -> Unit)?,
) {
    if (externalUrl == null) return
    HeaderActionButton(
        label = if (canCastYoutube) "Cast to TV" else "Watch Video ↗",
        style = RocheButtonStyle.PRIMARY,
        onClick = { onWatchExternal(externalUrl) },
        modifier = Modifier.testTag("reader_watch_video_btn"),
    )
    if (canCastYoutube && onQueueOnSmartTube != null) {
        HeaderActionButton(
            label = "Queue on TV",
            style = RocheButtonStyle.SECONDARY,
            onClick = onQueueOnSmartTube,
            modifier = Modifier.testTag("reader_queue_smarttube_btn"),
        )
    }
}

@Composable
private fun VideoHeroStatusButtons(
    entry: InboxEntry,
    hasExternalUrl: Boolean,
    onMarkFinished: () -> Unit,
    onUnfinish: () -> Unit,
) {
    if (entry.isFinished) {
        HeaderActionButton(
            label = "Undo Finished",
            style = RocheButtonStyle.SECONDARY,
            onClick = onUnfinish,
            modifier = Modifier.testTag("reader_video_unfinish_btn"),
        )
    } else {
        val style = if (hasExternalUrl) RocheButtonStyle.SECONDARY else RocheButtonStyle.PRIMARY
        HeaderActionButton(
            label = "✓ Finished",
            style = style,
            onClick = onMarkFinished,
            modifier = Modifier.testTag("reader_video_finished_btn"),
        )
    }
}

@Composable
internal fun ReaderUncachedPdfCard(
    externalUrl: String?,
    isDownloading: Boolean,
    onDownloadPdf: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
    downloadProgress: OfflineDownloadProgress? = null,
    onCancelDownloadPdf: (() -> Unit)? = null,
    canFetchFullPaper: Boolean = false,
    onFetchFullPaper: (() -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    RocheSurfaceCard(modifier = modifier.fillMaxWidth().testTag("reader_uncached_pdf_card")) {
        Column(modifier = Modifier.fillMaxWidth()) {
            ReaderUncachedPdfDownloadArea(
                isDownloading = isDownloading,
                downloadProgress = downloadProgress,
                onDownloadPdf = onDownloadPdf,
                onCancelDownloadPdf = onCancelDownloadPdf,
            )
            if (canFetchFullPaper && onFetchFullPaper != null) {
                HorizontalDivider(color = colors.border, thickness = 1.dp)
                ReaderUncachedPdfLinkRow(
                    subtitle = "Try official arXiv HTML",
                    cueLabel = "Fetch Full Paper",
                    clickLabel = "Fetch full paper HTML",
                    onClick = onFetchFullPaper,
                    modifier = Modifier.testTag("reader_fetch_full_paper_btn"),
                )
            }
            if (!externalUrl.isNullOrBlank()) {
                HorizontalDivider(color = colors.border, thickness = 1.dp)
                ReaderUncachedPdfLinkRow(
                    subtitle = "Open in browser instead",
                    cueLabel = "Original ↗",
                    clickLabel = "Open original PDF",
                    onClick = { onOpenExternalUrl(externalUrl) },
                )
            }
        }
    }
}

@Composable
private fun ReaderUncachedPdfLinkRow(
    subtitle: String,
    cueLabel: String,
    clickLabel: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClickLabel = clickLabel, onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = subtitle,
            color = colors.textSecondary,
            fontSize = 12.5.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        RocheInlineActionCue(label = cueLabel, clearSemantics = true)
    }
}

@Composable
private fun ReaderUncachedPdfDownloadArea(
    isDownloading: Boolean,
    downloadProgress: OfflineDownloadProgress?,
    onDownloadPdf: () -> Unit,
    onCancelDownloadPdf: (() -> Unit)?,
) {
    val colors = LocalRocheColors.current
    val clickMod =
        if (isDownloading) {
            Modifier
        } else {
            Modifier.clickable(
                    role = Role.Button,
                    onClickLabel = "Download PDF to read in-app",
                    onClick = onDownloadPdf,
                )
                .testTag("reader_download_pdf_btn")
        }
    Column(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).then(clickMod).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "Download the PDF to read and zoom pages in-app.",
            color = colors.textSecondary,
            fontSize = 13.5.sp,
            lineHeight = 19.sp,
        )
        ReaderUncachedPdfActionPill(
            isDownloading = isDownloading,
            downloadProgress = downloadProgress,
            onCancelDownloadPdf = onCancelDownloadPdf,
        )
    }
}

@Composable
private fun ReaderUncachedPdfActionPill(
    isDownloading: Boolean,
    downloadProgress: OfflineDownloadProgress?,
    onCancelDownloadPdf: (() -> Unit)?,
) {
    val colors = LocalRocheColors.current
    if (isDownloading) {
        val statusLabel =
            formatOfflineDownloadStatusLabel(progress = downloadProgress, verb = "Downloading PDF")
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier =
                Modifier.fillMaxWidth()
                    .clip(RocheShapes.Control)
                    .background(colors.accentBlueFilled.copy(alpha = 0.14f))
                    .border(1.dp, colors.accentBlue.copy(alpha = 0.45f), RocheShapes.Control)
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .testTag("reader_downloading_pdf_indicator"),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                OfflineDownloadRingIndicator(
                    progress = downloadProgress,
                    size = 14.dp,
                    strokeWidth = 2.dp,
                )
                Text(
                    text = statusLabel,
                    color = colors.textPrimary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (onCancelDownloadPdf != null) {
                    HeaderActionButton(
                        label = "Cancel",
                        contentDescription = "Cancel PDF download",
                        style = RocheButtonStyle.SECONDARY,
                        horizontalPadding = 10.dp,
                        onClick = onCancelDownloadPdf,
                        modifier = Modifier.testTag("reader_cancel_pdf_download_btn"),
                    )
                }
            }
            OfflineDownloadLinearBar(progress = downloadProgress)
        }
    } else {
        RocheActionPillVisual(
            label = "Download PDF to read in-app",
            style = RocheButtonStyle.PRIMARY,
            clearSemantics = true,
        )
    }
}

@Composable
internal fun ReaderAudioPlayerCard(
    entry: InboxEntry,
    playerState: PodcastPlayerState?,
    isDownloadingOffline: Boolean,
    isInAudioUpNext: Boolean,
    onTogglePlay: () -> Unit,
    onOpenPlayer: () -> Unit,
    onToggleOffline: () -> Unit,
    onPlayNext: () -> Unit,
    onToggleAudioUpNext: () -> Unit,
    modifier: Modifier = Modifier,
    downloadProgress: OfflineDownloadProgress? = null,
    onCancelOffline: (() -> Unit)? = null,
    transcriptUrl: String? = null,
    onOpenExternalUrl: (String) -> Unit = {},
) {
    val isCurrent = playerState != null && playerState.currentEntryId == entry.id
    val isPlaying = isCurrent && playerState.isPlaying
    val heading = if (entry.isPodcastEpisode) "Podcast episode" else "Audio version"
    val subtitle = resolveReaderAudioSubtitle(entry, playerState, isCurrent)
    RocheSurfaceCard(modifier = modifier.fillMaxWidth().testTag("reader_audio_card")) {
        Column(modifier = Modifier.fillMaxWidth()) {
            ReaderAudioPrimaryRow(
                entry = entry,
                heading = heading,
                subtitle = subtitle,
                isPlaying = isPlaying,
                onTogglePlay = onTogglePlay,
                onOpenPlayer = onOpenPlayer,
            )
            val canQueueAudio = !entry.isArchived && !entry.isFinished
            val showOfflineAction = isDownloadingOffline || !entry.isCachedOffline
            val showPlaybackStrip = canQueueAudio || isInAudioUpNext || showOfflineAction
            if (showPlaybackStrip || transcriptUrl != null) {
                RocheHairlineDivider()
                ReaderAudioQueueActionStrip(
                    canQueueAudio = canQueueAudio,
                    isInAudioUpNext = isInAudioUpNext,
                    isDownloadingOffline = isDownloadingOffline,
                    downloadProgress = downloadProgress,
                    isCachedOffline = entry.isCachedOffline,
                    transcriptUrl = transcriptUrl,
                    onPlayNext = onPlayNext,
                    onToggleAudioUpNext = onToggleAudioUpNext,
                    onToggleOffline = onToggleOffline,
                    onCancelOffline = onCancelOffline,
                    onOpenExternalUrl = onOpenExternalUrl,
                )
            }
        }
    }
}

@Composable
private fun ReaderAudioPrimaryRow(
    entry: InboxEntry,
    heading: String,
    subtitle: String,
    isPlaying: Boolean,
    onTogglePlay: () -> Unit,
    onOpenPlayer: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ReaderAudioOpenPlayerTarget(
            entry = entry,
            heading = heading,
            subtitle = subtitle,
            onOpenPlayer = onOpenPlayer,
            modifier = Modifier.weight(1f),
        )
        ReaderAudioPlayButton(isPlaying = isPlaying, onClick = onTogglePlay)
    }
}

@Composable
private fun ReaderAudioOpenPlayerTarget(
    entry: InboxEntry,
    heading: String,
    subtitle: String,
    onOpenPlayer: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier =
            modifier
                .heightIn(min = 56.dp)
                .clickable(
                    role = Role.Button,
                    onClickLabel = "Open player",
                    onClick = onOpenPlayer,
                )
                .padding(start = 12.dp, top = 10.dp, bottom = 10.dp, end = 6.dp)
                .testTag("reader_open_player_btn"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PodcastArtworkBox(
            entry = entry,
            size = 52.dp,
            cornerRadius = RocheCornerRadius.Small,
            modifier = Modifier.testTag("reader_audio_artwork"),
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = heading,
                color = colors.textPrimary,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = "›",
            color = colors.textMuted,
            fontSize = 18.sp,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReaderAudioQueueActionStrip(
    canQueueAudio: Boolean,
    isInAudioUpNext: Boolean,
    isDownloadingOffline: Boolean,
    downloadProgress: OfflineDownloadProgress?,
    isCachedOffline: Boolean,
    transcriptUrl: String?,
    onPlayNext: () -> Unit,
    onToggleAudioUpNext: () -> Unit,
    onToggleOffline: () -> Unit,
    onCancelOffline: (() -> Unit)?,
    onOpenExternalUrl: (String) -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        if (canQueueAudio) {
            HeaderActionButton(
                label = "Play Next",
                style = RocheButtonStyle.SECONDARY,
                horizontalPadding = 12.dp,
                onClick = onPlayNext,
                modifier = Modifier.testTag("reader_audio_play_next_btn"),
            )
        }
        if (canQueueAudio || isInAudioUpNext) {
            ReaderAudioUpNextChip(
                isInAudioUpNext = isInAudioUpNext,
                onToggleAudioUpNext = onToggleAudioUpNext,
            )
        }
        ReaderAudioOfflineActionChip(
            isDownloadingOffline = isDownloadingOffline,
            downloadProgress = downloadProgress,
            isCachedOffline = isCachedOffline,
            onToggleOffline = onToggleOffline,
            onCancelOffline = onCancelOffline,
        )
        if (transcriptUrl != null) {
            HeaderActionButton(
                label = "Transcript ↗",
                contentDescription = "Open transcript in browser",
                style = RocheButtonStyle.SECONDARY,
                horizontalPadding = 12.dp,
                onClick = { onOpenExternalUrl(transcriptUrl) },
                modifier = Modifier.testTag("reader_audio_transcript_btn"),
            )
        }
    }
}

@Composable
private fun ReaderAudioUpNextChip(
    isInAudioUpNext: Boolean,
    onToggleAudioUpNext: () -> Unit,
) {
    HeaderActionButton(
        label = if (isInAudioUpNext) "In Up Next ✓" else "+ Up Next",
        contentDescription =
            if (isInAudioUpNext) "Remove from Audio Up Next" else "Add to Audio Up Next",
        style = if (isInAudioUpNext) RocheButtonStyle.PRIMARY else RocheButtonStyle.SECONDARY,
        horizontalPadding = 12.dp,
        onClick = onToggleAudioUpNext,
        modifier = Modifier.testTag("reader_audio_up_next_btn"),
    )
}

@Composable
private fun ReaderAudioOfflineActionChip(
    isDownloadingOffline: Boolean,
    downloadProgress: OfflineDownloadProgress?,
    isCachedOffline: Boolean,
    onToggleOffline: () -> Unit,
    onCancelOffline: (() -> Unit)?,
) {
    if (isDownloadingOffline) {
        ReaderAudioDownloadingChip(
            downloadProgress = downloadProgress,
            onCancelOffline = onCancelOffline,
        )
    } else if (!isCachedOffline) {
        HeaderActionButton(
            label = "Save",
            style = RocheButtonStyle.SECONDARY,
            horizontalPadding = 12.dp,
            onClick = onToggleOffline,
            modifier = Modifier.testTag("reader_audio_offline_btn"),
        )
    }
}

@Composable
private fun ReaderAudioDownloadingChip(
    downloadProgress: OfflineDownloadProgress?,
    onCancelOffline: (() -> Unit)?,
) {
    OfflineDownloadCancelPill(
        progress = downloadProgress,
        label = formatCompactDownloadActionLabel(downloadProgress),
        onCancel = onCancelOffline,
        shape = RocheShapes.Control,
        horizontalPadding = 10.dp,
        verticalPadding = 6.dp,
        minVisualHeight = 34.dp,
        spacing = 6.dp,
        modifier = Modifier.testTag("reader_audio_saving_indicator"),
    )
}

private fun resolveReaderAudioSubtitle(
    entry: InboxEntry,
    playerState: PodcastPlayerState?,
    isCurrent: Boolean,
): String =
    if (isCurrent && playerState != null && playerState.durationMs > 0L) {
        "${playerState.formattedElapsed} · ${playerState.formattedMiniRemaining}"
    } else {
        formatAudioDurationEstimate(entry.duration)
            ?: if (entry.isCachedOffline) "Saved offline" else "Listen in player"
    }

@Composable
private fun ReaderAudioPlayButton(isPlaying: Boolean, onClick: () -> Unit) {
    val colors = LocalRocheColors.current
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.minimumInteractiveComponentSize()
                .clip(CircleShape)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    contentDescription = if (isPlaying) "Pause audio" else "Play audio"
                }
                .testTag("reader_audio_play_btn"),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(40.dp).clip(CircleShape).background(colors.accentBlueFilled),
        ) {
            PlayPauseIcon(isPlaying = isPlaying, tint = VIDEO_LIGHT_INK, size = 18.dp)
        }
    }
}

private const val YOUTUBE_STANDARD_VIDEO_ID_LENGTH = 11
private const val VIDEO_HERO_ASPECT_RATIO = 16f / 9f
private val VIDEO_HERO_BG = Color(0xFF1A2226)
private val VIDEO_PLAY_SCRIM = Color(0xCC141413)
private val VIDEO_PLAY_RING = Color(0xFFD6CEC6)
private val VIDEO_BADGE_SCRIM = Color(0xCC10100F)
private val VIDEO_LIGHT_INK = Color(0xFFE4DFDA)
