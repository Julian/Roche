package com.grayvines.roche.ui.player

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.core.youtubeThumbnailUrlForVideoId
import com.grayvines.roche.playback.formatPlaybackClock
import com.grayvines.roche.playback.smarttube.SmartTubePlaybackState
import com.grayvines.roche.playback.smarttube.SmartTubeUiState
import com.grayvines.roche.ui.components.CastConnectedIcon
import com.grayvines.roche.ui.components.DeArrowUiResult
import com.grayvines.roche.ui.components.FastForwardIcon
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.PlayPauseIcon
import com.grayvines.roche.ui.components.RewindIcon
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheModalBottomSheet
import com.grayvines.roche.ui.components.rememberDeArrowUiByVideoId
import com.grayvines.roche.ui.components.rememberEntryThumbnailState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import kotlin.math.roundToInt

private const val SMARTTUBE_REWIND_SEC = -15.0
private const val SMARTTUBE_FORWARD_SEC = 30.0
private const val VOLUME_PERCENT_SCALE = 100f
private const val MS_PER_SECOND = 1_000L

/**
 * Compact docked bar shown above the bottom navigation bar while casting a YouTube video to a
 * connected SmartTube TV. Tapping opens [SmartTubeRemoteBottomSheet].
 */
@Composable
fun DockedSmartTubeMiniBar(
    smartTubeState: SmartTubeUiState,
    onAction: (MainAction) -> Unit,
    modifier: Modifier = Modifier,
    isInteractive: Boolean = true,
) {
    val colors = LocalRocheColors.current
    val playback = smartTubeState.playback
    val tvName = smartTubeState.connectedDevice?.name ?: "Linked TV"
    val rawTitle = playback.title.ifBlank { "YouTube Video" }
    val ytThumb = remember(playback.videoId) { youtubeThumbnailUrlForVideoId(playback.videoId) }
    val deArrow = rememberDeArrowUiByVideoId(playback.videoId, rawTitle, ytThumb)
    Surface(
        color = colors.surfaceElevated,
        contentColor = colors.textPrimary,
        shadowElevation = 4.dp,
        modifier =
            modifier
                .fillMaxWidth()
                .clickable(enabled = isInteractive, onClickLabel = "Open TV remote") {
                    onAction(MainAction.OpenSmartTubeRemote)
                }
                .semantics { role = Role.Button }
                .testTag("docked_smarttube_mini_bar"),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(modifier = Modifier.fillMaxWidth().height(2.dp).background(colors.border)) {
                Box(
                    modifier =
                        Modifier.fillMaxWidth(playback.progressFraction.coerceIn(0.02f, 1f))
                            .height(2.dp)
                            .background(colors.accentVerdigris)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SmartTubeVideoThumbnail(
                    deArrow = deArrow,
                    width = 56.dp,
                    height = 32.dp,
                    fallbackIconSize = 18.dp,
                )
                SmartTubeMiniBarMetaColumn(
                    displayTitle = deArrow.displayTitle,
                    playback = playback,
                    tvName = tvName,
                    modifier = Modifier.weight(1f),
                )
                SmartTubeMiniBarActions(
                    playback = playback,
                    enabled = isInteractive,
                    onAction = { if (isInteractive) onAction(it) },
                )
            }
        }
    }
}

@Composable
private fun SmartTubeVideoThumbnail(
    deArrow: DeArrowUiResult,
    width: androidx.compose.ui.unit.Dp,
    height: androidx.compose.ui.unit.Dp,
    fallbackIconSize: androidx.compose.ui.unit.Dp,
) {
    val colors = LocalRocheColors.current
    val painter =
        rememberEntryThumbnailState(
                thumbnailUrl = deArrow.primaryThumbnailUrl,
                fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
                preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
            )
            .painter
    val shape = RocheShapes.Micro
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.size(width = width, height = height)
                .clip(shape)
                .background(colors.background)
                .border(0.75.dp, colors.border.copy(alpha = 0.7f), shape),
    ) {
        if (painter != null) {
            Image(
                painter = painter,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            CastConnectedIcon(tint = colors.accentVerdigris, size = fallbackIconSize)
        }
    }
}

@Composable
private fun SmartTubeMiniBarMetaColumn(
    displayTitle: String,
    playback: SmartTubePlaybackState,
    tvName: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val timePart = playback.formattedClockSummary?.let { " · $it" }.orEmpty()
    val originPart = if (playback.isExternal) " · Started outside Roche" else ""
    Column(modifier = modifier) {
        Text(
            text = remember(displayTitle) { formatInlineMathAnnotated(displayTitle) },
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 13.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = "$tvName$originPart$timePart",
            color = colors.accentVerdigris,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SmartTubeMiniBarActions(
    playback: SmartTubePlaybackState,
    enabled: Boolean,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        SmartTubePlayPauseCircle(
            isPlaying = playback.isPlaying,
            isBuffering = playback.isBuffering,
            enabled = enabled,
            onClick = { onAction(MainAction.SmartTubeTogglePlayPause) },
            modifier = Modifier.testTag("smarttube_mini_play_pause_btn"),
        )
        RocheIconActionButton(
            contentDescription = "Disconnect from TV without stopping playback",
            onClick = { onAction(MainAction.DisconnectSmartTube) },
            outlined = false,
            enabled = enabled,
            modifier = Modifier.testTag("smarttube_mini_stop_btn"),
        ) {
            Text(
                text = "✕",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartTubeRemoteBottomSheet(
    smartTubeState: SmartTubeUiState,
    onAction: (MainAction) -> Unit,
    onDismiss: () -> Unit,
) {
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    LaunchedEffect(smartTubeState.isCastingVideo) {
        if (!smartTubeState.isCastingVideo) {
            currentOnDismiss()
        }
    }
    val playback = smartTubeState.playback
    val tvName = smartTubeState.connectedDevice?.name ?: "Linked TV"
    RocheModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 10.dp)
                    .testTag("smarttube_remote_sheet"),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SmartTubeRemoteHeader(
                tvName = tvName,
                playback = playback,
                onOpenCastPicker = { onAction(MainAction.OpenCastPicker) },
            )
            SmartTubeRemoteScrubber(playback = playback, onAction = onAction)
            SmartTubeRemoteTransportRow(playback = playback, onAction = onAction)
            SmartTubeRemoteVolumeRow(volume = smartTubeState.volume, onAction = onAction)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HeaderActionButton(
                    label = "Stop TV",
                    style = RocheButtonStyle.DANGER,
                    onClick = {
                        onAction(MainAction.SmartTubeStop)
                        onDismiss()
                    },
                )
                HeaderActionButton(
                    label = "Disconnect (keep playing)",
                    style = RocheButtonStyle.SECONDARY,
                    onClick = {
                        onAction(MainAction.DisconnectSmartTube)
                        onDismiss()
                    },
                    modifier = Modifier.testTag("smarttube_remote_disconnect_btn"),
                )
            }
            Spacer(modifier = Modifier.height(14.dp))
        }
    }
}

@Composable
private fun SmartTubeRemoteHeader(
    tvName: String,
    playback: SmartTubePlaybackState,
    onOpenCastPicker: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val rawTitle = playback.title.ifBlank { "YouTube Video" }
    val ytThumb = remember(playback.videoId) { youtubeThumbnailUrlForVideoId(playback.videoId) }
    val deArrow = rememberDeArrowUiByVideoId(playback.videoId, rawTitle, ytThumb)
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        SmartTubeRemoteCastPill(
            tvName = tvName,
            isExternal = playback.isExternal,
            onOpenCastPicker = onOpenCastPicker,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SmartTubeVideoThumbnail(
                deArrow = deArrow,
                width = 72.dp,
                height = 40.dp,
                fallbackIconSize = 20.dp,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text =
                        remember(deArrow.displayTitle) {
                            formatInlineMathAnnotated(deArrow.displayTitle)
                        },
                    color = colors.textPrimary,
                    fontFamily = currentHeadlineFontFamily(),
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                if (playback.channel.isNotBlank()) {
                    Text(
                        text =
                            remember(playback.channel) {
                                stripInlineMathDelimiters(playback.channel)
                            },
                        color = colors.textSecondary,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun SmartTubeRemoteCastPill(
    tvName: String,
    isExternal: Boolean,
    onOpenCastPicker: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val pillText =
        if (isExternal) {
            "On $tvName · Started outside Roche"
        } else {
            "Casting to $tvName"
        }
    Box(
        contentAlignment = Alignment.CenterStart,
        modifier =
            Modifier.heightIn(min = 48.dp)
                .clip(RocheShapes.Small)
                .clickable(
                    role = Role.Button,
                    onClickLabel = "Switch cast device",
                    onClick = onOpenCastPicker,
                )
                .testTag("smarttube_remote_cast_banner"),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier =
                Modifier.clip(RocheShapes.Pill)
                    .background(colors.accentVerdigris.copy(alpha = 0.14f))
                    .border(
                        1.dp,
                        colors.accentVerdigris.copy(alpha = 0.45f),
                        RocheShapes.Pill,
                    )
                    .padding(horizontal = 10.dp, vertical = 4.dp),
        ) {
            CastConnectedIcon(tint = colors.accentVerdigris, size = 14.dp)
            Text(
                text = pillText,
                color = colors.accentVerdigris,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SmartTubeRemoteScrubber(
    playback: SmartTubePlaybackState,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    var previewFraction by remember(playback.videoId) { mutableStateOf<Float?>(null) }
    val elapsedLabel =
        previewFraction?.let { frac ->
            val previewMs = (playback.durationSec * frac.toDouble() * MS_PER_SECOND).toLong()
            formatPlaybackClock(previewMs.coerceAtLeast(0L))
        } ?: playback.formattedElapsed
    Column(modifier = Modifier.fillMaxWidth()) {
        RocheInteractiveSlider(
            fraction = playback.progressFraction,
            onDragPreviewChange = { previewFraction = it },
            onFractionChangeFinished = { frac ->
                previewFraction = null
                if (playback.durationSec > 0.0) {
                    onAction(MainAction.SmartTubeSeekTo(playback.durationSec * frac.toDouble()))
                }
            },
            contentDescription = "TV playback position",
            stateDescription = "$elapsedLabel of ${playback.formattedDuration}",
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = elapsedLabel,
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
            )
            Text(
                text = playback.formattedDuration,
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
            )
        }
    }
}

@Composable
private fun SmartTubeRemoteTransportRow(
    playback: SmartTubePlaybackState,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RocheIconActionButton(
            contentDescription = "Rewind 15 seconds",
            onClick = { onAction(MainAction.SmartTubeSeekBy(SMARTTUBE_REWIND_SEC)) },
        ) {
            RewindIcon(tint = colors.textPrimary, size = 20.dp)
        }
        SmartTubePlayPauseCircle(
            isPlaying = playback.isPlaying,
            isBuffering = playback.isBuffering,
            onClick = { onAction(MainAction.SmartTubeTogglePlayPause) },
            circleSizeDp = 52,
        )
        RocheIconActionButton(
            contentDescription = "Fast-forward 30 seconds",
            onClick = { onAction(MainAction.SmartTubeSeekBy(SMARTTUBE_FORWARD_SEC)) },
        ) {
            FastForwardIcon(tint = colors.textPrimary, size = 20.dp)
        }
    }
}

@Composable
private fun SmartTubeRemoteVolumeRow(
    volume: Int,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val baseFraction = (volume.toFloat() / VOLUME_PERCENT_SCALE).coerceIn(0f, 1f)
    var previewFraction by remember(volume) { mutableStateOf<Float?>(null) }
    val displayedPct = ((previewFraction ?: baseFraction) * VOLUME_PERCENT_SCALE).roundToInt()
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "Vol $displayedPct%",
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
        )
        RocheInteractiveSlider(
            fraction = baseFraction,
            onDragPreviewChange = { previewFraction = it },
            onFractionChangeFinished = { nextFrac ->
                previewFraction = null
                val targetVol = (nextFrac * VOLUME_PERCENT_SCALE).roundToInt()
                onAction(MainAction.SmartTubeSetVolume(targetVol))
            },
            contentDescription = "TV volume",
            stateDescription = "$displayedPct percent",
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun SmartTubePlayPauseCircle(
    isPlaying: Boolean,
    isBuffering: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    circleSizeDp: Int = 34,
) {
    val colors = LocalRocheColors.current
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .minimumInteractiveComponentSize()
                .clip(CircleShape)
                .clickable(enabled = enabled, onClick = onClick)
                .semantics {
                    role = Role.Button
                    if (!enabled) {
                        disabled()
                    }
                    contentDescription =
                        when {
                            isBuffering -> "Buffering on TV"
                            isPlaying -> "Pause TV"
                            else -> "Play TV"
                        }
                },
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.size(circleSizeDp.dp).clip(CircleShape).background(colors.accentVerdigris),
        ) {
            if (isBuffering) {
                CircularProgressIndicator(
                    color = Color.White,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(16.dp),
                )
            } else {
                PlayPauseIcon(isPlaying = isPlaying, tint = Color.White, size = 16.dp)
            }
        }
    }
}
