package com.grayvines.roche.ui.inbox

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.ResolvedFoundInLink
import com.grayvines.roche.core.extractFoundInSources
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.isLocalPdfUrl
import com.grayvines.roche.core.sanitizeFoundInExternalUrl
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.media.OfflineDownloadProgress
import com.grayvines.roche.media.isFetchableFullReaderUrl
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.isSimulcastLinkable
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.playback.smarttube.shouldCastVideoToSmartTube
import com.grayvines.roche.playback.smarttube.toSmartTubeVideoRequest
import com.grayvines.roche.ui.boards.visibleExternalDiscussions
import com.grayvines.roche.ui.components.CompactStarAndArchiveButtons
import com.grayvines.roche.ui.components.DeArrowUiResult
import com.grayvines.roche.ui.components.EntryLandscapeThumbnail
import com.grayvines.roche.ui.components.OfflineDownloadRingIndicator
import com.grayvines.roche.ui.components.PodcastArtworkBox
import com.grayvines.roche.ui.components.RocheAlertDialog
import com.grayvines.roche.ui.components.RocheFormModalBottomSheet
import com.grayvines.roche.ui.components.RocheSheetActionCardGroup
import com.grayvines.roche.ui.components.RocheSheetActionSpec
import com.grayvines.roche.ui.components.SheetUnsavedGuardScope
import com.grayvines.roche.ui.components.SiteFaviconBadge
import com.grayvines.roche.ui.components.TagChipsEditor
import com.grayvines.roche.ui.components.addSmartTubeSheetActions
import com.grayvines.roche.ui.components.formatCompactDownloadActionLabel
import com.grayvines.roche.ui.components.rememberInboxEntryDeArrow
import com.grayvines.roche.ui.components.resolveVideoOpenCallback
import com.grayvines.roche.ui.shell.LinkEntrySheetMode
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheCornerRadius
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

internal const val LABEL_ADD_TO_QUEUE = "Add to Queue"

internal fun resolveEntryViewFeedLabel(feedTitle: String): String {
    val cleanTitle = stripInlineMathDelimiters(feedTitle).trim()
    return if (cleanTitle.isNotEmpty()) "View $cleanTitle" else "View Feed Items"
}

internal class GuardedSheetDispatcher(
    private val guard: SheetUnsavedGuardScope,
    private val closeAction: MainAction,
    private val closesSheet: (MainAction) -> Boolean,
    private val onAction: (MainAction) -> Unit,
) {
    fun dispatch(action: MainAction) {
        if (closesSheet(action)) {
            guard.confirmDiscardBefore { onAction(action) }
        } else {
            onAction(action)
        }
    }

    fun dismissAndRun(block: () -> Unit) {
        guard.confirmDiscardBefore {
            onAction(closeAction)
            block()
        }
    }

    fun dismissAndDispatch(action: MainAction) {
        dismissAndRun { onAction(action) }
    }
}

@Composable
internal fun rememberGuardedSheetDispatcher(
    guard: SheetUnsavedGuardScope,
    closeAction: MainAction,
    closesSheet: (MainAction) -> Boolean,
    onAction: (MainAction) -> Unit,
): GuardedSheetDispatcher =
    remember(guard, closeAction, closesSheet, onAction) {
        GuardedSheetDispatcher(
            guard = guard,
            closeAction = closeAction,
            closesSheet = closesSheet,
            onAction = onAction,
        )
    }

@Composable
internal fun DestructiveConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    confirmTestTag: String? = null,
) {
    val colors = LocalRocheColors.current
    val confirmModifier = if (confirmTestTag != null) Modifier.testTag(confirmTestTag) else Modifier
    RocheAlertDialog(
        title = title,
        onDismissRequest = onDismiss,
        text = { Text(text = message, color = colors.textSecondary) },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = confirmModifier) {
                Text(confirmLabel, color = colors.accentIndianRed)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = colors.textSecondary) }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EntryContextBottomSheet(
    entry: InboxEntry,
    availableTags: List<String>,
    onAction: (MainAction) -> Unit,
    onShareEntry: (InboxEntry) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    isInQueue: Boolean = false,
    isInAudioUpNext: Boolean = false,
    isDownloadingOffline: Boolean = false,
    downloadProgress: OfflineDownloadProgress? = null,
    isSmartTubeConnected: Boolean = false,
    hasFeedSettings: Boolean = false,
    isViewingFeed: Boolean = false,
    feedAffinitySummary: String? = null,
    foundInLinks: List<ResolvedFoundInLink>? = null,
) {
    val allTags = remember(availableTags, entry.tags) { (availableTags + entry.tags).distinct() }
    val effectiveFoundInLinks =
        foundInLinks
            ?: remember(entry.metadataJson) {
                extractFoundInSources(entry.metadataJson).map { source ->
                    ResolvedFoundInLink(
                        source = source.copy(url = sanitizeFoundInExternalUrl(source.url)),
                        targetEntryId = source.entryId,
                    )
                }
            }

    RocheFormModalBottomSheet(
        hasUnsavedChanges = false,
        guardKey = entry.id,
        onDismiss = { onAction(MainAction.CloseContextSheet) },
    ) { guard ->
        EntryContextSheetBody(
            entry = entry,
            allTags = allTags,
            guard = guard,
            onAction = onAction,
            onShareEntry = onShareEntry,
            onOpenExternalUrl = onOpenExternalUrl,
            isInQueue = isInQueue,
            isInAudioUpNext = isInAudioUpNext,
            isDownloadingOffline = isDownloadingOffline,
            downloadProgress = downloadProgress,
            isSmartTubeConnected = isSmartTubeConnected,
            hasFeedSettings = hasFeedSettings,
            isViewingFeed = isViewingFeed,
            feedAffinitySummary = feedAffinitySummary,
            foundInLinks = effectiveFoundInLinks,
        )
    }
}

@Composable
private fun EntryContextSheetBody(
    entry: InboxEntry,
    allTags: List<String>,
    guard: SheetUnsavedGuardScope,
    onAction: (MainAction) -> Unit,
    onShareEntry: (InboxEntry) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    isInQueue: Boolean,
    isInAudioUpNext: Boolean,
    isDownloadingOffline: Boolean,
    downloadProgress: OfflineDownloadProgress?,
    isSmartTubeConnected: Boolean,
    hasFeedSettings: Boolean,
    isViewingFeed: Boolean,
    feedAffinitySummary: String?,
    foundInLinks: List<ResolvedFoundInLink>,
) {
    val dispatcher =
        rememberGuardedSheetDispatcher(
            guard = guard,
            closeAction = MainAction.CloseContextSheet,
            closesSheet = ::closesEntryContextSheet,
            onAction = onAction,
        )
    val rawOnOpenVideo = resolveVideoOpenCallback(onOpenExternalUrl)
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .testTag("context_bottom_sheet"),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        ContextSheetHeaderAndTags(
            entry = entry,
            allTags = allTags,
            feedAffinitySummary = feedAffinitySummary,
            onAction = dispatcher::dispatch,
        )
        ContextSheetActionsList(
            entry = entry,
            isInQueue = isInQueue,
            isInAudioUpNext = isInAudioUpNext,
            isDownloadingOffline = isDownloadingOffline,
            downloadProgress = downloadProgress,
            isSmartTubeConnected = isSmartTubeConnected,
            hasFeedSettings = hasFeedSettings,
            isViewingFeed = isViewingFeed,
            foundInLinks = foundInLinks,
            onAction = dispatcher::dispatch,
            onDismissAndAction = dispatcher::dismissAndDispatch,
            onOpenVideo = { req -> dispatcher.dismissAndRun { rawOnOpenVideo(req) } },
            onShare = { dispatcher.dismissAndRun { onShareEntry(entry) } },
            onOpenExternalUrl = { url -> dispatcher.dismissAndRun { onOpenExternalUrl(url) } },
        )
        Spacer(modifier = Modifier.height(16.dp))
    }
}

private fun closesEntryContextSheet(action: MainAction): Boolean =
    closesEntryContextForNavigation(action) || closesEntryContextForMutation(action)

private fun closesEntryContextForNavigation(action: MainAction): Boolean =
    action is MainAction.OpenEditEntrySheet ||
        action is MainAction.OpenFeedContextSheet ||
        action is MainAction.OpenLinkEntrySheet ||
        action is MainAction.FilterByFeed ||
        action is MainAction.OpenReader ||
        action is MainAction.PlayAudioEntry ||
        action is MainAction.CloseContextSheet

private fun closesEntryContextForMutation(action: MainAction): Boolean =
    action is MainAction.ToggleArchive ||
        action is MainAction.SplitEntryFromGroup ||
        action is MainAction.AddToQueue ||
        action is MainAction.ToggleQueueMembership ||
        action is MainAction.ToggleWantToRead ||
        action is MainAction.MarkFeedEntryFinished ||
        action is MainAction.UnfinishFeedEntry ||
        action is MainAction.QueueVideoOnSmartTube

@Composable
private fun ContextSheetHeaderAndTags(
    entry: InboxEntry,
    allTags: List<String>,
    feedAffinitySummary: String?,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val deArrow = rememberInboxEntryDeArrow(entry)
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top,
            ) {
                ContextSheetLeadingThumbnail(entry = entry, deArrow = deArrow)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text =
                            remember(deArrow.displayTitle) {
                                formatInlineMathAnnotated(deArrow.displayTitle)
                            },
                        color = colors.textPrimary,
                        fontFamily = currentHeadlineFontFamily(),
                        fontSize = 17.5.sp,
                        lineHeight = 23.sp,
                        fontWeight = FontWeight.Normal,
                        modifier = Modifier.semantics { heading() },
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    ContextSheetSourceMetaRow(entry = entry)
                }
                CompactStarAndArchiveButtons(
                    entry = entry,
                    tagPrefix = "sheet",
                    outlined = false,
                    onToggleStar = { onAction(MainAction.ToggleStar(entry.id)) },
                    onToggleArchive = { onAction(MainAction.ToggleArchive(entry)) },
                )
            }
            if (!feedAffinitySummary.isNullOrBlank()) {
                Text(
                    text = "Feed · $feedAffinitySummary",
                    color = colors.textMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().testTag("entry_context_feed_affinity_stat"),
                )
            }
        }
        ContextSheetTagsEditor(
            entry = entry,
            allTags = allTags,
            onAction = onAction,
        )
    }
}

@Composable
private fun ContextSheetLeadingThumbnail(entry: InboxEntry, deArrow: DeArrowUiResult) {
    val isAudioEntry =
        entry.isPlayableAudio || entry.isPodcastEpisode || entry.contentType == ContentType.AUDIO
    val showLandscapeThumb =
        !isAudioEntry &&
            (entry.hasThumbnailSource() || !deArrow.primaryThumbnailUrl.isNullOrBlank())
    if (isAudioEntry) {
        PodcastArtworkBox(entry = entry, size = 48.dp, cornerRadius = RocheCornerRadius.Small)
    } else if (showLandscapeThumb) {
        EntryLandscapeThumbnail(
            entry = entry,
            width = 72.dp,
            height = 48.dp,
            cornerRadius = RocheCornerRadius.Small,
            showBorder = true,
            showDurationBadge = false,
            deArrow = deArrow,
        )
    }
}

@Composable
private fun ContextSheetSourceMetaRow(entry: InboxEntry) {
    val colors = LocalRocheColors.current
    val cleanFeedTitle = remember(entry.feedTitle) { stripInlineMathDelimiters(entry.feedTitle) }
    Row(
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SiteFaviconBadge(
            faviconCandidates = entry.faviconCandidates,
            domain = entry.displayDomain,
            title = cleanFeedTitle,
            size = 14.dp,
        )
        Text(
            text = "$cleanFeedTitle · ${entry.url}",
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
    }
}

@Composable
internal fun ContextSheetTagsEditor(
    entry: InboxEntry,
    allTags: List<String>,
    onAction: (MainAction) -> Unit,
) {
    TagChipsEditor(
        headerLabel = "TAGS (TAP TO TOGGLE)",
        availableTags = allTags,
        inputPlaceholder = "Add new #tag…",
        submitButtonLabel = "Add Tag",
        draftKey = entry.id,
        isChipSelected = { tag -> entry.tags.any { it.equals(tag, ignoreCase = true) } },
        onChipClick = { tag -> onAction(MainAction.ToggleTagOnEntry(entry.id, tag)) },
        onSubmitCustomTag = { tag -> onAction(MainAction.ToggleTagOnEntry(entry.id, tag)) },
        inputTestTag = "entry_tag_input",
        submitTestTag = "entry_tag_add_btn",
    )
}

@Composable
private fun ContextSheetActionsList(
    entry: InboxEntry,
    isInQueue: Boolean,
    isInAudioUpNext: Boolean,
    isDownloadingOffline: Boolean,
    downloadProgress: OfflineDownloadProgress?,
    isSmartTubeConnected: Boolean,
    hasFeedSettings: Boolean,
    isViewingFeed: Boolean,
    foundInLinks: List<ResolvedFoundInLink>,
    onAction: (MainAction) -> Unit,
    onDismissAndAction: (MainAction) -> Unit,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit,
    onShare: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val isLocalPdf = isLocalPdfUrl(entry.url)
    var confirmDeleteEntry by rememberSaveable(entry.id) { mutableStateOf(false) }

    val primaryGroup =
        buildEntryPrimaryActions(
            entry = entry,
            isInQueue = isInQueue,
            isInAudioUpNext = isInAudioUpNext,
            isDownloadingOffline = isDownloadingOffline,
            downloadProgress = downloadProgress,
            isSmartTubeConnected = isSmartTubeConnected,
            accentBlue = colors.accentBlue,
            accentVerdigris = colors.accentVerdigris,
            onAction = onAction,
            onDismissAndAction = onDismissAndAction,
            onOpenVideo = onOpenVideo,
        )
    val secondaryGroup =
        buildEntrySecondaryActions(
            entry = entry,
            isLocalPdf = isLocalPdf,
            hasFeedSettings = hasFeedSettings,
            isViewingFeed = isViewingFeed,
            foundInLinks = foundInLinks,
            onAction = onAction,
            onDismissAndAction = onDismissAndAction,
            onShare = onShare,
            onOpenExternalUrl = onOpenExternalUrl,
        )

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        RocheSheetActionCardGroup(primaryGroup)
        RocheSheetActionCardGroup(secondaryGroup)
        RocheSheetActionCardGroup(
            listOf(
                RocheSheetActionSpec(
                    label = "Delete Entry",
                    textColor = colors.accentIndianRed,
                    onClick = { confirmDeleteEntry = true },
                )
            )
        )
    }
    if (confirmDeleteEntry) {
        val deArrow = rememberInboxEntryDeArrow(entry)
        DestructiveConfirmDialog(
            title = "Delete entry?",
            message =
                "Permanently delete \"${stripInlineMathDelimiters(deArrow.displayTitle)}\" from your library?",
            confirmLabel = "Delete",
            onDismiss = { confirmDeleteEntry = false },
            onConfirm = {
                confirmDeleteEntry = false
                onAction(MainAction.DeleteEntry(entry.id))
            },
        )
    }
}

internal fun buildEntrySecondaryActions(
    entry: InboxEntry,
    isLocalPdf: Boolean,
    hasFeedSettings: Boolean,
    isViewingFeed: Boolean = false,
    foundInLinks: List<ResolvedFoundInLink>,
    onAction: (MainAction) -> Unit,
    onDismissAndAction: (MainAction) -> Unit,
    onShare: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
): List<RocheSheetActionSpec> = buildList {
    add(
        RocheSheetActionSpec(
            label = "Edit Details…",
            onClick = { onAction(MainAction.OpenEditEntrySheet(entry.id)) },
            modifier = Modifier.testTag("context_edit_entry_btn"),
        )
    )
    addFoundInContextActions(entry.id, foundInLinks, onAction, onOpenExternalUrl)
    addSimulcastContextActions(
        entry = entry,
        onAction = onAction,
        onDismissAndAction = onDismissAndAction,
    )
    addDocumentContentActions(entry = entry, onDismissAndAction = onDismissAndAction)
    if (entry.feedId != null) {
        if (!isViewingFeed) {
            add(
                RocheSheetActionSpec(
                    label = resolveEntryViewFeedLabel(entry.feedTitle),
                    onClick = { onAction(MainAction.FilterByFeed(entry.feedId)) },
                    modifier = Modifier.testTag("context_view_feed_btn"),
                )
            )
        }
        if (hasFeedSettings) {
            add(
                RocheSheetActionSpec(
                    label = "Feed Settings…",
                    onClick = { onAction(MainAction.OpenFeedContextSheet(entry.feedId)) },
                    modifier = Modifier.testTag("context_feed_settings_btn"),
                )
            )
        }
    }
    if (!isLocalPdf) {
        add(RocheSheetActionSpec(label = "Share…", onClick = onShare))
    }
    if (!isLocalPdf && entry.url.isNotBlank()) {
        add(
            RocheSheetActionSpec(
                label = "Open Original URL ↗",
                onClick = { onOpenExternalUrl(entry.url) },
            )
        )
    }
    visibleExternalDiscussions(entry).forEach { link ->
        add(
            RocheSheetActionSpec(
                label = "Open ${link.displayLabel} Discussion ↗",
                onClick = { onOpenExternalUrl(link.url) },
            )
        )
    }
}

private const val MAX_CONTEXT_FOUND_IN_ACTIONS = 3

private fun MutableList<RocheSheetActionSpec>.addFoundInContextActions(
    ownerEntryId: String,
    foundInLinks: List<ResolvedFoundInLink>,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val validLinks = foundInLinks.mapNotNull { link ->
        val cleanTitle = stripInlineMathDelimiters(link.source.title).trim()
        val targetId = link.targetEntryId
        val fallbackUrl = sanitizeFoundInExternalUrl(link.source.url)
        if (cleanTitle.isEmpty() || targetId == null && fallbackUrl == null) {
            null
        } else {
            Triple(cleanTitle, targetId, fallbackUrl)
        }
    }
    validLinks.take(MAX_CONTEXT_FOUND_IN_ACTIONS).forEachIndexed {
        idx,
        (cleanTitle, targetId, fallbackUrl) ->
        val suffix = if (targetId == null) " ↗" else ""
        add(
            RocheSheetActionSpec(
                label = "Found in: $cleanTitle$suffix",
                onClick = {
                    if (targetId != null) {
                        onAction(MainAction.OpenReader(targetId, push = true))
                    } else if (fallbackUrl != null) {
                        onOpenExternalUrl(fallbackUrl)
                    }
                },
                modifier = Modifier.testTag("context_found_in_btn_$idx"),
            )
        )
    }
    val overflow = validLinks.size - MAX_CONTEXT_FOUND_IN_ACTIONS
    if (overflow > 0) {
        add(
            RocheSheetActionSpec(
                label = "+$overflow more sources in Reader",
                onClick = { onAction(MainAction.OpenReader(ownerEntryId)) },
                modifier = Modifier.testTag("context_found_in_more_btn"),
            )
        )
    }
}

private fun MutableList<RocheSheetActionSpec>.addSimulcastContextActions(
    entry: InboxEntry,
    onAction: (MainAction) -> Unit,
    onDismissAndAction: (MainAction) -> Unit,
) {
    if (entry.entryKind.isSimulcastLinkable()) {
        add(
            RocheSheetActionSpec(
                label = "Link counterpart…",
                onClick = { onAction(MainAction.OpenLinkEntrySheet(entry.id)) },
                modifier = Modifier.testTag("context_link_counterpart_btn"),
            )
        )
        if (entry.feedId != null) {
            add(
                RocheSheetActionSpec(
                    label = "Link as rebroadcast…",
                    onClick = {
                        onAction(
                            MainAction.OpenLinkEntrySheet(
                                entryId = entry.id,
                                mode = LinkEntrySheetMode.REBROADCAST,
                            )
                        )
                    },
                    modifier = Modifier.testTag("context_link_rebroadcast_btn"),
                )
            )
        }
    }
    if (entry.linkedCount > 0) {
        add(
            RocheSheetActionSpec(
                label = "Split from linked group",
                onClick = { onDismissAndAction(MainAction.SplitEntryFromGroup(entry.id)) },
                modifier = Modifier.testTag("context_split_simulcast_btn"),
            )
        )
    }
}

private fun MutableList<RocheSheetActionSpec>.addDocumentContentActions(
    entry: InboxEntry,
    onDismissAndAction: (MainAction) -> Unit,
) {
    if (isFetchableFullReaderUrl(entry.url, entry.contentType.wireValue)) {
        val fetchLabel =
            if (entry.entryKind == EntryKind.PAPER || entry.contentType == ContentType.PDF) {
                "Fetch Full Paper"
            } else {
                "Fetch Full Article"
            }
        add(
            RocheSheetActionSpec(
                label = fetchLabel,
                onClick = { onDismissAndAction(MainAction.FetchFullArticle(entry.id)) },
                modifier = Modifier.testTag("context_fetch_full_article_btn"),
            )
        )
    }
    if (
        entry.entryKind == EntryKind.PAPER ||
            entry.entryKind == EntryKind.ARTICLE ||
            entry.entryKind == EntryKind.BOOK
    ) {
        add(
            RocheSheetActionSpec(
                label = "↻ Refresh Metadata",
                onClick = { onDismissAndAction(MainAction.RefreshCatalogEntryMetadata(entry.id)) },
                modifier = Modifier.testTag("context_refresh_meta_btn"),
            )
        )
    }
}

private fun buildEntryPrimaryActions(
    entry: InboxEntry,
    isInQueue: Boolean,
    isInAudioUpNext: Boolean,
    isDownloadingOffline: Boolean,
    isSmartTubeConnected: Boolean,
    accentBlue: Color,
    accentVerdigris: Color,
    onAction: (MainAction) -> Unit,
    onDismissAndAction: (MainAction) -> Unit,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit,
    downloadProgress: OfflineDownloadProgress? = null,
): List<RocheSheetActionSpec> = buildList {
    val isPlayableAudio = entry.isPlayableAudio
    val isAudioOnly = entry.contentType == ContentType.AUDIO
    val isVideo = entry.isVideo
    addEntryPlaybackActions(
        entry = entry,
        isPlayableAudio = isPlayableAudio,
        isAudioOnly = isAudioOnly,
        isVideo = isVideo,
        isSmartTubeConnected = isSmartTubeConnected,
        accentBlue = accentBlue,
        onAction = onAction,
        onDismissAndAction = onDismissAndAction,
        onOpenVideo = onOpenVideo,
    )
    addEntryTriageActions(entry, accentVerdigris, onAction)
    add(
        RocheSheetActionSpec(
            label = if (isInQueue) "Remove from Queue" else LABEL_ADD_TO_QUEUE,
            onClick = { onAction(MainAction.ToggleWantToRead(entry.id)) },
            modifier = Modifier.testTag("context_toggle_queue_btn"),
        )
    )
    if (isPlayableAudio) {
        addAudioUpNextSheetActions(entry, isInAudioUpNext, onAction)
    }
    if (!isVideo) {
        add(
            buildOfflineActionSpec(
                entry = entry,
                isAudio = isPlayableAudio,
                isDownloadingOffline = isDownloadingOffline,
                downloadProgress = downloadProgress,
                accentBlue = accentBlue,
                onDismissAndAction = onDismissAndAction,
            )
        )
    }
}

private fun MutableList<RocheSheetActionSpec>.addAudioUpNextSheetActions(
    entry: InboxEntry,
    isInAudioUpNext: Boolean,
    onAction: (MainAction) -> Unit,
) {
    val canQueueAudio = !entry.isArchived && !entry.isFinished
    if (canQueueAudio) {
        add(
            RocheSheetActionSpec(
                label = "Play Next",
                onClick = { onAction(MainAction.AddToQueue(entry.id, playNext = true)) },
                modifier = Modifier.testTag("context_audio_play_next_btn"),
            )
        )
    }
    if (canQueueAudio || isInAudioUpNext) {
        add(
            RocheSheetActionSpec(
                label =
                    if (isInAudioUpNext) "Remove from Audio Up Next" else "Add to Audio Up Next",
                onClick = { onAction(MainAction.ToggleQueueMembership(entry.id)) },
                modifier = Modifier.testTag("context_audio_up_next_btn"),
            )
        )
    }
}

private fun MutableList<RocheSheetActionSpec>.addEntryPlaybackActions(
    entry: InboxEntry,
    isPlayableAudio: Boolean,
    isAudioOnly: Boolean,
    isVideo: Boolean,
    isSmartTubeConnected: Boolean,
    accentBlue: Color,
    onAction: (MainAction) -> Unit,
    onDismissAndAction: (MainAction) -> Unit,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit,
) {
    if (isVideo) {
        if (shouldCastVideoToSmartTube(isSmartTubeConnected, entry.url, entry.entryKind)) {
            addSmartTubeSheetActions(
                request = entry.toSmartTubeVideoRequest(),
                accentBlue = accentBlue,
                castTestTag = "context_cast_smarttube_btn",
                queueTestTag = "context_queue_smarttube_btn",
                onBeforeAction = {},
                onOpenVideo = onOpenVideo,
                onAction = onDismissAndAction,
            )
        }
        add(
            RocheSheetActionSpec(
                label = "Details & Description",
                onClick = { onAction(MainAction.OpenReader(entry.id, forceArticleView = true)) },
                modifier = Modifier.testTag("context_video_details_btn"),
            )
        )
    }
    if (isPlayableAudio) {
        val playLabel = if (entry.isPodcastEpisode) "Play Episode Now" else "Play Audio Now"
        add(
            RocheSheetActionSpec(
                playLabel,
                { onAction(MainAction.PlayAudioEntry(entry.id, true)) },
                accentBlue,
            )
        )
    }
    if (isAudioOnly) {
        add(
            RocheSheetActionSpec(
                "Open Full Show Notes in Reader",
                { onAction(MainAction.OpenReader(entry.id, forceArticleView = true)) },
            )
        )
    }
}

private fun MutableList<RocheSheetActionSpec>.addEntryTriageActions(
    entry: InboxEntry,
    accentVerdigris: Color,
    onAction: (MainAction) -> Unit,
) {
    if (entry.isFinished) {
        add(
            RocheSheetActionSpec(
                "Undo Finished (Mark New)",
                { onAction(MainAction.UnfinishFeedEntry(entry.id)) },
            )
        )
    } else {
        add(
            RocheSheetActionSpec(
                "✓ Mark Finished",
                { onAction(MainAction.MarkFeedEntryFinished(entry.id, rankImmediately = false)) },
                accentVerdigris,
            )
        )
        add(
            RocheSheetActionSpec(
                "Finish & Rank",
                { onAction(MainAction.MarkFeedEntryFinished(entry.id, rankImmediately = true)) },
            )
        )
    }
}

private fun buildOfflineActionSpec(
    entry: InboxEntry,
    isAudio: Boolean,
    isDownloadingOffline: Boolean,
    downloadProgress: OfflineDownloadProgress?,
    accentBlue: Color,
    onDismissAndAction: (MainAction) -> Unit,
): RocheSheetActionSpec {
    val label =
        if (isDownloadingOffline) {
            val status =
                formatCompactDownloadActionLabel(
                    progress = downloadProgress,
                    verb = if (isAudio) "Downloading Audio" else "Saving Offline",
                )
            "$status · Cancel"
        } else {
            resolveOfflineActionLabel(entry, isAudio)
        }
    return RocheSheetActionSpec(
        label = label,
        onClick = {
            val action =
                if (isDownloadingOffline) {
                    MainAction.CancelOfflineDownload(entry.id)
                } else {
                    MainAction.ToggleOfflineCache(entry.id)
                }
            onDismissAndAction(action)
        },
        textColor = if (isDownloadingOffline) accentBlue else null,
        isLoading = isDownloadingOffline,
        allowClickWhenLoading = isDownloadingOffline,
        leadingContent =
            if (isDownloadingOffline) {
                {
                    OfflineDownloadRingIndicator(
                        progress = downloadProgress,
                        size = 16.dp,
                        strokeWidth = 2.dp,
                    )
                }
            } else {
                null
            },
        modifier = Modifier.testTag("context_offline_action_btn"),
    )
}

private fun resolveOfflineActionLabel(entry: InboxEntry, isAudio: Boolean): String =
    when {
        isAudio && entry.isCachedOffline -> "Delete Local Audio Download"
        isAudio -> "Download Audio for Offline Playback"
        entry.isCachedOffline -> "Remove Offline Copy"
        else -> "Save Offline Copy"
    }
