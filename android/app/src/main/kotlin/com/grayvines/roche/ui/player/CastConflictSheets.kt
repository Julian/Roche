package com.grayvines.roche.ui.player

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.core.youtubeThumbnailUrlForVideoId
import com.grayvines.roche.playback.cast.CastRemoteMediaState
import com.grayvines.roche.playback.smarttube.SmartTubePlaybackState
import com.grayvines.roche.playback.smarttube.SmartTubePlayerStatus
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.ui.components.CastConnectedIcon
import com.grayvines.roche.ui.components.CastIcon
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.RocheAlertDialog
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheModalBottomSheet
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.rememberDeArrowUiByVideoId
import com.grayvines.roche.ui.components.rememberEntryThumbnailState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

private const val LABEL_CANCEL = "Cancel"

/**
 * Confirmation dialog shown before calling `MediaRouter.selectRoute` on a Chromecast that is
 * actively running another Cast application (e.g. YouTube, Spotify, Netflix).
 */
@Composable
internal fun ChromecastBusyRouteConfirmDialog(
    deviceName: String,
    activeAppStatus: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val colors = LocalRocheColors.current
    RocheAlertDialog(
        title = "Replace playback on $deviceName?",
        onDismissRequest = onDismiss,
        text = {
            Text(
                text =
                    "$deviceName is currently running $activeAppStatus. " +
                        "Connecting Roche will stop what's playing on this device.",
                color = colors.textSecondary,
                fontSize = 14.sp,
                lineHeight = 20.sp,
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.testTag("cast_busy_confirm_replace_btn"),
            ) {
                Text(
                    text = "Connect & Replace",
                    color = colors.accentIndianRed,
                    fontWeight = FontWeight.Medium,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = LABEL_CANCEL, color = colors.textSecondary)
            }
        },
    )
}

/**
 * Action sheet shown when the user taps a YouTube video while a connected SmartTube TV is already
 * playing/paused on a different video (especially one started outside Roche).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartTubeCastConflictBottomSheet(
    deviceName: String,
    currentPlayback: SmartTubePlaybackState,
    requested: SmartTubeVideoRequest,
    onAction: (MainAction) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val currentRawTitle = currentPlayback.title.ifBlank { "Playing on TV" }
    val currentYtThumb =
        remember(currentPlayback.videoId) {
            youtubeThumbnailUrlForVideoId(currentPlayback.videoId)
        }
    val currentDeArrow =
        rememberDeArrowUiByVideoId(currentPlayback.videoId, currentRawTitle, currentYtThumb)
    val requestedVideoId = remember(requested.url) { extractYoutubeVideoId(requested.url) }
    val requestedRawTitle =
        remember(requested.title) { stripInlineMathDelimiters(requested.title).ifBlank { "Video" } }
    val requestedDeArrow = rememberDeArrowUiByVideoId(requestedVideoId, requestedRawTitle, null)
    val requestedTitle = requestedDeArrow.displayTitle.ifBlank { requestedRawTitle }

    RocheModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 10.dp)
                    .testTag("smarttube_cast_conflict_sheet"),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = "$deviceName is already playing",
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 19.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text =
                    "Casting \"$requestedTitle\" will replace what is currently playing on $deviceName.",
                color = colors.textSecondary,
                fontSize = 13.5.sp,
                lineHeight = 19.sp,
            )
            SmartTubeConflictNowPlayingCard(
                playback = currentPlayback,
                displayTitle = currentDeArrow.displayTitle,
                primaryThumb = currentDeArrow.primaryThumbnailUrl,
                fallbackThumb = currentDeArrow.fallbackThumbnailUrl,
                isDeArrowThumb = currentDeArrow.isDeArrowThumbnail,
            )
            SmartTubeConflictActions(
                requested = requested,
                onAction = onAction,
                onDismiss = onDismiss,
            )
            Spacer(modifier = Modifier.height(10.dp))
        }
    }
}

@Composable
private fun SmartTubeConflictNowPlayingCard(
    playback: SmartTubePlaybackState,
    displayTitle: String,
    primaryThumb: String?,
    fallbackThumb: String?,
    isDeArrowThumb: Boolean,
) {
    RocheSurfaceCard {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SmartTubeConflictThumbnail(
                primaryThumb = primaryThumb,
                fallbackThumb = fallbackThumb,
                isDeArrowThumb = isDeArrowThumb,
            )
            SmartTubeConflictMetadataColumn(
                playback = playback,
                displayTitle = displayTitle,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun SmartTubeConflictThumbnail(
    primaryThumb: String?,
    fallbackThumb: String?,
    isDeArrowThumb: Boolean,
) {
    val colors = LocalRocheColors.current
    val painter =
        rememberEntryThumbnailState(
                thumbnailUrl = primaryThumb,
                fallbackThumbnailUrl = fallbackThumb,
                preferPrimaryPublicUrl = isDeArrowThumb,
            )
            .painter
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.size(width = 76.dp, height = 43.dp)
                .clip(RocheShapes.Micro)
                .background(colors.background)
                .border(0.75.dp, colors.border, RocheShapes.Micro),
    ) {
        if (painter != null) {
            Image(
                painter = painter,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            CastConnectedIcon(tint = colors.accentVerdigris, size = 20.dp)
        }
    }
}

@Composable
private fun SmartTubeConflictMetadataColumn(
    playback: SmartTubePlaybackState,
    displayTitle: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val badge = resolveSmartTubeConflictBadge(playback)
    val metaLine = formatSmartTubeConflictMetaLine(playback)
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = badge,
            color = colors.accentVerdigris,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = remember(displayTitle) { formatInlineMathAnnotated(displayTitle) },
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 14.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (metaLine.isNotEmpty()) {
            Text(
                text = metaLine,
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun resolveSmartTubeConflictBadge(playback: SmartTubePlaybackState): String {
    val statusText =
        when (playback.status) {
            SmartTubePlayerStatus.PAUSED -> "Paused on TV"
            SmartTubePlayerStatus.BUFFERING -> "Loading on TV"
            else -> "Playing on TV"
        }
    return if (playback.isExternal) "$statusText · Started outside Roche" else statusText
}

private fun formatSmartTubeConflictMetaLine(playback: SmartTubePlaybackState): String =
    listOfNotNull(playback.channel.takeIf { it.isNotBlank() }, playback.formattedClockSummary)
        .joinToString(" · ")

@Composable
private fun SmartTubeConflictActions(
    requested: SmartTubeVideoRequest,
    onAction: (MainAction) -> Unit,
    onDismiss: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HeaderActionButton(
            label = "Add to TV queue",
            style = RocheButtonStyle.PRIMARY,
            onClick = {
                onDismiss()
                onAction(
                    MainAction.QueueVideoOnSmartTube(
                        url = requested.url,
                        title = requested.title,
                        entryId = requested.entryId,
                        channel = requested.channel,
                    )
                )
            },
            modifier = Modifier.fillMaxWidth().testTag("smarttube_conflict_queue_btn"),
        )
        HeaderActionButton(
            label = "Replace & play now",
            style = RocheButtonStyle.DANGER,
            onClick = { onAction(MainAction.ConfirmReplaceSmartTubeVideo(requested)) },
            modifier = Modifier.fillMaxWidth().testTag("smarttube_conflict_replace_btn"),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HeaderActionButton(
                label = "Open on phone",
                style = RocheButtonStyle.SECONDARY,
                onClick = { onAction(MainAction.OpenVideoLocally(requested.url)) },
                modifier = Modifier.weight(1f).testTag("smarttube_conflict_open_local_btn"),
            )
            HeaderActionButton(
                label = LABEL_CANCEL,
                style = RocheButtonStyle.SECONDARY,
                onClick = onDismiss,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/**
 * Action sheet shown when the user starts playing a podcast episode while connected to a Chromecast
 * that is already playing unrelated audio (e.g. from another device or app).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CastAudioConflictBottomSheet(
    deviceName: String,
    remoteMedia: CastRemoteMediaState,
    requestedEntryId: String,
    requestedTitle: String,
    openFullscreenOnConfirm: Boolean,
    onAction: (MainAction) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val cleanRequested =
        remember(requestedTitle) { stripInlineMathDelimiters(requestedTitle).ifBlank { "Episode" } }
    RocheModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 10.dp)
                    .testTag("cast_audio_conflict_sheet"),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = "$deviceName is already playing",
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 19.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text =
                    "Playing \"$cleanRequested\" on $deviceName will replace what is currently playing there.",
                color = colors.textSecondary,
                fontSize = 13.5.sp,
                lineHeight = 19.sp,
            )
            CastAudioConflictNowPlayingCard(deviceName = deviceName, remoteMedia = remoteMedia)
            CastAudioConflictActions(
                requestedEntryId = requestedEntryId,
                openFullscreenOnConfirm = openFullscreenOnConfirm,
                onAction = onAction,
                onDismiss = onDismiss,
            )
            Spacer(modifier = Modifier.height(10.dp))
        }
    }
}

@Composable
private fun CastAudioConflictNowPlayingCard(
    deviceName: String,
    remoteMedia: CastRemoteMediaState,
) {
    val colors = LocalRocheColors.current
    val statusText =
        if (remoteMedia.isPlaying) {
            "Playing on $deviceName · Started outside Roche"
        } else {
            "Paused on $deviceName · Started outside Roche"
        }
    val metaLine =
        listOfNotNull(
                remoteMedia.subtitle.takeIf { it.isNotBlank() },
                remoteMedia.formattedClockSummary,
            )
            .joinToString(" · ")
    RocheSurfaceCard {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CastAudioConflictArtwork(artworkUrl = remoteMedia.artworkUrl)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = statusText,
                    color = colors.accentBlue,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = remoteMedia.title.ifBlank { "Audio on $deviceName" },
                    color = colors.textPrimary,
                    fontFamily = currentHeadlineFontFamily(),
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (metaLine.isNotEmpty()) {
                    Text(
                        text = metaLine,
                        color = colors.textMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun CastAudioConflictArtwork(artworkUrl: String?) {
    val colors = LocalRocheColors.current
    val painter =
        rememberEntryThumbnailState(thumbnailUrl = artworkUrl, fallbackThumbnailUrl = null).painter
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.size(44.dp)
                .clip(RocheShapes.Micro)
                .background(colors.background)
                .border(0.75.dp, colors.border, RocheShapes.Micro),
    ) {
        if (painter != null) {
            Image(
                painter = painter,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            CastIcon(tint = colors.accentBlue, isConnected = true, size = 22.dp)
        }
    }
}

@Composable
private fun CastAudioConflictActions(
    requestedEntryId: String,
    openFullscreenOnConfirm: Boolean,
    onAction: (MainAction) -> Unit,
    onDismiss: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HeaderActionButton(
            label = "Play on phone (keep device playing)",
            style = RocheButtonStyle.PRIMARY,
            onClick = {
                onAction(
                    MainAction.ConfirmPlayAudioLocally(
                        entryId = requestedEntryId,
                        openFullscreen = openFullscreenOnConfirm,
                    )
                )
            },
            modifier = Modifier.fillMaxWidth().testTag("cast_audio_conflict_local_btn"),
        )
        HeaderActionButton(
            label = "Replace & cast now",
            style = RocheButtonStyle.DANGER,
            onClick = {
                onAction(
                    MainAction.ConfirmReplaceCastAudio(
                        entryId = requestedEntryId,
                        openFullscreen = openFullscreenOnConfirm,
                    )
                )
            },
            modifier = Modifier.fillMaxWidth().testTag("cast_audio_conflict_replace_btn"),
        )
        HeaderActionButton(
            label = LABEL_CANCEL,
            style = RocheButtonStyle.SECONDARY,
            onClick = onDismiss,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
