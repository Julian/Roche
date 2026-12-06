package com.grayvines.roche.ui.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.isHttpOrHttpsUrl
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.playback.smarttube.toSmartTubeVideoRequest
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

@Composable
internal fun RocheAlertDialog(
    title: String,
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    dismissButton: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    val headlineFamily = currentHeadlineFontFamily()
    AlertDialog(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        shape = RocheShapes.Dialog,
        containerColor = containerColor,
        titleContentColor = colors.textPrimary,
        textContentColor = colors.textSecondary,
        title = {
            Text(
                text = title,
                color = colors.textPrimary,
                fontFamily = headlineFamily,
                fontSize = 18.sp,
                fontWeight = FontWeight.Medium,
            )
        },
        text = text,
        confirmButton = confirmButton,
        dismissButton = dismissButton,
    )
}

internal fun EntryKind.prefersCatalogDetailSheet(): Boolean =
    when (this) {
        EntryKind.ALBUM,
        EntryKind.ARTIST,
        EntryKind.MOVIE,
        EntryKind.TV,
        EntryKind.BOOK,
        EntryKind.GAME,
        EntryKind.SONG -> true
        else -> false
    }

internal val LocalOnOpenVideo =
    staticCompositionLocalOf<((SmartTubeVideoRequest) -> Unit)?> { null }

@Composable
internal fun resolveVideoOpenCallback(
    onOpenExternalUrl: (String) -> Unit
): (SmartTubeVideoRequest) -> Unit =
    LocalOnOpenVideo.current ?: { req -> onOpenExternalUrl(req.url) }

internal fun InboxEntry.shouldLaunchExternally(): Boolean = isVideo && isHttpOrHttpsUrl(url)

internal fun shouldLaunchVideoExternally(entryKind: EntryKind?, externalUrl: String?): Boolean =
    entryKind == EntryKind.VIDEO && !externalUrl.isNullOrBlank() && isHttpOrHttpsUrl(externalUrl)

internal fun resolveInboxEntryOpenAction(
    entry: InboxEntry,
    onOpenReader: (String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onOpenVideo: ((SmartTubeVideoRequest) -> Unit)? = null,
): () -> Unit =
    if (entry.shouldLaunchExternally()) {
        if (onOpenVideo != null) {
            { onOpenVideo(entry.toSmartTubeVideoRequest()) }
        } else {
            { onOpenExternalUrl(entry.url) }
        }
    } else {
        { onOpenReader(entry.id) }
    }

@Suppress("LongParameterList")
internal fun resolveCatalogEntryOpenAction(
    entryId: String,
    externalUrl: String?,
    readableIds: Set<String>,
    onOpenReader: (String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onFallback: (() -> Unit)? = null,
    entryKind: EntryKind? = null,
    onOpenCatalogDetail: ((String) -> Unit)? = null,
    title: String = "",
    channel: String? = null,
    readProgress: Double = 0.0,
    durationSeconds: Long? = null,
    onOpenVideo: ((SmartTubeVideoRequest) -> Unit)? = null,
): (() -> Unit)? {
    val cleanUrl = externalUrl?.takeIf { it.isNotBlank() }
    if (shouldLaunchVideoExternally(entryKind, cleanUrl)) {
        return buildCatalogVideoOpenCallback(
            entryId = entryId,
            targetUrl = requireNotNull(cleanUrl),
            title = title,
            channel = channel,
            readProgress = readProgress,
            durationSeconds = durationSeconds,
            onOpenExternalUrl = onOpenExternalUrl,
            onOpenVideo = onOpenVideo,
        )
    }
    return when {
        entryId in readableIds -> {
            { onOpenReader(entryId) }
        }
        onOpenCatalogDetail != null && entryKind?.prefersCatalogDetailSheet() == true -> {
            { onOpenCatalogDetail(entryId) }
        }
        cleanUrl != null -> {
            { onOpenExternalUrl(cleanUrl) }
        }
        onOpenCatalogDetail != null -> {
            { onOpenCatalogDetail(entryId) }
        }
        else -> onFallback
    }
}

@Suppress("LongParameterList")
private fun buildCatalogVideoOpenCallback(
    entryId: String,
    targetUrl: String,
    title: String,
    channel: String?,
    readProgress: Double,
    durationSeconds: Long?,
    onOpenExternalUrl: (String) -> Unit,
    onOpenVideo: ((SmartTubeVideoRequest) -> Unit)?,
): () -> Unit =
    if (onOpenVideo != null) {
        {
            onOpenVideo(
                SmartTubeVideoRequest(
                    entryId = entryId,
                    url = targetUrl,
                    title = title,
                    channel = channel,
                    readProgress = readProgress,
                    durationSeconds = durationSeconds,
                )
            )
        }
    } else {
        { onOpenExternalUrl(targetUrl) }
    }
