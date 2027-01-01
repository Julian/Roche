package com.grayvines.roche.ui.inbox

import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.extractYoutubePlaylistId
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.model.podcastSettings
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheOutlinedTextField
import com.grayvines.roche.ui.components.RocheSegmentedOption
import com.grayvines.roche.ui.components.RocheSegmentedTrack
import com.grayvines.roche.ui.components.SettingToggleRow
import com.grayvines.roche.ui.components.TagChipsEditor
import com.grayvines.roche.ui.components.TrackUnsavedChanges
import com.grayvines.roche.ui.shell.FeedDraftField
import com.grayvines.roche.ui.shell.FeedDraftSettlement
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val COPIED_FEED_URL_DURATION_MS = 1_800L
internal const val LABEL_SHOW_IN_INBOX = "Show in Inbox"
internal const val SUBTITLE_SHOW_IN_INBOX =
    "New items appear in your Inbox stream. You can still view them by opening this feed."

private fun stripLineBreaks(raw: String): String = raw.replace("\n", "").replace("\r", "")

private val stripLineBreaksTransformation = InputTransformation {
    val original = asCharSequence().toString()
    val cleaned = stripLineBreaks(original)
    if (cleaned != original) {
        replace(0, length, cleaned)
    }
}

internal class FeedTextDraftController(
    val draft: String,
    val editorState: FeedTextEditorState,
    val onValueChange: (String) -> Unit,
    val submit: () -> String?,
)

@Composable
internal fun rememberFeedTextDraft(
    feedId: String,
    field: FeedDraftField,
    persistedValue: String,
    draftSettlement: FeedDraftSettlement?,
    unsavedKey: String,
    transformInput: (String) -> String = { it },
): FeedTextDraftController {
    var syncedValue by rememberSaveable(feedId, field) { mutableStateOf(persistedValue) }
    var draftValue by rememberSaveable(feedId, field) { mutableStateOf(persistedValue) }
    var submittedDraft by rememberSaveable(feedId, field) { mutableStateOf<String?>(null) }
    var lastHandledSettlementSeq by rememberSaveable(feedId, field) { mutableLongStateOf(0L) }

    LaunchedEffect(feedId, persistedValue) {
        val reconciled =
            reconcileFeedTextDraftOnPersistedChange(
                persistedValue = persistedValue,
                previousSyncedValue = syncedValue,
                currentDraft = draftValue,
                submittedDraft = submittedDraft,
            )
        syncedValue = reconciled.syncedValue
        draftValue = reconciled.draftValue
        submittedDraft = reconciled.submittedDraft
    }
    LaunchedEffect(feedId, draftSettlement?.sequence) {
        if (
            draftSettlement != null &&
                draftSettlement.field == field &&
                draftSettlement.sequence != lastHandledSettlementSeq
        ) {
            lastHandledSettlementSeq = draftSettlement.sequence
            val settled =
                applyFeedTextDraftSettlement(
                    persistedValue = persistedValue,
                    currentDraft = draftValue,
                    submittedDraft = submittedDraft,
                    settlementKind = draftSettlement.kind,
                )
            syncedValue = settled.syncedValue
            draftValue = settled.draftValue
            submittedDraft = settled.submittedDraft
        }
    }

    val editorState = evaluateFeedTextEditorState(draftValue, persistedValue)
    TrackUnsavedChanges(key = unsavedKey, isDirty = editorState.hasUnsavedChanges)
    return FeedTextDraftController(
        draft = draftValue,
        editorState = editorState,
        onValueChange = { raw ->
            draftValue = transformInput(raw)
            submittedDraft = null
        },
        submit = {
            if (editorState.canSave) {
                submittedDraft = editorState.trimmedDraft
                editorState.trimmedDraft
            } else {
                null
            }
        },
    )
}

@Composable
internal fun FeedContextSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    Text(
        text = title,
        color = colors.textMuted,
        fontFamily = FontFamily.Monospace,
        fontSize = 10.5.sp,
        letterSpacing = 0.8.sp,
        modifier = modifier.semantics { heading() },
    )
}

@Composable
internal fun FeedContextSettingsBlock(
    feed: FeedItem,
    availableTags: List<String>,
    defaultVolumeBoost: VolumeBoost,
    draftSettlement: FeedDraftSettlement? = null,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val hasPodcastSettings =
        feed.feedType == FeedType.PODCAST || feed.podcastSettings.hasNonDefaultSettings
    HorizontalDivider(color = colors.border, thickness = 1.dp)
    FeedContextSectionHeader(title = "FEED SETTINGS")
    FeedRenameRow(feed = feed, draftSettlement = draftSettlement, onAction = onAction)
    FeedUrlEditorSection(feed = feed, draftSettlement = draftSettlement, onAction = onAction)
    FeedTypeSelectorSection(feed = feed, onAction = onAction)
    FeedInboxVisibilitySection(feed = feed, onAction = onAction)
    FeedPodcastSettingsSection(
        feed = feed,
        onAction = onAction,
        defaultVolumeBoost = defaultVolumeBoost,
    )
    FeedRssSettingsSection(
        feed = feed,
        showTopDivider = !hasPodcastSettings,
        onAction = onAction,
    )
    FeedYoutubeSettingsSection(
        feed = feed,
        showTopDivider = !hasPodcastSettings,
        onAction = onAction,
    )
    FeedBulkTagRow(feed = feed, availableTags = availableTags, onAction = onAction)
}

@Composable
internal fun FeedRenameRow(
    feed: FeedItem,
    onAction: (MainAction) -> Unit,
    draftSettlement: FeedDraftSettlement? = null,
) {
    val controller =
        rememberFeedTextDraft(
            feedId = feed.id,
            field = FeedDraftField.TITLE,
            persistedValue = feed.title,
            draftSettlement = draftSettlement,
            unsavedKey = "feed_rename_${feed.id}",
            transformInput = ::stripLineBreaks,
        )
    val submitRename: () -> Unit = {
        controller.submit()?.let { nextTitle ->
            onAction(MainAction.RenameFeed(feedId = feed.id, newTitle = nextTitle))
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RocheOutlinedTextField(
            value = controller.draft,
            onValueChange = controller.onValueChange,
            label = { Text("Display Title", fontSize = 12.sp) },
            singleLine = true,
            inputTransformation = stripLineBreaksTransformation,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            onKeyboardAction = submitRename,
            modifier = Modifier.weight(1f).testTag("feed_rename_input"),
        )
        HeaderActionButton(
            label = "Rename",
            style =
                if (controller.editorState.canSave) {
                    RocheButtonStyle.PRIMARY
                } else {
                    RocheButtonStyle.SECONDARY
                },
            enabled = controller.editorState.canSave,
            onClick = submitRename,
            modifier = Modifier.testTag("feed_rename_save_btn"),
        )
    }
}

@Composable
internal fun FeedUrlEditorSection(
    feed: FeedItem,
    onAction: (MainAction) -> Unit,
    draftSettlement: FeedDraftSettlement? = null,
) {
    val controller =
        rememberFeedTextDraft(
            feedId = feed.id,
            field = FeedDraftField.URL,
            persistedValue = feed.url,
            draftSettlement = draftSettlement,
            unsavedKey = "feed_url_${feed.id}",
            transformInput = ::stripLineBreaks,
        )
    val copyTarget = controller.editorState.trimmedDraft.ifEmpty { feed.url.trim() }
    val (isCopied, copyUrl) = rememberFeedUrlCopyState(feedId = feed.id)
    val submitUrl: () -> Unit = {
        controller.submit()?.let { nextUrl ->
            onAction(MainAction.UpdateFeedUrl(feedId = feed.id, newUrl = nextUrl))
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FeedUrlHeaderRow(
            isCopied = isCopied,
            canCopy = copyTarget.isNotEmpty(),
            onCopy = { copyUrl(copyTarget) },
        )
        FeedUrlInputRow(
            urlDraft = controller.draft,
            canSave = controller.editorState.canSave,
            onUrlChange = controller.onValueChange,
            onSave = submitUrl,
        )
    }
}

@Composable
private fun rememberFeedUrlCopyState(feedId: String): Pair<Boolean, (String) -> Unit> {
    val clipboard = LocalClipboard.current
    val coroutineScope = rememberCoroutineScope()
    var copiedTick by remember(feedId) { mutableIntStateOf(0) }
    var isCopied by remember(feedId) { mutableStateOf(false) }
    LaunchedEffect(copiedTick) {
        if (copiedTick > 0) {
            isCopied = true
            delay(COPIED_FEED_URL_DURATION_MS)
            isCopied = false
        }
    }
    val onCopy: (String) -> Unit = { toCopy ->
        if (toCopy.isNotEmpty()) {
            coroutineScope.launch {
                runSuspendCatching {
                    clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Feed URL", toCopy)))
                }
                    .onSuccess { copiedTick++ }
            }
        }
    }
    return isCopied to onCopy
}

@Composable
private fun FeedUrlInputRow(
    urlDraft: String,
    canSave: Boolean,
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
            inputTransformation = stripLineBreaksTransformation,
            keyboardOptions =
                KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Done,
                ),
            onKeyboardAction = onSave,
            maxLines = 3,
            modifier = Modifier.weight(1f).testTag("feed_url_input"),
        )
        HeaderActionButton(
            label = "Save",
            style = if (canSave) RocheButtonStyle.PRIMARY else RocheButtonStyle.SECONDARY,
            enabled = canSave,
            onClick = onSave,
            modifier = Modifier.testTag("feed_url_save_btn"),
        )
    }
}

@Composable
private fun FeedUrlHeaderRow(
    isCopied: Boolean,
    canCopy: Boolean,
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
            enabled = canCopy,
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
    showTopDivider: Boolean = true,
) {
    if (feed.feedType != FeedType.RSS) return
    val colors = LocalRocheColors.current
    if (showTopDivider) {
        HorizontalDivider(color = colors.border, thickness = 1.dp)
    }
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
    showTopDivider: Boolean = true,
) {
    if (feed.feedType != FeedType.YOUTUBE) return
    val colors = LocalRocheColors.current
    val sourceNoun = if (extractYoutubePlaylistId(feed.url) != null) "playlist" else "channel"
    if (showTopDivider) {
        HorizontalDivider(color = colors.border, thickness = 1.dp)
    }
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
