package com.grayvines.roche.ui.components

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.isHttpOrHttpsUrl
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.playback.smarttube.toSmartTubeVideoRequest
import com.grayvines.roche.ui.shell.MainAction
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

@Composable
internal fun RocheDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = LocalRocheColors.current
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        containerColor = colors.surfaceElevated,
        modifier = modifier,
        content = content,
    )
}

@Composable
internal fun RocheSelectMenuItem(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = TextUnit.Unspecified,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    DropdownMenuItem(
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
        text = {
            Text(
                text = if (selected) "✓ $label" else label,
                color = if (selected) colors.accentBlue else colors.textPrimary,
                fontSize = fontSize,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            )
        },
        onClick = onClick,
        modifier = modifier,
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
        EntryKind.SONG,
        EntryKind.PODCAST -> true
        else -> false
    }

internal val LocalSmartTubeConnected = staticCompositionLocalOf { false }

internal val LocalOnOpenVideo =
    staticCompositionLocalOf<((SmartTubeVideoRequest) -> Unit)?> { null }

internal fun MutableList<RocheSheetActionSpec>.addSmartTubeSheetActions(
    request: SmartTubeVideoRequest,
    accentBlue: Color,
    castTestTag: String,
    queueTestTag: String,
    onBeforeAction: () -> Unit,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit,
    onAction: (MainAction) -> Unit,
) {
    add(
        RocheSheetActionSpec(
            label = "Cast to TV",
            textColor = accentBlue,
            onClick = {
                onBeforeAction()
                onOpenVideo(request)
            },
            modifier = Modifier.testTag(castTestTag),
        )
    )
    add(
        RocheSheetActionSpec(
            label = "Queue on TV",
            textColor = accentBlue,
            onClick = {
                onBeforeAction()
                onAction(
                    MainAction.QueueVideoOnSmartTube(
                        url = request.url,
                        title = request.title,
                        entryId = request.entryId,
                        channel = request.channel,
                    )
                )
            },
            modifier = Modifier.testTag(queueTestTag),
        )
    )
}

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
    subscribedFeedIds: Set<String> = emptySet(),
    onOpenFeed: ((String) -> Unit)? = null,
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
        onOpenFeed != null && isSubscribedPodcastFeed(entryKind, entryId, subscribedFeedIds) -> {
            { onOpenFeed(entryId) }
        }
        entryId in readableIds -> {
            { onOpenReader(entryId) }
        }
        onOpenCatalogDetail != null && entryKind?.prefersCatalogDetailSheet() == true -> {
            { onOpenCatalogDetail(entryId) }
        }
        cleanUrl != null &&
            entryKind != EntryKind.CHANNEL &&
            extractYoutubeVideoId(cleanUrl) != null ->
            buildCatalogVideoOpenCallback(
                entryId = entryId,
                targetUrl = cleanUrl,
                title = title,
                channel = channel,
                readProgress = readProgress,
                durationSeconds = durationSeconds,
                onOpenExternalUrl = onOpenExternalUrl,
                onOpenVideo = onOpenVideo,
            )
        cleanUrl != null -> {
            { onOpenExternalUrl(cleanUrl) }
        }
        onOpenCatalogDetail != null -> {
            { onOpenCatalogDetail(entryId) }
        }
        else -> onFallback
    }
}

private fun isSubscribedPodcastFeed(
    entryKind: EntryKind?,
    entryId: String,
    subscribedFeedIds: Set<String>,
): Boolean = entryKind == EntryKind.PODCAST && entryId in subscribedFeedIds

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
