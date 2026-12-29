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
import com.grayvines.roche.core.resolveFeedExternalLabel
import com.grayvines.roche.core.resolveFeedExternalUrl
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.BATCH_DISMISS_OLDER_THAN_30_DAYS
import com.grayvines.roche.data.BATCH_DISMISS_OLDER_THAN_7_DAYS
import com.grayvines.roche.data.InboxBatchDismissSummary
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.model.podcastSettings
import com.grayvines.roche.ui.components.FeedListAvatar
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.RocheActionPillVisual
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheFormModalBottomSheet
import com.grayvines.roche.ui.components.RocheOutlinedTextField
import com.grayvines.roche.ui.components.RocheSegmentedOption
import com.grayvines.roche.ui.components.RocheSegmentedTrack
import com.grayvines.roche.ui.components.RocheSheetActionCardGroup
import com.grayvines.roche.ui.components.RocheSheetActionSpec
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.SettingToggleRow
import com.grayvines.roche.ui.components.SheetUnsavedGuardScope
import com.grayvines.roche.ui.components.TagChipsEditor
import com.grayvines.roche.ui.components.TrackUnsavedChanges
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.components.formatRelativeTimeAgo
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val COPIED_FEED_URL_DURATION_MS = 1_800L
internal const val LABEL_SHOW_IN_INBOX = "Show in Inbox"
internal const val SUBTITLE_SHOW_IN_INBOX =
    "New items appear in your Inbox stream. You can still view them by opening this feed."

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
    var confirmDeleteFeed by rememberSaveable(feed.id) { mutableStateOf(false) }
    val dispatcher =
        rememberGuardedSheetDispatcher(
            guard = guard,
            closeAction = MainAction.CloseFeedContextSheet,
            closesSheet = ::closesFeedContextSheet,
            onAction = onAction,
        )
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
            onRetryRefresh = { dispatcher.dismissAndDispatch(MainAction.RefreshFeed(feed.id)) },
        )
        FeedContextActionsList(
            feed = feed,
            batchDismissSummary = batchDismissSummary,
            isBackfilling = isBackfilling,
            hasMoreBackfill = hasMoreBackfill,
            isBackfillEnabled = isBackfillEnabled,
            onAction = dispatcher::dispatch,
            onDismissAndAction = dispatcher::dismissAndDispatch,
            onOpenExternalUrl = { url -> dispatcher.dismissAndRun { onOpenExternalUrl(url) } },
        )
        FeedContextSettingsBlock(
            feed = feed,
            availableTags = availableTags,
            defaultVolumeBoost = defaultVolumeBoost,
            onAction = onAction,
            onRequestUnsubscribe = { confirmDeleteFeed = true },
        )
        Spacer(modifier = Modifier.height(14.dp))
    }
    if (confirmDeleteFeed) {
        FeedUnsubscribeConfirmDialog(
            feed = feed,
            onDismiss = { confirmDeleteFeed = false },
            onConfirm = {
                confirmDeleteFeed = false
                onAction(MainAction.DeleteFeed(feed.id))
            },
        )
    }
}

@Composable
private fun FeedContextSettingsBlock(
    feed: FeedItem,
    availableTags: List<String>,
    defaultVolumeBoost: VolumeBoost,
    onAction: (MainAction) -> Unit,
    onRequestUnsubscribe: () -> Unit,
) {
    val colors = LocalRocheColors.current
    HorizontalDivider(color = colors.border, thickness = 1.dp)
    Text(
        text = "FEED SETTINGS",
        color = colors.textMuted,
        fontFamily = FontFamily.Monospace,
        fontSize = 10.5.sp,
        letterSpacing = 0.8.sp,
    )
    FeedContextConfigSections(
        feed = feed,
        availableTags = availableTags,
        defaultVolumeBoost = defaultVolumeBoost,
        onAction = onAction,
    )
    HorizontalDivider(color = colors.border, thickness = 1.dp)
    FeedUnsubscribeActionCard(feedId = feed.id, onClick = onRequestUnsubscribe)
}

@Composable
private fun FeedUnsubscribeConfirmDialog(
    feed: FeedItem,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val cleanFeedTitle = remember(feed.title) { stripInlineMathDelimiters(feed.title) }
    DestructiveConfirmDialog(
        title = "Unsubscribe from feed?",
        message = "Unsubscribe from \"$cleanFeedTitle\" and remove its entries from your Inbox?",
        confirmLabel = "Unsubscribe",
        confirmTestTag = "confirm_delete_feed_${feed.id}",
        onDismiss = onDismiss,
        onConfirm = onConfirm,
    )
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
    val affinitySummary =
        remember(feed.consumedCount, feed.unreadCount, feed.entryCount) {
            feed.computeAffinity().summary
        }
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
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = "${feed.feedType.wireValue.uppercase()} · ${feed.displayDomain}",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (affinitySummary != null) {
                Text(
                    text = affinitySummary,
                    color = colors.textMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("feed_context_affinity_stat"),
                )
            }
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
    RocheSheetActionCardGroup(feedActions)
    FeedContextConfirmDialogs(
        feed = feed,
        pendingDismissConfirm = pendingDismissConfirm,
        onDismissArchiveUnread = { pendingDismissConfirm = null },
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
    onDismissArchiveUnread: () -> Unit,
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
