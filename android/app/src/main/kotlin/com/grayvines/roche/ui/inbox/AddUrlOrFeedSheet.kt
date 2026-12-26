package com.grayvines.roche.ui.inbox

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.isArxivUrl
import com.grayvines.roche.core.isLikelyFeedUrl
import com.grayvines.roche.core.isYoutubeChannelOrFeed
import com.grayvines.roche.data.feeds.normalizeUserSubmittedUrl
import com.grayvines.roche.data.isYoutubeFeedInput
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.ui.components.FilterChipPill
import com.grayvines.roche.ui.components.RocheFormModalBottomSheet
import com.grayvines.roche.ui.components.RocheOutlinedTextField
import com.grayvines.roche.ui.components.RocheSegmentedOption
import com.grayvines.roche.ui.components.RocheSegmentedTrack
import com.grayvines.roche.ui.components.SettingToggleRow
import com.grayvines.roche.ui.components.SheetActionFooter
import com.grayvines.roche.ui.shell.AddSheetMode
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import java.net.URI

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
