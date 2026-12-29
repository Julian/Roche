package com.grayvines.roche.ui.player

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.playback.cast.CastRemoteMediaState
import com.grayvines.roche.playback.cast.ChromecastUiState
import com.grayvines.roche.ui.components.CastIcon
import com.grayvines.roche.ui.components.PlayPauseIcon
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.rememberEntryThumbnailState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

/**
 * Compact docked bar shown when Roche is connected to a Chromecast that is already playing audio
 * outside this phone's active local podcast player (e.g. started on another device or app).
 * Dismissing detaches Roche without stopping playback on the Chromecast; tapping opens the Cast
 * sheet for full controls (Stop, Volume, Disconnect).
 */
@Composable
fun DockedChromecastMiniBar(
    castState: ChromecastUiState,
    onAction: (MainAction) -> Unit,
    modifier: Modifier = Modifier,
    isInteractive: Boolean = true,
) {
    val colors = LocalRocheColors.current
    val remoteMedia = castState.remoteMedia ?: return
    val deviceName = castState.connectedDeviceName ?: "Chromecast"
    Surface(
        color = colors.surfaceElevated,
        contentColor = colors.textPrimary,
        shadowElevation = 4.dp,
        modifier =
            modifier
                .fillMaxWidth()
                .clickable(enabled = isInteractive, onClickLabel = "Open Cast controls") {
                    onAction(MainAction.OpenCastPicker)
                }
                .semantics { role = Role.Button }
                .testTag("docked_chromecast_mini_bar"),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            ChromecastMiniBarProgress(progressFraction = remoteMedia.progressFraction)
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ChromecastMiniBarArtwork(artworkUrl = remoteMedia.artworkUrl)
                ChromecastMiniBarInfo(
                    deviceName = deviceName,
                    remoteMedia = remoteMedia,
                    modifier = Modifier.weight(1f),
                )
                ChromecastMiniBarActions(
                    deviceName = deviceName,
                    remoteMedia = remoteMedia,
                    isInteractive = isInteractive,
                    onAction = onAction,
                )
            }
        }
    }
}

@Composable
private fun ChromecastMiniBarProgress(progressFraction: Float) {
    val colors = LocalRocheColors.current
    Box(modifier = Modifier.fillMaxWidth().height(2.dp).background(colors.border)) {
        Box(
            modifier =
                Modifier.fillMaxWidth(progressFraction.coerceIn(0.02f, 1f))
                    .height(2.dp)
                    .background(colors.accentBlue)
        )
    }
}

@Composable
private fun ChromecastMiniBarArtwork(artworkUrl: String?) {
    val colors = LocalRocheColors.current
    val painter =
        rememberEntryThumbnailState(
                thumbnailUrl = artworkUrl,
                fallbackThumbnailUrl = null,
            )
            .painter
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.size(36.dp)
                .clip(RocheShapes.Micro)
                .background(colors.background)
                .border(0.75.dp, colors.border.copy(alpha = 0.7f), RocheShapes.Micro),
    ) {
        if (painter != null) {
            Image(
                painter = painter,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            CastIcon(tint = colors.accentBlue, isConnected = true, size = 18.dp)
        }
    }
}

@Composable
private fun ChromecastMiniBarInfo(
    deviceName: String,
    remoteMedia: CastRemoteMediaState,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val stateWord = if (remoteMedia.isPlaying) "Playing" else "Paused"
    val subLine =
        listOfNotNull(
                deviceName,
                stateWord,
                remoteMedia.subtitle.takeIf { it.isNotBlank() },
                remoteMedia.formattedClockSummary,
            )
            .joinToString(" · ")
    Column(modifier = modifier) {
        Text(
            text = remoteMedia.title.ifBlank { "Playing on $deviceName" },
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = subLine,
            color = colors.accentBlue,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ChromecastMiniBarActions(
    deviceName: String,
    remoteMedia: CastRemoteMediaState,
    isInteractive: Boolean,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val playPauseLabel = if (remoteMedia.isPlaying) "Pause Chromecast" else "Play Chromecast"
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.minimumInteractiveComponentSize()
                    .clip(CircleShape)
                    .clickable(enabled = isInteractive) {
                        onAction(MainAction.CastRemoteTogglePlayPause)
                    }
                    .semantics {
                        role = Role.Button
                        if (!isInteractive) disabled()
                        contentDescription = playPauseLabel
                    }
                    .testTag("chromecast_mini_play_pause_btn"),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(34.dp).clip(CircleShape).background(colors.accentBlue),
            ) {
                if (remoteMedia.isBuffering) {
                    CircularProgressIndicator(
                        color = Color.White,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp),
                    )
                } else {
                    PlayPauseIcon(
                        isPlaying = remoteMedia.isPlaying,
                        tint = Color.White,
                        size = 16.dp,
                    )
                }
            }
        }
        RocheIconActionButton(
            contentDescription = "Disconnect from $deviceName without stopping",
            onClick = { onAction(MainAction.DetachCastKeepPlaying) },
            outlined = false,
            enabled = isInteractive,
            modifier = Modifier.testTag("chromecast_mini_detach_btn"),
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
