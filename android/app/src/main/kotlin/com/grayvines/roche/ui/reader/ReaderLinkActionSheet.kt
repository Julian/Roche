package com.grayvines.roche.ui.reader

import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.UrlLibraryMatch
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.ui.components.LocalSmartTubeConnected
import com.grayvines.roche.ui.components.RocheMetaPill
import com.grayvines.roche.ui.components.RocheModalBottomSheet
import com.grayvines.roche.ui.components.RocheSheetActionCardGroup
import com.grayvines.roche.ui.components.RocheSheetActionSpec
import com.grayvines.roche.ui.components.resolveVideoOpenCallback
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val LocalOnReaderLinkTap = staticCompositionLocalOf<((TappedReaderLink) -> Unit)?> { null }

internal fun interface ReaderLinkLookup {
    suspend fun lookup(url: String): UrlLibraryMatch?
}

internal val LocalReaderLinkLookup = staticCompositionLocalOf<ReaderLinkLookup?> { null }

internal val LocalOnShareLink =
    staticCompositionLocalOf<((title: String, url: String) -> Unit)?> { null }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReaderLinkActionSheet(
    tappedLink: TappedReaderLink,
    origin: ReaderLinkOrigin?,
    onDismiss: () -> Unit,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onShareLink: ((title: String, url: String) -> Unit)? = LocalOnShareLink.current,
    isSmartTubeConnected: Boolean = LocalSmartTubeConnected.current,
    onOpenVideo: ((SmartTubeVideoRequest) -> Unit)? = null,
    lookupUrl: (suspend (String) -> UrlLibraryMatch?)? = null,
) {
    RocheModalBottomSheet(onDismissRequest = onDismiss) {
        ReaderLinkActionSheetContent(
            tappedLink = tappedLink,
            origin = origin,
            onDismiss = onDismiss,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
            onShareLink = onShareLink,
            isSmartTubeConnected = isSmartTubeConnected,
            onOpenVideo = onOpenVideo,
            lookupUrl = lookupUrl,
        )
    }
}

@Suppress("LongParameterList")
@Composable
internal fun ReaderLinkActionSheetContent(
    tappedLink: TappedReaderLink,
    origin: ReaderLinkOrigin?,
    onDismiss: () -> Unit,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onShareLink: ((title: String, url: String) -> Unit)? = LocalOnShareLink.current,
    isSmartTubeConnected: Boolean = LocalSmartTubeConnected.current,
    onOpenVideo: ((SmartTubeVideoRequest) -> Unit)? = null,
    lookupUrl: (suspend (String) -> UrlLibraryMatch?)? = null,
) {
    val effectiveLookup =
        lookupUrl ?: LocalReaderLinkLookup.current?.let { provider -> provider::lookup }
    val effectiveOnOpenVideo = onOpenVideo ?: resolveVideoOpenCallback(onOpenExternalUrl)
    val clipboard = LocalClipboard.current
    val coroutineScope = rememberCoroutineScope()
    val (lookupResult, isLookingUp) = rememberReaderLinkLookupState(tappedLink.url, effectiveLookup)

    val presentation =
        remember(tappedLink, origin, lookupResult, isSmartTubeConnected, isLookingUp) {
            resolveReaderLinkActionSheetPresentation(
                tappedLink = tappedLink,
                origin = origin,
                lookupResult = lookupResult,
                isSmartTubeConnected = isSmartTubeConnected,
                isLoading = isLookingUp,
            )
        }
    val onCopyLink: () -> Unit = {
        coroutineScope.launch {
            copyReaderLinkAndDismiss(
                url = presentation.url,
                setClipboard = { url ->
                    clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Link", url)))
                },
                onCopied = { onAction(MainAction.ShowStatusMessage("Link copied")) },
                onDismiss = onDismiss,
            )
        }
    }
    val onSelectAction: (ReaderLinkActionItem) -> Unit = { item ->
        handleReaderLinkAction(
            actionId = item.id,
            presentation = presentation,
            onDismiss = onDismiss,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
            onShareLink = onShareLink,
            onOpenVideo = effectiveOnOpenVideo,
            onCopyLink = onCopyLink,
        )
    }

    ReaderLinkActionSheetBody(
        presentation = presentation,
        onSelectAction = onSelectAction,
    )
}

@Composable
private fun rememberReaderLinkLookupState(
    url: String,
    effectiveLookup: (suspend (String) -> UrlLibraryMatch?)?,
): Pair<UrlLibraryMatch?, Boolean> {
    val shouldLookup = effectiveLookup != null && isQueueableReaderLinkUrl(url)
    var lookupResult by remember(url) { mutableStateOf<UrlLibraryMatch?>(null) }
    var isLookingUp by remember(url, effectiveLookup) { mutableStateOf(shouldLookup) }

    LaunchedEffect(url, effectiveLookup) {
        if (effectiveLookup != null && isQueueableReaderLinkUrl(url)) {
            isLookingUp = true
            try {
                lookupResult =
                    withContext(Dispatchers.IO) {
                        runSuspendCatching { effectiveLookup(url) }.getOrNull()
                    }
            } finally {
                isLookingUp = false
            }
        } else {
            lookupResult = null
            isLookingUp = false
        }
    }
    return lookupResult to isLookingUp
}

@Composable
private fun ReaderLinkActionSheetBody(
    presentation: ReaderLinkActionSheetPresentation,
    onSelectAction: (ReaderLinkActionItem) -> Unit,
) {
    val colors = LocalRocheColors.current
    val primarySpecs =
        if (presentation.targetState == ReaderLinkTargetState.LOADING) {
            listOf(
                RocheSheetActionSpec(
                    label = "Checking library…",
                    onClick = {},
                    textColor = colors.textMuted,
                    isLoading = true,
                    enabled = false,
                    modifier = Modifier.testTag("reader_link_loading_row"),
                )
            )
        } else {
            presentation.primaryActions.map { item ->
                item.toSheetSpec(colors.accentBlue, colors.accentIndianRed, onSelectAction)
            }
        }
    val secondarySpecs =
        presentation.secondaryActions.map { item ->
            item.toSheetSpec(colors.accentBlue, colors.accentIndianRed, onSelectAction)
        }
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .testTag("reader_link_action_sheet"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ReaderLinkActionSheetHeader(presentation = presentation)
        RocheSheetActionCardGroup(primarySpecs)
        RocheSheetActionCardGroup(secondarySpecs)
        Spacer(modifier = Modifier.height(14.dp))
    }
}

@Composable
private fun ReaderLinkActionSheetHeader(presentation: ReaderLinkActionSheetPresentation) {
    val colors = LocalRocheColors.current
    Column(
        modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (presentation.displayAnchorText != null) {
            Text(
                text = presentation.displayAnchorText,
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 17.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() }.testTag("reader_link_anchor_text"),
            )
        }
        ReaderLinkDomainAndStatusRow(presentation = presentation)
        Text(
            text = presentation.displayUrlPreview,
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            lineHeight = 15.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag("reader_link_url_preview"),
        )
        ReaderLinkLibrarySummaryLine(presentation = presentation)
    }
}

@Composable
private fun ReaderLinkDomainAndStatusRow(presentation: ReaderLinkActionSheetPresentation) {
    val colors = LocalRocheColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        val domainModifier =
            Modifier.weight(1f, fill = false)
                .let { base ->
                    if (presentation.displayAnchorText == null) {
                        base.semantics { heading() }
                    } else {
                        base
                    }
                }
                .testTag("reader_link_domain_label")
        Text(
            text = presentation.domainLabel,
            color = colors.textSecondary,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = domainModifier,
        )
        presentation.statusBadge?.let { badge ->
            val pillColor =
                when (badge.tone) {
                    ReaderLinkStatusTone.ACCENT_BLUE -> colors.accentBlue
                    ReaderLinkStatusTone.ACCENT_VERDIGRIS -> colors.accentVerdigris
                    ReaderLinkStatusTone.MUTED -> colors.textMuted
                }
            RocheMetaPill(
                text = badge.label,
                textColor = pillColor,
                modifier =
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                        .testTag("reader_link_status_badge"),
            )
        }
    }
}

internal suspend fun copyReaderLinkAndDismiss(
    url: String,
    setClipboard: suspend (String) -> Unit,
    onCopied: () -> Unit,
    onDismiss: () -> Unit,
) {
    try {
        runSuspendCatching { setClipboard(url) }.onSuccess { onCopied() }
    } finally {
        onDismiss()
    }
}

@Composable
private fun ReaderLinkLibrarySummaryLine(presentation: ReaderLinkActionSheetPresentation) {
    val title = presentation.libraryTitle ?: return
    val colors = LocalRocheColors.current
    val line =
        if (!presentation.libraryFeedTitle.isNullOrBlank()) {
            "$title · ${presentation.libraryFeedTitle}"
        } else {
            title
        }
    Text(
        text = line,
        color = colors.textSecondary,
        fontSize = 12.5.sp,
        lineHeight = 17.sp,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.testTag("reader_link_library_title"),
    )
}

private fun ReaderLinkActionItem.toSheetSpec(
    accentBlue: Color,
    accentRed: Color,
    onSelect: (ReaderLinkActionItem) -> Unit,
): RocheSheetActionSpec =
    RocheSheetActionSpec(
        label = label,
        textColor =
            when (emphasis) {
                ReaderLinkActionEmphasis.PRIMARY -> accentBlue
                ReaderLinkActionEmphasis.DESTRUCTIVE -> accentRed
                ReaderLinkActionEmphasis.NORMAL -> null
            },
        onClick = { onSelect(this) },
        modifier = Modifier.testTag(testTag),
    )

private fun handleReaderLinkAction(
    actionId: ReaderLinkActionId,
    presentation: ReaderLinkActionSheetPresentation,
    onDismiss: () -> Unit,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onShareLink: ((title: String, url: String) -> Unit)?,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit,
    onCopyLink: () -> Unit,
) {
    when (actionId) {
        ReaderLinkActionId.COPY_LINK -> {
            onCopyLink()
        }
        ReaderLinkActionId.ADD_TO_QUEUE,
        ReaderLinkActionId.ADD_EXISTING_TO_QUEUE,
        ReaderLinkActionId.READD_TO_QUEUE -> {
            onDismiss()
            onAction(
                MainAction.QueueReaderLink(
                    url = presentation.url,
                    foundIn = presentation.originSource,
                    existingEntryId = presentation.match?.entryId,
                )
            )
        }
        ReaderLinkActionId.NOTE_FOUND_IN -> {
            onDismiss()
            val entryId = presentation.match?.entryId
            val source = presentation.originSource
            if (entryId != null && source != null) {
                onAction(MainAction.AttachReaderLinkProvenance(entryId = entryId, foundIn = source))
            }
        }
        ReaderLinkActionId.REMOVE_FROM_QUEUE -> {
            onDismiss()
            presentation.match?.entryId?.let { onAction(MainAction.ToggleWantToRead(it)) }
        }
        ReaderLinkActionId.OPEN_IN_READER -> {
            onDismiss()
            presentation.match?.entryId?.let { onAction(MainAction.OpenReader(it, push = true)) }
        }
        ReaderLinkActionId.VIEW_DETAILS -> {
            onDismiss()
            presentation.match?.entryId?.let { onAction(MainAction.OpenCatalogDetail(it)) }
        }
        else -> {
            handleExternalOrCastReaderLinkAction(
                actionId = actionId,
                presentation = presentation,
                onDismiss = onDismiss,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
                onShareLink = onShareLink,
                onOpenVideo = onOpenVideo,
            )
        }
    }
}

private fun handleExternalOrCastReaderLinkAction(
    actionId: ReaderLinkActionId,
    presentation: ReaderLinkActionSheetPresentation,
    onDismiss: () -> Unit,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onShareLink: ((title: String, url: String) -> Unit)?,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit,
) {
    val videoTitle =
        presentation.libraryTitle ?: presentation.displayAnchorText ?: presentation.domainLabel
    when (actionId) {
        ReaderLinkActionId.CAST_TO_TV -> {
            onDismiss()
            onOpenVideo(
                SmartTubeVideoRequest(
                    entryId = presentation.match?.entryId,
                    url = presentation.url,
                    title = videoTitle,
                    channel = presentation.libraryFeedTitle,
                )
            )
        }
        ReaderLinkActionId.QUEUE_ON_TV -> {
            onDismiss()
            onAction(
                MainAction.QueueVideoOnSmartTube(
                    url = presentation.url,
                    title = videoTitle,
                    entryId = presentation.match?.entryId,
                    channel = presentation.libraryFeedTitle,
                )
            )
        }
        ReaderLinkActionId.OPEN_IN_BROWSER,
        ReaderLinkActionId.OPEN_EXTERNALLY -> {
            onDismiss()
            onOpenExternalUrl(presentation.url)
        }
        ReaderLinkActionId.SHARE_LINK -> {
            onDismiss()
            val title = presentation.libraryTitle ?: presentation.displayAnchorText.orEmpty()
            onShareLink?.invoke(title, presentation.url)
        }
        ReaderLinkActionId.SUBSCRIBE_FEED -> {
            onDismiss()
            onAction(
                MainAction.OpenAddSheet(
                    prefilledUrl = presentation.url,
                    preferSubscribeFeed = true,
                )
            )
        }
        else -> {}
    }
}
