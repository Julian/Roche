package com.grayvines.roche.ui.inbox

import android.content.ClipData
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.extractYoutubePlaylistId
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.isArxivUrl
import com.grayvines.roche.core.isLikelyFeedUrl
import com.grayvines.roche.core.isLocalPdfUrl
import com.grayvines.roche.core.isYoutubeChannelOrFeed
import com.grayvines.roche.core.resolveFeedExternalLabel
import com.grayvines.roche.core.resolveFeedExternalUrl
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.BATCH_DISMISS_OLDER_THAN_30_DAYS
import com.grayvines.roche.data.BATCH_DISMISS_OLDER_THAN_7_DAYS
import com.grayvines.roche.data.InboxBatchDismissSummary
import com.grayvines.roche.data.feeds.normalizeUserSubmittedUrl
import com.grayvines.roche.data.isYoutubeFeedInput
import com.grayvines.roche.media.isExtractableArticleUrl
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.model.isSimulcastLinkable
import com.grayvines.roche.model.podcastSettings
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.playback.smarttube.shouldCastVideoToSmartTube
import com.grayvines.roche.playback.smarttube.toSmartTubeVideoRequest
import com.grayvines.roche.ui.boards.visibleExternalDiscussions
import com.grayvines.roche.ui.components.CompactStarAndArchiveButtons
import com.grayvines.roche.ui.components.DeArrowUiResult
import com.grayvines.roche.ui.components.EntryLandscapeThumbnail
import com.grayvines.roche.ui.components.FeedListAvatar
import com.grayvines.roche.ui.components.FilterChipPill
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.PodcastArtworkBox
import com.grayvines.roche.ui.components.RocheActionPillVisual
import com.grayvines.roche.ui.components.RocheAlertDialog
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheFormModalBottomSheet
import com.grayvines.roche.ui.components.RocheOutlinedTextField
import com.grayvines.roche.ui.components.RocheSegmentedOption
import com.grayvines.roche.ui.components.RocheSegmentedTrack
import com.grayvines.roche.ui.components.RocheSheetActionCardGroup
import com.grayvines.roche.ui.components.RocheSheetActionSpec
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.SettingToggleRow
import com.grayvines.roche.ui.components.SheetActionFooter
import com.grayvines.roche.ui.components.SheetUnsavedGuardScope
import com.grayvines.roche.ui.components.SiteFaviconBadge
import com.grayvines.roche.ui.components.TagChipsEditor
import com.grayvines.roche.ui.components.TrackUnsavedChanges
import com.grayvines.roche.ui.components.addSmartTubeSheetActions
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.components.formatRelativeTimeAgo
import com.grayvines.roche.ui.components.rememberInboxEntryDeArrow
import com.grayvines.roche.ui.components.resolveVideoOpenCallback
import com.grayvines.roche.ui.shell.AddSheetMode
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheCornerRadius
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import java.net.URI
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
    isSmartTubeConnected: Boolean = false,
    hasFeedSettings: Boolean = false,
) {
    val allTags = remember(availableTags, entry.tags) { (availableTags + entry.tags).distinct() }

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
            isSmartTubeConnected = isSmartTubeConnected,
            hasFeedSettings = hasFeedSettings,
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
    isSmartTubeConnected: Boolean,
    hasFeedSettings: Boolean,
) {
    val guardedAction: (MainAction) -> Unit = { action ->
        if (closesEntryContextSheet(action)) {
            guard.confirmDiscardBefore { onAction(action) }
        } else {
            onAction(action)
        }
    }
    val dismissAndRun: (() -> Unit) -> Unit = { block ->
        guard.confirmDiscardBefore {
            onAction(MainAction.CloseContextSheet)
            block()
        }
    }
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
            onAction = guardedAction,
        )
        ContextSheetActionsList(
            entry = entry,
            isInQueue = isInQueue,
            isInAudioUpNext = isInAudioUpNext,
            isDownloadingOffline = isDownloadingOffline,
            isSmartTubeConnected = isSmartTubeConnected,
            hasFeedSettings = hasFeedSettings,
            onAction = guardedAction,
            onDismissAndAction = { action -> dismissAndRun { onAction(action) } },
            onOpenVideo = { req -> dismissAndRun { rawOnOpenVideo(req) } },
            onShare = { dismissAndRun { onShareEntry(entry) } },
            onOpenExternalUrl = { url -> dismissAndRun { onOpenExternalUrl(url) } },
        )
        Spacer(modifier = Modifier.height(16.dp))
    }
}

private fun closesEntryContextSheet(action: MainAction): Boolean =
    action is MainAction.OpenEditEntrySheet ||
        action is MainAction.OpenFeedContextSheet ||
        action is MainAction.OpenLinkEntrySheet ||
        action is MainAction.FilterByFeed ||
        action is MainAction.OpenReader ||
        action is MainAction.PlayAudioEntry ||
        action is MainAction.ToggleArchive ||
        action is MainAction.ToggleWantToRead ||
        action is MainAction.MarkFeedEntryFinished ||
        action is MainAction.UnfinishFeedEntry ||
        action is MainAction.QueueVideoOnSmartTube ||
        action is MainAction.CloseContextSheet

@Composable
private fun ContextSheetHeaderAndTags(
    entry: InboxEntry,
    allTags: List<String>,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val deArrow = rememberInboxEntryDeArrow(entry)
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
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
                )
                Spacer(modifier = Modifier.height(4.dp))
                ContextSheetSourceMetaRow(entry = entry)
            }
            CompactStarAndArchiveButtons(
                entry = entry,
                tagPrefix = "sheet",
                onToggleStar = { onAction(MainAction.ToggleStar(entry.id)) },
                onToggleArchive = { onAction(MainAction.ToggleArchive(entry)) },
            )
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
    isSmartTubeConnected: Boolean,
    hasFeedSettings: Boolean,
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

private fun buildEntrySecondaryActions(
    entry: InboxEntry,
    isLocalPdf: Boolean,
    hasFeedSettings: Boolean,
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
    addSimulcastContextActions(
        entry = entry,
        onAction = onAction,
        onDismissAndAction = onDismissAndAction,
    )
    addDocumentContentActions(entry = entry, onDismissAndAction = onDismissAndAction)
    if (entry.feedId != null) {
        add(
            RocheSheetActionSpec(
                label = "Filter Inbox by ${stripInlineMathDelimiters(entry.feedTitle)}",
                onClick = { onAction(MainAction.FilterByFeed(entry.feedId)) },
            )
        )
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
    if (isExtractableArticleUrl(entry.url, entry.contentType.wireValue)) {
        add(
            RocheSheetActionSpec(
                label = "Fetch Full Article",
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
    add(
        RocheSheetActionSpec(
            if (entry.isDismissed) "Mark New" else "Dismiss",
            { onAction(MainAction.ToggleArchive(entry)) },
        )
    )
}

private fun buildOfflineActionSpec(
    entry: InboxEntry,
    isAudio: Boolean,
    isDownloadingOffline: Boolean,
    accentBlue: Color,
    onDismissAndAction: (MainAction) -> Unit,
): RocheSheetActionSpec {
    val label =
        if (isDownloadingOffline) {
            if (isAudio) "Downloading Audio…" else "Saving Offline Copy…"
        } else {
            resolveOfflineActionLabel(entry, isAudio)
        }
    return RocheSheetActionSpec(
        label = label,
        onClick = {
            if (!isDownloadingOffline) {
                onDismissAndAction(MainAction.ToggleOfflineCache(entry.id))
            }
        },
        textColor = if (isDownloadingOffline) accentBlue else null,
        isLoading = isDownloadingOffline,
    )
}

private fun resolveOfflineActionLabel(entry: InboxEntry, isAudio: Boolean): String =
    when {
        isAudio && entry.isCachedOffline -> "Delete Local Audio Download"
        isAudio -> "Download Audio for Offline Playback"
        entry.isCachedOffline -> "Remove Offline Copy"
        else -> "Save Offline Copy"
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FeedContextBottomSheet(
    feed: FeedItem,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    batchDismissSummary: InboxBatchDismissSummary? = null,
    availableTags: List<String> = emptyList(),
    defaultVolumeBoost: VolumeBoost = VolumeBoost.DEFAULT_FOR_PODCAST,
    isBackfilling: Boolean = false,
    hasMoreBackfill: Boolean = true,
    isBackfillEnabled: Boolean = !isBackfilling && hasMoreBackfill,
) {
    RocheFormModalBottomSheet(
        hasUnsavedChanges = false,
        guardKey = feed.id,
        onDismiss = { onAction(MainAction.CloseFeedContextSheet) },
    ) { guard ->
        FeedContextSheetBody(
            feed = feed,
            batchDismissSummary = batchDismissSummary,
            guard = guard,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
            availableTags = availableTags,
            defaultVolumeBoost = defaultVolumeBoost,
            isBackfilling = isBackfilling,
            hasMoreBackfill = hasMoreBackfill,
            isBackfillEnabled = isBackfillEnabled,
        )
    }
}

@Composable
private fun FeedContextSheetBody(
    feed: FeedItem,
    batchDismissSummary: InboxBatchDismissSummary?,
    guard: SheetUnsavedGuardScope,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    availableTags: List<String>,
    defaultVolumeBoost: VolumeBoost,
    isBackfilling: Boolean,
    hasMoreBackfill: Boolean,
    isBackfillEnabled: Boolean,
) {
    val colors = LocalRocheColors.current
    val guardedAction: (MainAction) -> Unit = { action ->
        if (closesFeedContextSheet(action)) {
            guard.confirmDiscardBefore { onAction(action) }
        } else {
            onAction(action)
        }
    }
    val dismissAndAction: (MainAction) -> Unit = { action ->
        guard.confirmDiscardBefore {
            onAction(MainAction.CloseFeedContextSheet)
            onAction(action)
        }
    }
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 10.dp)
                .testTag("feed_context_bottom_sheet"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        FeedContextHeaderRow(feed = feed)
        FeedHealthDetailsCard(
            feed = feed,
            onRetryRefresh = { dismissAndAction(MainAction.RefreshFeed(feed.id)) },
        )
        FeedContextConfigSections(
            feed = feed,
            availableTags = availableTags,
            defaultVolumeBoost = defaultVolumeBoost,
            onAction = onAction,
        )
        HorizontalDivider(color = colors.border, thickness = 1.dp)
        FeedContextActionsList(
            feed = feed,
            batchDismissSummary = batchDismissSummary,
            isBackfilling = isBackfilling,
            hasMoreBackfill = hasMoreBackfill,
            isBackfillEnabled = isBackfillEnabled,
            onAction = guardedAction,
            onDismissAndAction = dismissAndAction,
            onOpenExternalUrl = { url ->
                guard.confirmDiscardBefore {
                    onAction(MainAction.CloseFeedContextSheet)
                    onOpenExternalUrl(url)
                }
            },
        )
        Spacer(modifier = Modifier.height(14.dp))
    }
}

@Composable
private fun FeedContextConfigSections(
    feed: FeedItem,
    availableTags: List<String>,
    defaultVolumeBoost: VolumeBoost,
    onAction: (MainAction) -> Unit,
) {
    FeedRenameRow(feed = feed, onAction = onAction)
    FeedUrlEditorSection(feed = feed, onAction = onAction)
    FeedTypeSelectorSection(feed = feed, onAction = onAction)
    FeedInboxVisibilitySection(feed = feed, onAction = onAction)
    FeedPodcastSettingsSection(
        feed = feed,
        onAction = onAction,
        defaultVolumeBoost = defaultVolumeBoost,
    )
    FeedRssSettingsSection(feed = feed, onAction = onAction)
    FeedYoutubeSettingsSection(feed = feed, onAction = onAction)
    FeedBulkTagRow(feed = feed, availableTags = availableTags, onAction = onAction)
}

private fun closesFeedContextSheet(action: MainAction): Boolean =
    action is MainAction.FilterByFeed ||
        action is MainAction.OpenFeedLinksSheet ||
        action is MainAction.ToggleFeedArchive ||
        action is MainAction.ArchiveFeedUnread ||
        action is MainAction.CloseFeedContextSheet

@Composable
internal fun FeedContextHeaderRow(feed: FeedItem) {
    val colors = LocalRocheColors.current
    val cleanFeedTitle = remember(feed.title) { stripInlineMathDelimiters(feed.title) }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        FeedListAvatar(
            feed = feed,
            coverSize = 40.dp,
            fallbackFaviconSize = 28.dp,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = cleanFeedTitle,
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 17.5.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${feed.feedType.wireValue.uppercase()} · ${feed.displayDomain}",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun FeedRenameRow(
    feed: FeedItem,
    onAction: (MainAction) -> Unit,
) {
    var syncedTitle by rememberSaveable(feed.id) { mutableStateOf(feed.title) }
    var titleDraft by rememberSaveable(feed.id) { mutableStateOf(feed.title) }
    LaunchedEffect(feed.id, feed.title) {
        if (titleDraft.trim() == syncedTitle.trim()) {
            titleDraft = feed.title
        }
        syncedTitle = feed.title
    }
    val trimmed = titleDraft.trim()
    val hasTitleChanges = trimmed != feed.title.trim()
    val canRename = trimmed.isNotBlank() && hasTitleChanges
    TrackUnsavedChanges(key = "feed_rename_${feed.id}", isDirty = hasTitleChanges)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RocheOutlinedTextField(
            value = titleDraft,
            onValueChange = { titleDraft = it },
            label = { Text("Display Title", fontSize = 12.sp) },
            singleLine = true,
            modifier = Modifier.weight(1f).testTag("feed_rename_input"),
        )
        HeaderActionButton(
            label = "Rename",
            style = if (canRename) RocheButtonStyle.PRIMARY else RocheButtonStyle.SECONDARY,
            enabled = canRename,
            onClick = {
                if (canRename) {
                    syncedTitle = trimmed
                    onAction(MainAction.RenameFeed(feedId = feed.id, newTitle = trimmed))
                }
            },
            modifier = Modifier.testTag("feed_rename_save_btn"),
        )
    }
}

@Composable
internal fun FeedUrlEditorSection(
    feed: FeedItem,
    onAction: (MainAction) -> Unit,
) {
    val clipboard = LocalClipboard.current
    val coroutineScope = rememberCoroutineScope()
    var syncedUrl by rememberSaveable(feed.id) { mutableStateOf(feed.url) }
    var urlDraft by rememberSaveable(feed.id) { mutableStateOf(feed.url) }
    LaunchedEffect(feed.id, feed.url) {
        if (urlDraft.trim() == syncedUrl.trim()) {
            urlDraft = feed.url
        }
        syncedUrl = feed.url
    }
    var copiedTick by remember(feed.id) { mutableIntStateOf(0) }
    var isCopied by remember(feed.id) { mutableStateOf(false) }

    LaunchedEffect(copiedTick) {
        if (copiedTick > 0) {
            isCopied = true
            delay(COPIED_FEED_URL_DURATION_MS)
            isCopied = false
        }
    }

    val trimmedDraft = urlDraft.trim()
    val hasUrlChanges = trimmedDraft.isNotEmpty() && trimmedDraft != feed.url
    val hasUnsavedUrlDraft = trimmedDraft != feed.url.trim()
    TrackUnsavedChanges(key = "feed_url_${feed.id}", isDirty = hasUnsavedUrlDraft)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FeedUrlHeaderRow(
            isCopied = isCopied,
            onCopy = {
                val toCopy = trimmedDraft.ifEmpty { feed.url }
                if (toCopy.isNotEmpty()) {
                    coroutineScope.launch {
                        runCatching {
                            clipboard.setClipEntry(
                                ClipEntry(ClipData.newPlainText("Feed URL", toCopy))
                            )
                        }
                            .onSuccess { copiedTick++ }
                    }
                }
            },
        )
        FeedUrlInputRow(
            urlDraft = urlDraft,
            hasUrlChanges = hasUrlChanges,
            onUrlChange = { urlDraft = it.replace("\n", "").replace("\r", "") },
            onSave = {
                if (hasUrlChanges) {
                    syncedUrl = trimmedDraft
                    onAction(MainAction.UpdateFeedUrl(feedId = feed.id, newUrl = trimmedDraft))
                }
            },
        )
    }
}

@Composable
private fun FeedUrlInputRow(
    urlDraft: String,
    hasUrlChanges: Boolean,
    onUrlChange: (String) -> Unit,
    onSave: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RocheOutlinedTextField(
            value = urlDraft,
            onValueChange = onUrlChange,
            label = { Text("Feed URL", fontSize = 12.sp) },
            textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
            keyboardOptions =
                KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
            maxLines = 3,
            modifier = Modifier.weight(1f).testTag("feed_url_input"),
        )
        HeaderActionButton(
            label = "Save",
            style = if (hasUrlChanges) RocheButtonStyle.PRIMARY else RocheButtonStyle.SECONDARY,
            enabled = hasUrlChanges,
            onClick = onSave,
            modifier = Modifier.testTag("feed_url_save_btn"),
        )
    }
}

@Composable
private fun FeedUrlHeaderRow(
    isCopied: Boolean,
    onCopy: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "FEED URL",
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
        )
        HeaderActionButton(
            label = if (isCopied) "Copied ✓" else "Copy URL",
            onClick = onCopy,
            modifier = Modifier.testTag("feed_url_copy_btn"),
        )
    }
}

private const val COPIED_FEED_URL_DURATION_MS = 1_800L
private const val LABEL_ADD_TO_QUEUE = "Add to Queue"
private const val LABEL_SHOW_IN_INBOX = "Show in Inbox"
private const val SUBTITLE_SHOW_IN_INBOX =
    "New items appear in your Inbox stream. You can still view them by opening this feed."

@Composable
internal fun FeedInboxVisibilitySection(
    feed: FeedItem,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val hasTypeSettingsBelow =
        feed.feedType == FeedType.RSS ||
            feed.feedType == FeedType.YOUTUBE ||
            feed.feedType == FeedType.PODCAST ||
            feed.podcastSettings.hasNonDefaultSettings
    HorizontalDivider(color = colors.border, thickness = 1.dp)
    SettingToggleRow(
        title = LABEL_SHOW_IN_INBOX,
        subtitle = SUBTITLE_SHOW_IN_INBOX,
        checked = feed.showInInbox,
        onCheckedChange = { enabled ->
            onAction(MainAction.SetFeedShowInInbox(feedId = feed.id, showInInbox = enabled))
        },
        modifier = Modifier.testTag("feed_show_in_inbox_toggle"),
    )
    if (!hasTypeSettingsBelow) {
        HorizontalDivider(color = colors.border, thickness = 1.dp)
    }
}

@Composable
internal fun FeedTypeSelectorSection(
    feed: FeedItem,
    onAction: (MainAction) -> Unit,
) {
    if (feed.feedType != FeedType.RSS && feed.feedType != FeedType.PODCAST) return
    val colors = LocalRocheColors.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = "FEED TYPE",
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
        )
        RocheSegmentedTrack(modifier = Modifier.fillMaxWidth()) {
            RocheSegmentedOption(
                label = "RSS / Blog",
                selected = feed.feedType == FeedType.RSS,
                onClick = {
                    if (feed.feedType != FeedType.RSS) {
                        onAction(MainAction.SetFeedType(feedId = feed.id, feedType = FeedType.RSS))
                    }
                },
                modifier = Modifier.weight(1f).testTag("feed_type_rss_chip"),
            )
            RocheSegmentedOption(
                label = "Podcast",
                selected = feed.feedType == FeedType.PODCAST,
                onClick = {
                    if (feed.feedType != FeedType.PODCAST) {
                        onAction(
                            MainAction.SetFeedType(feedId = feed.id, feedType = FeedType.PODCAST)
                        )
                    }
                },
                modifier = Modifier.weight(1f).testTag("feed_type_podcast_chip"),
            )
        }
    }
}

@Composable
internal fun FeedRssSettingsSection(
    feed: FeedItem,
    onAction: (MainAction) -> Unit,
) {
    if (feed.feedType != FeedType.RSS) return
    val colors = LocalRocheColors.current
    HorizontalDivider(color = colors.border, thickness = 1.dp)
    SettingToggleRow(
        title = "Fetch full articles",
        subtitle =
            "Fetch the original web page for new articles from ${stripInlineMathDelimiters(feed.title)}",
        checked = feed.fetchFullContent,
        onCheckedChange = { enabled ->
            onAction(
                MainAction.SetFeedFetchFullContent(feedId = feed.id, fetchFullContent = enabled)
            )
        },
        modifier = Modifier.testTag("feed_fetch_full_content_toggle"),
    )
    HorizontalDivider(color = colors.border, thickness = 1.dp)
}

@Composable
internal fun FeedYoutubeSettingsSection(
    feed: FeedItem,
    onAction: (MainAction) -> Unit,
) {
    if (feed.feedType != FeedType.YOUTUBE) return
    val colors = LocalRocheColors.current
    val sourceNoun = if (extractYoutubePlaylistId(feed.url) != null) "playlist" else "channel"
    HorizontalDivider(color = colors.border, thickness = 1.dp)
    SettingToggleRow(
        title = "Include YouTube Shorts",
        subtitle =
            "Include Shorts from ${stripInlineMathDelimiters(feed.title)} when polling this $sourceNoun",
        checked = feed.includeShorts,
        onCheckedChange = { enabled ->
            onAction(MainAction.SetFeedIncludeShorts(feedId = feed.id, includeShorts = enabled))
        },
        modifier = Modifier.testTag("feed_include_shorts_toggle"),
    )
    HorizontalDivider(color = colors.border, thickness = 1.dp)
}

@Composable
internal fun FeedBulkTagRow(
    feed: FeedItem,
    availableTags: List<String>,
    onAction: (MainAction) -> Unit,
) {
    TagChipsEditor(
        headerLabel = "TAG ACTIVE FEED ITEMS",
        availableTags = availableTags,
        inputPlaceholder = "Apply #tag to feed items…",
        submitButtonLabel = "Tag Feed",
        draftKey = feed.id,
        chipLabel = { "+ #$it" },
        onChipClick = { tag ->
            onAction(MainAction.ApplyTagToFeed(feedId = feed.id, tagName = tag))
        },
        onSubmitCustomTag = { tag ->
            onAction(MainAction.ApplyTagToFeed(feedId = feed.id, tagName = tag))
        },
        inputTestTag = "feed_tag_input",
        submitTestTag = "feed_tag_apply_btn",
    )
}

@Composable
internal fun FeedContextActionsList(
    feed: FeedItem,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    batchDismissSummary: InboxBatchDismissSummary? = null,
    isBackfilling: Boolean = false,
    hasMoreBackfill: Boolean = true,
    isBackfillEnabled: Boolean = !isBackfilling && hasMoreBackfill,
    onDismissAndAction: (MainAction) -> Unit = { next ->
        onAction(MainAction.CloseFeedContextSheet)
        onAction(next)
    },
) {
    val colors = LocalRocheColors.current
    val effectiveSummary =
        batchDismissSummary ?: InboxBatchDismissSummary(dismissibleCount = feed.unreadCount)
    var confirmDeleteFeed by rememberSaveable(feed.id) { mutableStateOf(false) }
    var pendingDismissConfirm by
        rememberSaveable(feed.id, stateSaver = pendingBatchDismissConfirmSaver) {
            mutableStateOf(null)
        }
    val feedActions =
        buildFeedPrimaryActions(
            feed = feed,
            dismissSummary = effectiveSummary,
            isBackfilling = isBackfilling,
            hasMoreBackfill = hasMoreBackfill,
            isBackfillEnabled = isBackfillEnabled,
            disabledTextColor = colors.textSecondary,
            onRequestBatchDismiss = { days ->
                pendingDismissConfirm = effectiveSummary.toPendingConfirm(days)
            },
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
            onDismissAndAction = onDismissAndAction,
        )
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        RocheSheetActionCardGroup(feedActions)
        FeedUnsubscribeActionCard(feedId = feed.id, onClick = { confirmDeleteFeed = true })
    }
    FeedContextConfirmDialogs(
        feed = feed,
        pendingDismissConfirm = pendingDismissConfirm,
        confirmDeleteFeed = confirmDeleteFeed,
        onDismissArchiveUnread = { pendingDismissConfirm = null },
        onDismissDeleteFeed = { confirmDeleteFeed = false },
        onAction = onAction,
    )
}

@Composable
private fun FeedUnsubscribeActionCard(feedId: String, onClick: () -> Unit) {
    val colors = LocalRocheColors.current
    RocheSheetActionCardGroup(
        listOf(
            RocheSheetActionSpec(
                label = "Unsubscribe from Feed",
                textColor = colors.accentIndianRed,
                onClick = onClick,
                modifier = Modifier.testTag("delete_feed_$feedId"),
            )
        )
    )
}

@Composable
private fun FeedContextConfirmDialogs(
    feed: FeedItem,
    pendingDismissConfirm: PendingBatchDismissConfirm?,
    confirmDeleteFeed: Boolean,
    onDismissArchiveUnread: () -> Unit,
    onDismissDeleteFeed: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val cleanFeedTitle = stripInlineMathDelimiters(feed.title)
    pendingDismissConfirm?.let { confirm ->
        val copy = buildBatchDismissDialogCopy(confirm, cleanFeedTitle)
        BulkDismissConfirmDialog(
            count = confirm.count,
            protectedCount = confirm.protectedCount,
            title = copy.title,
            message = copy.message,
            confirmLabel = copy.confirmLabel,
            confirmTestTag = "confirm_archive_feed_unread_${feed.id}",
            onDismiss = onDismissArchiveUnread,
            onConfirm = {
                onDismissArchiveUnread()
                onAction(
                    MainAction.ArchiveFeedUnread(
                        feedId = feed.id,
                        olderThanDays = confirm.olderThanDays,
                        cutoffIso = confirm.cutoffIso,
                        expectedMaxCount = confirm.count,
                    )
                )
            },
        )
    }
    if (confirmDeleteFeed) {
        DestructiveConfirmDialog(
            title = "Unsubscribe from feed?",
            message =
                "Unsubscribe from \"$cleanFeedTitle\" and remove its entries from your Inbox?",
            confirmLabel = "Unsubscribe",
            confirmTestTag = "confirm_delete_feed_${feed.id}",
            onDismiss = onDismissDeleteFeed,
            onConfirm = {
                onDismissDeleteFeed()
                onAction(MainAction.DeleteFeed(feed.id))
            },
        )
    }
}

private fun buildFeedPrimaryActions(
    feed: FeedItem,
    dismissSummary: InboxBatchDismissSummary,
    isBackfilling: Boolean,
    hasMoreBackfill: Boolean,
    isBackfillEnabled: Boolean,
    disabledTextColor: Color,
    onRequestBatchDismiss: (Int?) -> Unit,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onDismissAndAction: (MainAction) -> Unit,
): List<RocheSheetActionSpec> = buildList {
    add(
        RocheSheetActionSpec(
            label = "View Feed Items (${feed.unreadCount} new)",
            onClick = { onAction(MainAction.FilterByFeed(feed.id)) },
        )
    )
    addFeedBatchDismissActions(dismissSummary, onRequestBatchDismiss)
    if (!feed.isPaused) {
        add(
            RocheSheetActionSpec(
                label = "Refresh Feed Now",
                onClick = { onDismissAndAction(MainAction.RefreshFeed(feed.id)) },
                modifier = Modifier.testTag("feed_refresh_now_btn"),
            )
        )
    }
    if (feed.feedType == FeedType.YOUTUBE) {
        add(
            buildYoutubeBackfillFeedAction(
                feed = feed,
                isBackfilling = isBackfilling,
                hasMoreBackfill = hasMoreBackfill,
                isBackfillEnabled = isBackfillEnabled,
                disabledTextColor = disabledTextColor,
                onDismissAndAction = onDismissAndAction,
            )
        )
    }
    addFeedUtilityActions(feed = feed, onAction = onAction, onOpenExternalUrl = onOpenExternalUrl)
}

private fun MutableList<RocheSheetActionSpec>.addFeedBatchDismissActions(
    summary: InboxBatchDismissSummary,
    onRequestBatchDismiss: (Int?) -> Unit,
) {
    if (summary.olderThan7DaysCount > 0) {
        add(
            RocheSheetActionSpec(
                label =
                    "Dismiss Older Than 7 Days (${formatIntegerCount(summary.olderThan7DaysCount)})",
                onClick = { onRequestBatchDismiss(BATCH_DISMISS_OLDER_THAN_7_DAYS) },
                modifier = Modifier.testTag("feed_archive_older_7d_btn"),
            )
        )
    }
    if (summary.olderThan30DaysCount > 0) {
        add(
            RocheSheetActionSpec(
                label =
                    "Dismiss Older Than 30 Days (${formatIntegerCount(summary.olderThan30DaysCount)})",
                onClick = { onRequestBatchDismiss(BATCH_DISMISS_OLDER_THAN_30_DAYS) },
                modifier = Modifier.testTag("feed_archive_older_30d_btn"),
            )
        )
    }
    if (summary.dismissibleCount > 0) {
        add(
            RocheSheetActionSpec(
                label = "Dismiss All New in Feed (${formatIntegerCount(summary.dismissibleCount)})",
                onClick = { onRequestBatchDismiss(null) },
                modifier = Modifier.testTag("feed_archive_unread_btn"),
            )
        )
    }
}

private fun MutableList<RocheSheetActionSpec>.addFeedUtilityActions(
    feed: FeedItem,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    if (feed.feedType != FeedType.SAVED) {
        add(
            RocheSheetActionSpec(
                label = "Manage linked feeds…",
                onClick = { onAction(MainAction.OpenFeedLinksSheet(preselectedFeedId = feed.id)) },
                modifier = Modifier.testTag("feed_manage_linked_feeds_btn"),
            )
        )
    }
    val externalUrl = resolveFeedExternalUrl(feedUrl = feed.url, siteUrl = feed.siteUrl)
    add(
        RocheSheetActionSpec(
            label = resolveFeedExternalLabel(externalUrl),
            onClick = { onOpenExternalUrl(externalUrl) },
        )
    )
    add(
        RocheSheetActionSpec(
            label = if (feed.isPaused) "Resume Feed" else "Pause Feed",
            onClick = { onAction(MainAction.ToggleFeedArchive(feed.id)) },
            modifier = Modifier.testTag("toggle_archive_feed_${feed.id}"),
        )
    )
}

private fun buildYoutubeBackfillFeedAction(
    feed: FeedItem,
    isBackfilling: Boolean,
    hasMoreBackfill: Boolean,
    isBackfillEnabled: Boolean,
    disabledTextColor: Color,
    onDismissAndAction: (MainAction) -> Unit,
): RocheSheetActionSpec {
    val effectiveEnabled = isBackfillEnabled && !isBackfilling && hasMoreBackfill
    val label =
        when {
            isBackfilling -> "Loading Older Videos…"
            !hasMoreBackfill -> "All Available Videos Loaded"
            else -> "Load Older Videos"
        }
    return RocheSheetActionSpec(
        label = label,
        onClick = {
            if (effectiveEnabled) {
                onDismissAndAction(MainAction.BackfillYoutubeFeed(feed.id))
            }
        },
        textColor = if (effectiveEnabled) null else disabledTextColor,
        isLoading = isBackfilling,
        enabled = effectiveEnabled,
        modifier = Modifier.testTag("feed_load_older_videos_btn"),
    )
}

@Composable
private fun DestructiveConfirmDialog(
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

@Composable
private fun FeedHealthDetailsCard(
    feed: FeedItem,
    onRetryRefresh: () -> Unit,
) {
    val lastPolledLabel = remember(feed.lastPolled) { formatFeedPolledLabel(feed.lastPolled) }
    val errorText = feed.lastError?.trim()?.takeIf { it.isNotEmpty() }
    if (errorText == null && feed.lastPolled.isNullOrBlank()) return
    val canRetry = errorText != null && !feed.isArchived
    val clickMod =
        if (canRetry) {
            Modifier.heightIn(min = 48.dp)
                .clickable(
                    role = Role.Button,
                    onClickLabel = "Retry refresh",
                    onClick = onRetryRefresh,
                )
                .testTag("feed_retry_now_btn")
        } else {
            Modifier
        }

    RocheSurfaceCard(modifier = Modifier.testTag("feed_health_card_${feed.id}")) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .then(clickMod)
                    .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FeedHealthHeaderRow(
                lastPolledLabel = lastPolledLabel,
                consecutiveFailures = feed.consecutiveFailures,
            )
            if (errorText != null) {
                FeedHealthErrorBlock(feed = feed, errorText = errorText)
            }
        }
    }
}

@Composable
private fun FeedHealthHeaderRow(
    lastPolledLabel: String,
    consecutiveFailures: Int,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Last polled: $lastPolledLabel",
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
        )
        if (consecutiveFailures > 0) {
            val failWord = if (consecutiveFailures == 1) "failure" else "failures"
            Text(
                text = "$consecutiveFailures $failWord",
                color = colors.accentIndianRed,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
        }
    }
}

@Composable
private fun FeedHealthErrorBlock(
    feed: FeedItem,
    errorText: String,
) {
    val colors = LocalRocheColors.current
    Text(
        text = errorText,
        color = colors.accentIndianRed,
        fontSize = 12.sp,
        lineHeight = 17.sp,
        modifier = Modifier.testTag("feed_full_error_text"),
    )
    if (!feed.isArchived) {
        RocheActionPillVisual(
            label = "↻ Retry Now",
            style = RocheButtonStyle.PRIMARY,
            clearSemantics = true,
        )
    }
}

private fun formatFeedPolledLabel(lastPolledIso: String?): String =
    formatRelativeTimeAgo(isoTimestamp = lastPolledIso, fallback = "Never")

internal fun hasAddUrlSheetUnsavedChanges(
    url: String,
    title: String,
    tags: String,
    initialUrl: String,
    initialTitle: String,
    mode: AddSheetMode = AddSheetMode.WANT_TO_READ,
    initialMode: AddSheetMode = mode,
    feedType: FeedType = FeedType.RSS,
    initialFeedType: FeedType = feedType,
    showInInbox: Boolean = true,
): Boolean {
    val isFeedMode = mode == AddSheetMode.SUBSCRIBE_FEED
    val tagsDirty = !isFeedMode && tags.trim().isNotEmpty()
    val feedOptionsDirty = isFeedMode && (feedType != initialFeedType || !showInInbox)
    val hasAnyContent =
        url.isNotBlank() ||
            title.isNotBlank() ||
            tags.isNotBlank() ||
            initialUrl.isNotBlank() ||
            initialTitle.isNotBlank()
    val modeDirty = mode != initialMode && hasAnyContent
    return url.trim() != initialUrl.trim() ||
        title.trim() != initialTitle.trim() ||
        tagsDirty ||
        modeDirty ||
        feedOptionsDirty
}

private class AddSheetDraftState(
    val url: MutableState<String>,
    val title: MutableState<String>,
    val tags: MutableState<String>,
    val mode: MutableState<AddSheetMode>,
    val modeManuallyPicked: MutableState<Boolean>,
    val treatAsPodcast: MutableState<Boolean>,
    val showInInbox: MutableState<Boolean>,
    private val initialMode: AddSheetMode,
) {
    val detectedFeedType: FeedType?
        get() = detectAutoSubscribeFeedType(url.value)

    val effectiveFeedType: FeedType
        get() = resolveEffectiveAddFeedType(url.value, treatAsPodcast.value)

    fun updateUrl(next: String) {
        url.value = next
        mode.value =
            resolveAddSheetModeForUrl(
                nextUrl = next,
                currentMode = mode.value,
                initialMode = initialMode,
                modeManuallyPicked = modeManuallyPicked.value,
            )
    }

    fun selectMode(nextMode: AddSheetMode) {
        mode.value = nextMode
        modeManuallyPicked.value = nextMode != initialMode
    }
}

@Composable
private fun rememberAddSheetDraftState(
    initialUrl: String,
    initialTitle: String,
    defaultMode: AddSheetMode,
): AddSheetDraftState {
    val initialMode =
        remember(initialUrl, defaultMode) { resolveInitialAddMode(initialUrl, defaultMode) }
    return AddSheetDraftState(
        url = rememberSaveable(initialUrl, initialTitle) { mutableStateOf(initialUrl) },
        title = rememberSaveable(initialUrl, initialTitle) { mutableStateOf(initialTitle) },
        tags = rememberSaveable(initialUrl, initialTitle) { mutableStateOf("") },
        mode = rememberSaveable(initialUrl, defaultMode) { mutableStateOf(initialMode) },
        modeManuallyPicked = rememberSaveable(initialUrl, defaultMode) { mutableStateOf(false) },
        treatAsPodcast = rememberSaveable(initialUrl, defaultMode) { mutableStateOf(false) },
        showInInbox = rememberSaveable(initialUrl, defaultMode) { mutableStateOf(true) },
        initialMode = initialMode,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddUrlOrFeedBottomSheet(
    initialUrl: String,
    initialTitle: String = "",
    defaultMode: AddSheetMode = AddSheetMode.WANT_TO_READ,
    onDismiss: () -> Unit,
    onSave: (String, String?, String, AddSheetMode, FeedType?, Boolean) -> Unit,
) {
    val draft = rememberAddSheetDraftState(initialUrl, initialTitle, defaultMode)
    val initialMode =
        remember(initialUrl, defaultMode) { resolveInitialAddMode(initialUrl, defaultMode) }
    val initialFeedType =
        remember(initialUrl) { resolveEffectiveAddFeedType(initialUrl, treatAsPodcast = false) }
    val effectiveFeedType = draft.effectiveFeedType
    val hasUnsavedChanges =
        hasAddUrlSheetUnsavedChanges(
            url = draft.url.value,
            title = draft.title.value,
            tags = draft.tags.value,
            initialUrl = initialUrl,
            initialTitle = initialTitle,
            mode = draft.mode.value,
            initialMode = initialMode,
            feedType = effectiveFeedType,
            initialFeedType = initialFeedType,
            showInInbox = draft.showInInbox.value,
        )

    RocheFormModalBottomSheet(
        hasUnsavedChanges = hasUnsavedChanges,
        guardKey = listOf(initialUrl, initialTitle, defaultMode),
        onDismiss = onDismiss,
    ) { guard ->
        AddSheetFormBody(
            mode = draft.mode.value,
            detectedFeedType = draft.detectedFeedType,
            treatAsPodcast = draft.treatAsPodcast.value,
            url = draft.url.value,
            title = draft.title.value,
            tags = draft.tags.value,
            showInInbox = draft.showInInbox.value,
            onModeChange = draft::selectMode,
            onTreatAsPodcastChange = { draft.treatAsPodcast.value = it },
            onUrlChange = draft::updateUrl,
            onTitleChange = { draft.title.value = it },
            onTagsChange = { draft.tags.value = it },
            onShowInInboxChange = { draft.showInInbox.value = it },
            onCancel = guard.requestDismiss,
            onSubmit = {
                val isFeed = draft.mode.value == AddSheetMode.SUBSCRIBE_FEED
                onSave(
                    draft.url.value,
                    draft.title.value.takeIf { it.isNotBlank() },
                    draft.tags.value,
                    draft.mode.value,
                    if (isFeed) effectiveFeedType else null,
                    if (isFeed) draft.showInInbox.value else true,
                )
            },
        )
    }
}

internal fun detectAutoSubscribeFeedType(rawUrl: String): FeedType? {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return null
    if (isYoutubeFeedInput(trimmed)) return FeedType.YOUTUBE
    if (isArxivUrl(normalizeUserSubmittedUrl(trimmed))) return FeedType.ARXIV
    return null
}

internal fun resolveEffectiveAddFeedType(rawUrl: String, treatAsPodcast: Boolean): FeedType =
    detectAutoSubscribeFeedType(rawUrl) ?: if (treatAsPodcast) FeedType.PODCAST else FeedType.RSS

internal fun resolveAddSheetModeForUrl(
    nextUrl: String,
    currentMode: AddSheetMode,
    initialMode: AddSheetMode,
    modeManuallyPicked: Boolean,
): AddSheetMode {
    val trimmed = nextUrl.trim()
    return when {
        isYoutubeChannelOrFeed(trimmed) || isLikelyFeedUrl(trimmed) -> AddSheetMode.SUBSCRIBE_FEED
        trimmed.isEmpty() && !modeManuallyPicked -> initialMode
        else -> currentMode
    }
}

private fun resolveInitialAddMode(initialUrl: String, defaultMode: AddSheetMode): AddSheetMode =
    if (isYoutubeChannelOrFeed(initialUrl) || isLikelyFeedUrl(initialUrl)) {
        AddSheetMode.SUBSCRIBE_FEED
    } else {
        defaultMode
    }

@Composable
private fun AddSheetFormBody(
    mode: AddSheetMode,
    detectedFeedType: FeedType?,
    treatAsPodcast: Boolean,
    url: String,
    title: String,
    tags: String,
    showInInbox: Boolean,
    onModeChange: (AddSheetMode) -> Unit,
    onTreatAsPodcastChange: (Boolean) -> Unit,
    onUrlChange: (String) -> Unit,
    onTitleChange: (String) -> Unit,
    onTagsChange: (String) -> Unit,
    onShowInInboxChange: (Boolean) -> Unit,
    onCancel: () -> Unit,
    onSubmit: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val isFeedMode = mode == AddSheetMode.SUBSCRIBE_FEED
    val urlHint = resolveAddSheetUrlHint(isFeedMode)
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp)
                .testTag("add_url_or_feed_sheet"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = if (isFeedMode) "Subscribe to Feed" else LABEL_ADD_TO_QUEUE,
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 18.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.semantics { heading() },
        )
        AddSheetModeSelectorRow(selectedMode = mode, onSelectMode = onModeChange)
        AddSheetUrlAndTitleFields(
            isFeedMode = isFeedMode,
            url = url,
            title = title,
            onUrlChange = onUrlChange,
            onTitleChange = onTitleChange,
            onSwitchToFeed = { onModeChange(AddSheetMode.SUBSCRIBE_FEED) },
        )
        AddSheetModeExtraField(
            isFeedMode = isFeedMode,
            detectedFeedType = detectedFeedType,
            treatAsPodcast = treatAsPodcast,
            tags = tags,
            showInInbox = showInInbox,
            onTreatAsPodcastChange = onTreatAsPodcastChange,
            onTagsChange = onTagsChange,
            onShowInInboxChange = onShowInInboxChange,
        )
        SheetActionFooter(
            confirmLabel = if (isFeedMode) "Subscribe Feed" else LABEL_ADD_TO_QUEUE,
            confirmEnabled = url.isNotBlank(),
            cancelTestTag = "add_sheet_cancel_btn",
            confirmTestTag = "add_sheet_submit_btn",
            onCancel = onCancel,
            onConfirm = onSubmit,
        )
        Spacer(modifier = Modifier.height(14.dp))
    }
}

@Composable
private fun AddSheetUrlAndTitleFields(
    isFeedMode: Boolean,
    url: String,
    title: String,
    onUrlChange: (String) -> Unit,
    onTitleChange: (String) -> Unit,
    onSwitchToFeed: () -> Unit,
) {
    val urlHint = resolveAddSheetUrlHint(isFeedMode)
    RocheOutlinedTextField(
        value = url,
        onValueChange = onUrlChange,
        label = { Text(urlHint) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().testTag("add_sheet_url_input"),
    )
    AddSheetHomepageHintChip(
        visible = !isFeedMode && isBareHomepageCandidate(url),
        onSwitchToFeed = onSwitchToFeed,
    )
    RocheOutlinedTextField(
        value = title,
        onValueChange = onTitleChange,
        label = { Text("Optional Title Override") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().testTag("add_sheet_title_input"),
    )
}

private fun resolveAddSheetUrlHint(isFeedMode: Boolean): String =
    if (isFeedMode) {
        "Blog, podcast, RSS, or YouTube URL / @handle"
    } else {
        "Article, PDF, YouTube video, or Media URL"
    }

@Composable
private fun AddSheetHomepageHintChip(visible: Boolean, onSwitchToFeed: () -> Unit) {
    if (!visible) return
    FilterChipPill(
        label = "Site homepage? Switch to Subscribe Feed →",
        selected = false,
        onClick = onSwitchToFeed,
        modifier = Modifier.testTag("add_sheet_homepage_hint"),
    )
}

@Composable
private fun AddSheetModeExtraField(
    isFeedMode: Boolean,
    detectedFeedType: FeedType?,
    treatAsPodcast: Boolean,
    tags: String,
    showInInbox: Boolean,
    onTreatAsPodcastChange: (Boolean) -> Unit,
    onTagsChange: (String) -> Unit,
    onShowInInboxChange: (Boolean) -> Unit,
) {
    val colors = LocalRocheColors.current
    if (isFeedMode) {
        SettingToggleRow(
            title = LABEL_SHOW_IN_INBOX,
            subtitle = SUBTITLE_SHOW_IN_INBOX,
            checked = showInInbox,
            onCheckedChange = onShowInInboxChange,
            modifier = Modifier.testTag("add_feed_show_in_inbox_toggle"),
        )
        when (detectedFeedType) {
            FeedType.YOUTUBE ->
                Text(
                    text = "YouTube channel, playlist, or video detected",
                    color = colors.accentBlue,
                    fontSize = 11.5.sp,
                    modifier = Modifier.testTag("add_feed_youtube_detected"),
                )
            FeedType.ARXIV ->
                Text(
                    text = "arXiv feed detected",
                    color = colors.accentBlue,
                    fontSize = 11.5.sp,
                    modifier = Modifier.testTag("add_feed_arxiv_detected"),
                )
            else ->
                SettingToggleRow(
                    title = "Treat as Podcast",
                    subtitle = "Play episodes in the podcast player & audio queue",
                    checked = treatAsPodcast,
                    onCheckedChange = onTreatAsPodcastChange,
                    modifier = Modifier.testTag("add_feed_podcast_toggle"),
                )
        }
    } else {
        RocheOutlinedTextField(
            value = tags,
            onValueChange = onTagsChange,
            label = { Text("Tags (comma-separated)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("add_sheet_tags_input"),
        )
    }
}

@Composable
private fun AddSheetModeSelectorRow(
    selectedMode: AddSheetMode,
    onSelectMode: (AddSheetMode) -> Unit,
) {
    RocheSegmentedTrack(modifier = Modifier.fillMaxWidth()) {
        RocheSegmentedOption(
            label = "Queue",
            selected = selectedMode == AddSheetMode.WANT_TO_READ,
            onClick = { onSelectMode(AddSheetMode.WANT_TO_READ) },
            modifier = Modifier.weight(1f).testTag("add_mode_want_to_read"),
        )
        RocheSegmentedOption(
            label = "Subscribe Feed",
            selected = selectedMode == AddSheetMode.SUBSCRIBE_FEED,
            onClick = { onSelectMode(AddSheetMode.SUBSCRIBE_FEED) },
            modifier = Modifier.weight(1f).testTag("add_mode_subscribe_feed"),
        )
    }
}

private fun isBareHomepageCandidate(rawInput: String): Boolean {
    val trimmed = rawInput.trim()
    if (trimmed.isEmpty() || isLikelyFeedUrl(trimmed)) return false
    val normalized = normalizeUserSubmittedUrl(trimmed)
    val parsed = runCatching { URI.create(normalized) }.getOrNull() ?: return false
    val host = parsed.host.orEmpty()
    val hasValidHost = '.' in host && !host.startsWith('.') && !host.endsWith('.')
    val isRootPath = parsed.path.isNullOrEmpty() || parsed.path == "/"
    return hasValidHost && isRootPath && parsed.query.isNullOrEmpty()
}
