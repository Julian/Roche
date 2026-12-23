package com.grayvines.roche.ui.inbox

import android.content.ClipData
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.extractYoutubePlaylistId
import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.isLikelyFeedUrl
import com.grayvines.roche.core.isLocalPdfUrl
import com.grayvines.roche.core.isYoutubeChannelOrFeed
import com.grayvines.roche.core.isYoutubeUrl
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.feeds.normalizeUserSubmittedUrl
import com.grayvines.roche.media.isExtractableArticleUrl
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.model.isSimulcastLinkable
import com.grayvines.roche.model.podcastSettings
import com.grayvines.roche.ui.boards.visibleExternalDiscussions
import com.grayvines.roche.ui.components.CompactStarAndArchiveButtons
import com.grayvines.roche.ui.components.FilterChipPill
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.RocheAlertDialog
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheModalBottomSheet
import com.grayvines.roche.ui.components.RocheOutlinedTextField
import com.grayvines.roche.ui.components.RocheSheetActionCardGroup
import com.grayvines.roche.ui.components.RocheSheetActionSpec
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.SettingToggleRow
import com.grayvines.roche.ui.components.SiteFaviconBadge
import com.grayvines.roche.ui.components.TagChipsEditor
import com.grayvines.roche.ui.components.formatRelativeTimeAgo
import com.grayvines.roche.ui.shell.AddSheetMode
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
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

    RocheModalBottomSheet(onDismissRequest = { onAction(MainAction.CloseContextSheet) }) {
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
                onAction = onAction,
            )
            ContextSheetActionsList(
                entry = entry,
                isInQueue = isInQueue,
                isInAudioUpNext = isInAudioUpNext,
                isDownloadingOffline = isDownloadingOffline,
                isSmartTubeConnected = isSmartTubeConnected,
                hasFeedSettings = hasFeedSettings,
                onAction = onAction,
                onShare = {
                    onAction(MainAction.CloseContextSheet)
                    onShareEntry(entry)
                },
                onOpenExternalUrl = { url ->
                    onAction(MainAction.CloseContextSheet)
                    onOpenExternalUrl(url)
                },
            )
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun ContextSheetHeaderAndTags(
    entry: InboxEntry,
    allTags: List<String>,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    text = remember(entry.title) { formatInlineMathAnnotated(entry.title) },
                    color = colors.textPrimary,
                    fontFamily = currentHeadlineFontFamily(),
                    fontSize = 17.5.sp,
                    lineHeight = 23.sp,
                    fontWeight = FontWeight.Normal,
                )
                Spacer(modifier = Modifier.height(4.dp))
                val cleanFeedTitle =
                    remember(entry.feedTitle) { stripInlineMathDelimiters(entry.feedTitle) }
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
    onShare: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val isPlayableAudio = entry.isPlayableAudio
    val isAudioOnly = entry.contentType == ContentType.AUDIO
    val isLocalPdf = isLocalPdfUrl(entry.url)
    var confirmDeleteEntry by rememberSaveable(entry.id) { mutableStateOf(false) }

    val primaryGroup =
        buildEntryPrimaryActions(
            entry = entry,
            isPlayableAudio = isPlayableAudio,
            isAudioOnly = isAudioOnly,
            isInQueue = isInQueue,
            isInAudioUpNext = isInAudioUpNext,
            isDownloadingOffline = isDownloadingOffline,
            isSmartTubeConnected = isSmartTubeConnected,
            accentBlue = colors.accentBlue,
            accentVerdigris = colors.accentVerdigris,
            onAction = onAction,
        )
    val secondaryGroup =
        buildEntrySecondaryActions(
            entry = entry,
            isLocalPdf = isLocalPdf,
            hasFeedSettings = hasFeedSettings,
            onAction = onAction,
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
        DestructiveConfirmDialog(
            title = "Delete entry?",
            message =
                "Permanently delete \"${stripInlineMathDelimiters(entry.title)}\" from your library?",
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
    addSimulcastContextActions(entry = entry, onAction = onAction)
    addDocumentContentActions(entry = entry, onAction = onAction)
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
                onClick = {
                    onAction(MainAction.CloseContextSheet)
                    onAction(MainAction.SplitEntryFromGroup(entry.id))
                },
                modifier = Modifier.testTag("context_split_simulcast_btn"),
            )
        )
    }
}

private fun MutableList<RocheSheetActionSpec>.addDocumentContentActions(
    entry: InboxEntry,
    onAction: (MainAction) -> Unit,
) {
    if (isExtractableArticleUrl(entry.url, entry.contentType.wireValue)) {
        add(
            RocheSheetActionSpec(
                label = "Fetch Full Article",
                onClick = {
                    onAction(MainAction.CloseContextSheet)
                    onAction(MainAction.FetchFullArticle(entry.id))
                },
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
                onClick = {
                    onAction(MainAction.CloseContextSheet)
                    onAction(MainAction.RefreshCatalogEntryMetadata(entry.id))
                },
                modifier = Modifier.testTag("context_refresh_meta_btn"),
            )
        )
    }
}

private fun buildEntryPrimaryActions(
    entry: InboxEntry,
    isPlayableAudio: Boolean,
    isAudioOnly: Boolean,
    isInQueue: Boolean,
    isInAudioUpNext: Boolean,
    isDownloadingOffline: Boolean,
    isSmartTubeConnected: Boolean,
    accentBlue: Color,
    accentVerdigris: Color,
    onAction: (MainAction) -> Unit,
): List<RocheSheetActionSpec> = buildList {
    val isVideo = entry.isVideo
    addEntryPlaybackActions(
        entry = entry,
        isPlayableAudio = isPlayableAudio,
        isAudioOnly = isAudioOnly,
        isVideo = isVideo,
        isSmartTubeConnected = isSmartTubeConnected,
        accentBlue = accentBlue,
        onAction = onAction,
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
                onAction = onAction,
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
) {
    if (isVideo) {
        if (isSmartTubeConnected && extractYoutubeVideoId(entry.url) != null) {
            add(
                RocheSheetActionSpec(
                    label = "Queue on TV",
                    textColor = accentBlue,
                    onClick = {
                        onAction(
                            MainAction.QueueVideoOnSmartTube(url = entry.url, title = entry.title)
                        )
                    },
                    modifier = Modifier.testTag("context_queue_smarttube_btn"),
                )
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
    onAction: (MainAction) -> Unit,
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
                onAction(MainAction.CloseContextSheet)
                onAction(MainAction.ToggleOfflineCache(entry.id))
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
    availableTags: List<String> = emptyList(),
    defaultVolumeBoost: VolumeBoost = VolumeBoost.DEFAULT_FOR_PODCAST,
    isBackfilling: Boolean = false,
    hasMoreBackfill: Boolean = true,
    isBackfillEnabled: Boolean = !isBackfilling && hasMoreBackfill,
) {
    val colors = LocalRocheColors.current
    RocheModalBottomSheet(onDismissRequest = { onAction(MainAction.CloseFeedContextSheet) }) {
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
            FeedHealthDetailsCard(feed = feed, onAction = onAction)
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
            HorizontalDivider(color = colors.border, thickness = 1.dp)
            FeedContextActionsList(
                feed = feed,
                isBackfilling = isBackfilling,
                hasMoreBackfill = hasMoreBackfill,
                isBackfillEnabled = isBackfillEnabled,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
            )
            Spacer(modifier = Modifier.height(14.dp))
        }
    }
}

@Composable
internal fun FeedContextHeaderRow(feed: FeedItem) {
    val colors = LocalRocheColors.current
    val cleanFeedTitle = remember(feed.title) { stripInlineMathDelimiters(feed.title) }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        SiteFaviconBadge(
            faviconCandidates = feed.faviconCandidates,
            domain = feed.displayDomain,
            title = cleanFeedTitle,
            feedType = feed.feedType,
            size = 28.dp,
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
    var titleDraft by rememberSaveable(feed.id) { mutableStateOf(feed.title) }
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
            onClick = {
                val trimmed = titleDraft.trim()
                if (trimmed.isNotBlank()) {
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
    var urlDraft by rememberSaveable(feed.id, feed.url) { mutableStateOf(feed.url) }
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
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChipPill(
                label = "RSS / Newsletter",
                selected = feed.feedType == FeedType.RSS,
                onClick = {
                    if (feed.feedType != FeedType.RSS) {
                        onAction(MainAction.SetFeedType(feedId = feed.id, feedType = FeedType.RSS))
                    }
                },
                modifier = Modifier.testTag("feed_type_rss_chip"),
            )
            FilterChipPill(
                label = "Podcast",
                selected = feed.feedType == FeedType.PODCAST,
                onClick = {
                    if (feed.feedType != FeedType.PODCAST) {
                        onAction(
                            MainAction.SetFeedType(feedId = feed.id, feedType = FeedType.PODCAST)
                        )
                    }
                },
                modifier = Modifier.testTag("feed_type_podcast_chip"),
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
    isBackfilling: Boolean = false,
    hasMoreBackfill: Boolean = true,
    isBackfillEnabled: Boolean = !isBackfilling && hasMoreBackfill,
) {
    val colors = LocalRocheColors.current
    var confirmDeleteFeed by rememberSaveable(feed.id) { mutableStateOf(false) }
    var confirmArchiveUnread by rememberSaveable(feed.id) { mutableStateOf(false) }
    val feedActions =
        buildFeedPrimaryActions(
            feed = feed,
            isBackfilling = isBackfilling,
            hasMoreBackfill = hasMoreBackfill,
            isBackfillEnabled = isBackfillEnabled,
            disabledTextColor = colors.textSecondary,
            onRequestArchiveUnread = { confirmArchiveUnread = true },
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        RocheSheetActionCardGroup(feedActions)
        RocheSheetActionCardGroup(
            listOf(
                RocheSheetActionSpec(
                    label = "Unsubscribe from Feed",
                    textColor = colors.accentIndianRed,
                    onClick = { confirmDeleteFeed = true },
                    modifier = Modifier.testTag("delete_feed_${feed.id}"),
                )
            )
        )
    }
    if (confirmArchiveUnread) {
        val noun = if (feed.unreadCount == 1) "entry" else "entries"
        val cleanFeedTitle = stripInlineMathDelimiters(feed.title)
        DestructiveConfirmDialog(
            title = "Dismiss ${feed.unreadCount} new $noun?",
            message =
                "This clears ${feed.unreadCount} new $noun in \"$cleanFeedTitle\" from New without logging them as Finished.",
            confirmLabel = "Dismiss All",
            confirmTestTag = "confirm_archive_feed_unread_${feed.id}",
            onDismiss = { confirmArchiveUnread = false },
            onConfirm = {
                confirmArchiveUnread = false
                onAction(MainAction.ArchiveFeedUnread(feed.id))
            },
        )
    }
    if (confirmDeleteFeed) {
        val cleanFeedTitle = stripInlineMathDelimiters(feed.title)
        DestructiveConfirmDialog(
            title = "Unsubscribe from feed?",
            message =
                "Unsubscribe from \"$cleanFeedTitle\" and remove its entries from your Inbox?",
            confirmLabel = "Unsubscribe",
            confirmTestTag = "confirm_delete_feed_${feed.id}",
            onDismiss = { confirmDeleteFeed = false },
            onConfirm = {
                confirmDeleteFeed = false
                onAction(MainAction.DeleteFeed(feed.id))
            },
        )
    }
}

private fun buildFeedPrimaryActions(
    feed: FeedItem,
    isBackfilling: Boolean,
    hasMoreBackfill: Boolean,
    isBackfillEnabled: Boolean,
    disabledTextColor: Color,
    onRequestArchiveUnread: () -> Unit,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
): List<RocheSheetActionSpec> = buildList {
    add(
        RocheSheetActionSpec(
            label = "View Feed Items (${feed.unreadCount} new)",
            onClick = { onAction(MainAction.FilterByFeed(feed.id)) },
        )
    )
    if (feed.unreadCount > 0) {
        add(
            RocheSheetActionSpec(
                label = "Dismiss All New in Feed (${feed.unreadCount})",
                onClick = onRequestArchiveUnread,
                modifier = Modifier.testTag("feed_archive_unread_btn"),
            )
        )
    }
    if (!feed.isPaused) {
        add(
            RocheSheetActionSpec(
                label = "Refresh Feed Now",
                onClick = {
                    onAction(MainAction.CloseFeedContextSheet)
                    onAction(MainAction.RefreshFeed(feed.id))
                },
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
                onAction = onAction,
            )
        )
    }
    addFeedUtilityActions(feed = feed, onAction = onAction, onOpenExternalUrl = onOpenExternalUrl)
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
    add(
        RocheSheetActionSpec(
            label = "Open Feed / Site URL ↗",
            onClick = {
                onAction(MainAction.CloseFeedContextSheet)
                onOpenExternalUrl(feed.siteUrl ?: feed.url)
            },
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
    onAction: (MainAction) -> Unit,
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
                onAction(MainAction.CloseFeedContextSheet)
                onAction(MainAction.BackfillYoutubeFeed(feed.id))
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
    onAction: (MainAction) -> Unit,
) {
    val lastPolledLabel = remember(feed.lastPolled) { formatFeedPolledLabel(feed.lastPolled) }
    val errorText = feed.lastError?.trim()?.takeIf { it.isNotEmpty() }
    if (errorText == null && feed.lastPolled.isNullOrBlank()) return

    RocheSurfaceCard {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 11.dp)
                    .testTag("feed_health_card_${feed.id}"),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FeedHealthHeaderRow(
                lastPolledLabel = lastPolledLabel,
                consecutiveFailures = feed.consecutiveFailures,
            )
            if (errorText != null) {
                FeedHealthErrorBlock(feed = feed, errorText = errorText, onAction = onAction)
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
    onAction: (MainAction) -> Unit,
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
        HeaderActionButton(
            label = "Retry Now",
            style = RocheButtonStyle.PRIMARY,
            onClick = {
                onAction(MainAction.CloseFeedContextSheet)
                onAction(MainAction.RefreshFeed(feed.id))
            },
            modifier = Modifier.testTag("feed_retry_now_btn"),
        )
    }
}

private fun formatFeedPolledLabel(lastPolledIso: String?): String =
    formatRelativeTimeAgo(isoTimestamp = lastPolledIso, fallback = "Never")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddUrlOrFeedBottomSheet(
    initialUrl: String,
    initialTitle: String = "",
    defaultMode: AddSheetMode = AddSheetMode.WANT_TO_READ,
    onDismiss: () -> Unit,
    onSave: (String, String?, String, AddSheetMode, FeedType?, Boolean) -> Unit,
) {
    var url by rememberSaveable(initialUrl, initialTitle) { mutableStateOf(initialUrl) }
    var title by rememberSaveable(initialUrl, initialTitle) { mutableStateOf(initialTitle) }
    var tags by rememberSaveable(initialUrl, initialTitle) { mutableStateOf("") }
    var mode by
        rememberSaveable(initialUrl, defaultMode) {
            mutableStateOf(resolveInitialAddMode(initialUrl, defaultMode))
        }
    var feedType by
        rememberSaveable(initialUrl, defaultMode) {
            mutableStateOf(resolveInitialAddFeedType(initialUrl))
        }
    var feedTypeManuallyPicked by
        rememberSaveable(initialUrl, defaultMode) { mutableStateOf(false) }
    var showInInbox by rememberSaveable(initialUrl, defaultMode) { mutableStateOf(true) }

    RocheModalBottomSheet(onDismissRequest = onDismiss) {
        AddSheetFormBody(
            mode = mode,
            feedType = feedType,
            url = url,
            title = title,
            tags = tags,
            showInInbox = showInInbox,
            onModeChange = { mode = it },
            onFeedTypeChange = { nextType ->
                feedType = nextType
                feedTypeManuallyPicked = true
            },
            onUrlChange = { next ->
                url = next
                val updated =
                    resolveAddSheetUrlChange(
                        nextUrl = next,
                        current =
                            AddSheetSelectionState(
                                mode = mode,
                                feedType = feedType,
                                feedTypeManuallyPicked = feedTypeManuallyPicked,
                            ),
                    )
                mode = updated.mode
                feedType = updated.feedType
                feedTypeManuallyPicked = updated.feedTypeManuallyPicked
            },
            onTitleChange = { title = it },
            onTagsChange = { tags = it },
            onShowInInboxChange = { showInInbox = it },
            onSubmit = {
                onSave(
                    url,
                    title.takeIf { it.isNotBlank() },
                    tags,
                    mode,
                    if (mode == AddSheetMode.SUBSCRIBE_FEED) feedType else null,
                    if (mode == AddSheetMode.SUBSCRIBE_FEED) showInInbox else true,
                )
            },
        )
    }
}

internal data class AddSheetSelectionState(
    val mode: AddSheetMode,
    val feedType: FeedType,
    val feedTypeManuallyPicked: Boolean,
)

internal fun resolveAddSheetUrlChange(
    nextUrl: String,
    current: AddSheetSelectionState,
): AddSheetSelectionState {
    val trimmed = nextUrl.trim()
    if (isYoutubeChannelOrFeed(trimmed)) {
        val resetManual = current.feedType != FeedType.YOUTUBE
        return AddSheetSelectionState(
            mode = AddSheetMode.SUBSCRIBE_FEED,
            feedType = FeedType.YOUTUBE,
            feedTypeManuallyPicked = if (resetManual) false else current.feedTypeManuallyPicked,
        )
    }
    val isAnyYoutubeUrl = trimmed.isNotEmpty() && isYoutubeUrl(normalizeUserSubmittedUrl(trimmed))
    val shouldResetAutoYoutube =
        !current.feedTypeManuallyPicked && current.feedType == FeedType.YOUTUBE && !isAnyYoutubeUrl
    val nextFeedType = if (shouldResetAutoYoutube) FeedType.RSS else current.feedType
    val nextMode = if (isLikelyFeedUrl(trimmed)) AddSheetMode.SUBSCRIBE_FEED else current.mode
    return AddSheetSelectionState(
        mode = nextMode,
        feedType = nextFeedType,
        feedTypeManuallyPicked = current.feedTypeManuallyPicked,
    )
}

private fun resolveInitialAddMode(initialUrl: String, defaultMode: AddSheetMode): AddSheetMode =
    if (isLikelyFeedUrl(initialUrl)) AddSheetMode.SUBSCRIBE_FEED else defaultMode

private fun resolveInitialAddFeedType(initialUrl: String): FeedType =
    if (isYoutubeChannelOrFeed(initialUrl)) FeedType.YOUTUBE else FeedType.RSS

@Composable
private fun AddSheetFormBody(
    mode: AddSheetMode,
    feedType: FeedType,
    url: String,
    title: String,
    tags: String,
    showInInbox: Boolean,
    onModeChange: (AddSheetMode) -> Unit,
    onFeedTypeChange: (FeedType) -> Unit,
    onUrlChange: (String) -> Unit,
    onTitleChange: (String) -> Unit,
    onTagsChange: (String) -> Unit,
    onShowInInboxChange: (Boolean) -> Unit,
    onSubmit: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val isFeedMode = mode == AddSheetMode.SUBSCRIBE_FEED
    val urlHint = resolveAddSheetUrlHint(isFeedMode, feedType)
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = if (isFeedMode) "Subscribe to Feed" else LABEL_ADD_TO_QUEUE,
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 18.sp,
            fontWeight = FontWeight.Medium,
        )
        AddSheetModeSelectorRow(selectedMode = mode, onSelectMode = onModeChange)
        if (isFeedMode) {
            AddSheetFeedTypeRow(selectedFeedType = feedType, onSelectFeedType = onFeedTypeChange)
        }
        RocheOutlinedTextField(
            value = url,
            onValueChange = onUrlChange,
            label = { Text(urlHint) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        AddSheetHomepageHintChip(
            visible = !isFeedMode && isBareHomepageCandidate(url),
            onSwitchToFeed = { onModeChange(AddSheetMode.SUBSCRIBE_FEED) },
        )
        RocheOutlinedTextField(
            value = title,
            onValueChange = onTitleChange,
            label = { Text("Optional Title Override") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        AddSheetModeExtraField(
            isFeedMode = isFeedMode,
            tags = tags,
            showInInbox = showInInbox,
            onTagsChange = onTagsChange,
            onShowInInboxChange = onShowInInboxChange,
        )
        HeaderActionButton(
            label = if (isFeedMode) "Find & Subscribe Feed" else LABEL_ADD_TO_QUEUE,
            style = RocheButtonStyle.PRIMARY,
            enabled = url.isNotBlank(),
            onClick = onSubmit,
            modifier = Modifier.fillMaxWidth().testTag("add_sheet_submit_btn"),
        )
        Spacer(modifier = Modifier.height(16.dp))
    }
}

private fun resolveAddSheetUrlHint(isFeedMode: Boolean, feedType: FeedType): String =
    when {
        isFeedMode && feedType == FeedType.YOUTUBE ->
            "YouTube @handle, channel, playlist, or video URL"
        isFeedMode -> "Blog, Podcast, YouTube @handle / channel, or RSS URL"
        else -> "Article, PDF, YouTube video, or Media URL"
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
    tags: String,
    showInInbox: Boolean,
    onTagsChange: (String) -> Unit,
    onShowInInboxChange: (Boolean) -> Unit,
) {
    if (isFeedMode) {
        SettingToggleRow(
            title = LABEL_SHOW_IN_INBOX,
            subtitle = SUBTITLE_SHOW_IN_INBOX,
            checked = showInInbox,
            onCheckedChange = onShowInInboxChange,
            modifier = Modifier.testTag("add_feed_show_in_inbox_toggle"),
        )
    } else {
        RocheOutlinedTextField(
            value = tags,
            onValueChange = onTagsChange,
            label = { Text("Tags (comma-separated)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun AddSheetFeedTypeRow(
    selectedFeedType: FeedType,
    onSelectFeedType: (FeedType) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FilterChipPill(
            label = "RSS / Blog",
            selected = selectedFeedType == FeedType.RSS,
            onClick = { onSelectFeedType(FeedType.RSS) },
            modifier = Modifier.testTag("add_feed_type_rss"),
        )
        FilterChipPill(
            label = "Podcast",
            selected = selectedFeedType == FeedType.PODCAST,
            onClick = { onSelectFeedType(FeedType.PODCAST) },
            modifier = Modifier.testTag("add_feed_type_podcast"),
        )
        FilterChipPill(
            label = "YouTube",
            selected = selectedFeedType == FeedType.YOUTUBE,
            onClick = { onSelectFeedType(FeedType.YOUTUBE) },
            modifier = Modifier.testTag("add_feed_type_youtube"),
        )
    }
}

@Composable
private fun AddSheetModeSelectorRow(
    selectedMode: AddSheetMode,
    onSelectMode: (AddSheetMode) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FilterChipPill(
            label = "Queue",
            selected = selectedMode == AddSheetMode.WANT_TO_READ,
            onClick = { onSelectMode(AddSheetMode.WANT_TO_READ) },
            modifier = Modifier.testTag("add_mode_want_to_read"),
        )
        FilterChipPill(
            label = "Subscribe Feed",
            selected = selectedMode == AddSheetMode.SUBSCRIBE_FEED,
            onClick = { onSelectMode(AddSheetMode.SUBSCRIBE_FEED) },
            modifier = Modifier.testTag("add_mode_subscribe_feed"),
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
