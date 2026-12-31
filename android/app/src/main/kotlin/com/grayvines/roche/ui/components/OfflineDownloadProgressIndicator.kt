package com.grayvines.roche.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.media.OfflineDownloadProgress
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes

private const val DOWNLOAD_PROGRESS_ANIM_MS = 180
private const val RING_TRACK_ALPHA = 0.24f
private const val BAR_TRACK_ALPHA = 0.20f
private const val DEFAULT_DOWNLOAD_VERB = "Downloading"

internal fun formatOfflineDownloadBytesDetail(progress: OfflineDownloadProgress?): String? {
    if (progress == null || progress.bytesDownloaded <= 0L) return null
    val total = progress.totalBytes?.takeIf { it > 0L }
    return if (total != null) {
        "${formatHumanByteSize(progress.bytesDownloaded)} / ${formatHumanByteSize(total)}"
    } else {
        formatHumanByteSize(progress.bytesDownloaded)
    }
}

private fun formatPendingDownloadVerb(verb: String): String = "$verb…"

internal fun formatOfflineDownloadStatusLabel(
    progress: OfflineDownloadProgress?,
    verb: String = DEFAULT_DOWNLOAD_VERB,
): String {
    if (progress == null || progress.bytesDownloaded <= 0L) return formatPendingDownloadVerb(verb)
    val percent = progress.percent
    val bytesDetail = formatOfflineDownloadBytesDetail(progress)
    return when {
        percent != null && bytesDetail != null -> "$verb $percent% · $bytesDetail"
        percent != null -> "$verb $percent%"
        bytesDetail != null -> "$verb · $bytesDetail"
        else -> formatPendingDownloadVerb(verb)
    }
}

internal fun formatCompactDownloadActionLabel(
    progress: OfflineDownloadProgress?,
    verb: String = DEFAULT_DOWNLOAD_VERB,
): String {
    if (progress == null || progress.bytesDownloaded <= 0L) return formatPendingDownloadVerb(verb)
    val percent = progress.percent
    return if (percent != null) {
        "$verb $percent%"
    } else {
        "$verb ${formatHumanByteSize(progress.bytesDownloaded)}"
    }
}

@Composable
internal fun OfflineDownloadRingIndicator(
    progress: OfflineDownloadProgress?,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
    strokeWidth: Dp = 2.dp,
) {
    val colors = LocalRocheColors.current
    val determinateFraction = progress?.takeIf { it.bytesDownloaded > 0L }?.fraction
    val ringModifier = modifier.size(size).clearAndSetSemantics {}
    if (determinateFraction != null) {
        val animated by
            animateFloatAsState(
                targetValue = determinateFraction,
                animationSpec = tween(durationMillis = DOWNLOAD_PROGRESS_ANIM_MS),
                label = "offline_download_ring_progress",
            )
        CircularProgressIndicator(
            progress = { animated },
            color = colors.accentBlue,
            trackColor = colors.accentBlue.copy(alpha = RING_TRACK_ALPHA),
            strokeWidth = strokeWidth,
            strokeCap = StrokeCap.Round,
            gapSize = 0.dp,
            modifier = ringModifier,
        )
    } else {
        CircularProgressIndicator(
            color = colors.accentBlue,
            strokeWidth = strokeWidth,
            strokeCap = StrokeCap.Round,
            modifier = ringModifier,
        )
    }
}

@Composable
internal fun OfflineDownloadLinearBar(
    progress: OfflineDownloadProgress?,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val determinateFraction = progress?.takeIf { it.bytesDownloaded > 0L }?.fraction
    val barModifier =
        modifier.fillMaxWidth().height(3.dp).clip(RocheShapes.Pill).clearAndSetSemantics {}
    if (determinateFraction != null) {
        val animated by
            animateFloatAsState(
                targetValue = determinateFraction,
                animationSpec = tween(durationMillis = DOWNLOAD_PROGRESS_ANIM_MS),
                label = "offline_download_linear_progress",
            )
        LinearProgressIndicator(
            progress = { animated },
            color = colors.accentBlue,
            trackColor = colors.accentBlue.copy(alpha = BAR_TRACK_ALPHA),
            drawStopIndicator = {},
            gapSize = 0.dp,
            modifier = barModifier,
        )
    } else {
        LinearProgressIndicator(
            color = colors.accentBlue,
            trackColor = colors.accentBlue.copy(alpha = BAR_TRACK_ALPHA),
            gapSize = 0.dp,
            modifier = barModifier,
        )
    }
}

@Composable
internal fun OfflineDownloadCancelPill(
    progress: OfflineDownloadProgress?,
    label: String,
    onCancel: (() -> Unit)?,
    modifier: Modifier = Modifier,
    shape: Shape = RocheShapes.Pill,
    horizontalPadding: Dp = 12.dp,
    verticalPadding: Dp = 5.dp,
    minVisualHeight: Dp = Dp.Unspecified,
    spacing: Dp = 8.dp,
) {
    val isCancellable = onCancel != null
    val clickModifier =
        if (onCancel != null) {
            Modifier.clickable(
                role = Role.Button,
                onClickLabel = "Cancel download",
                onClick = onCancel,
            )
        } else {
            Modifier
        }
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier.minimumInteractiveComponentSize().clip(shape).then(clickModifier).semantics {
                if (isCancellable) {
                    role = Role.Button
                }
                contentDescription = if (isCancellable) "Cancel download, $label" else label
            },
    ) {
        OfflineDownloadCancelPillContent(
            progress = progress,
            label = label,
            isCancellable = isCancellable,
            shape = shape,
            horizontalPadding = horizontalPadding,
            verticalPadding = verticalPadding,
            minVisualHeight = minVisualHeight,
            spacing = spacing,
        )
    }
}

@Composable
private fun OfflineDownloadCancelPillContent(
    progress: OfflineDownloadProgress?,
    label: String,
    isCancellable: Boolean,
    shape: Shape,
    horizontalPadding: Dp,
    verticalPadding: Dp,
    minVisualHeight: Dp,
    spacing: Dp,
) {
    val colors = LocalRocheColors.current
    val heightMod =
        if (minVisualHeight != Dp.Unspecified) {
            Modifier.heightIn(min = minVisualHeight)
        } else {
            Modifier
        }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing),
        modifier =
            heightMod
                .clip(shape)
                .background(colors.accentBlue.copy(alpha = 0.14f))
                .border(1.dp, colors.accentBlue.copy(alpha = 0.45f), shape)
                .padding(horizontal = horizontalPadding, vertical = verticalPadding)
                .clearAndSetSemantics {},
    ) {
        OfflineDownloadRingIndicator(progress = progress, size = 14.dp, strokeWidth = 2.dp)
        Text(
            text = label,
            color = colors.accentBlue,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (isCancellable) {
            Text(
                text = "✕",
                color = colors.accentBlue,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
        }
    }
}

@Composable
internal fun FullscreenPlayerDownloadBanner(
    progress: OfflineDownloadProgress?,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    OfflineDownloadCancelPill(
        progress = progress,
        label = formatOfflineDownloadStatusLabel(progress),
        onCancel = onCancel,
        shape = RocheShapes.Pill,
        modifier = modifier.testTag("player_downloading_banner"),
    )
}
