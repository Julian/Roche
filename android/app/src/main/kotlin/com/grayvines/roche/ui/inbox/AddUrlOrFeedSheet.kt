package com.grayvines.roche.ui.inbox

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.inferFeedTypeWireValue
import com.grayvines.roche.core.isArxivUrl
import com.grayvines.roche.core.isSubscriptionWrapperUrl
import com.grayvines.roche.data.feeds.isLikelyAddFeedInput
import com.grayvines.roche.data.feeds.isSubscribablePodcastDirectoryUrl
import com.grayvines.roche.data.feeds.normalizeUserSubmittedUrl
import com.grayvines.roche.data.isYoutubeFeedInput
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.ui.components.FilterChipPill
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.RocheButtonStyle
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
    feedType: FeedType? = null,
    initialFeedType: FeedType? = feedType,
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
    val feedTypeOverride: MutableState<FeedType?>,
    val showInInbox: MutableState<Boolean>,
    private val initialMode: AddSheetMode,
    private val initialUrl: String,
    private val initialHintedFeedType: FeedType?,
) {
    val detectedFeedType: FeedType?
        get() = detectAutoSubscribeFeedType(url.value)

    val isAutoPodcastHint: Boolean
        get() =
            detectAutoPodcastHint(url.value) ||
                initialHintedFeedType == FeedType.PODCAST &&
                    url.value.trim() == initialUrl.trim() &&
                    detectedFeedType == null

    val submittedFeedType: FeedType?
        get() = resolveSubmittedAddFeedType(url.value, feedTypeOverride.value)

    fun updateUrl(next: String) {
        url.value = next
        if (next.isBlank()) {
            feedTypeOverride.value = null
        }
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
        modeManuallyPicked.value = true
    }

    fun selectFeedTypeOverride(override: FeedType?) {
        feedTypeOverride.value = override
    }

    fun submitIfReady(
        isSubmitting: Boolean,
        onSave: (String, String?, String, AddSheetMode, FeedType?, Boolean) -> Unit,
    ) {
        if (isSubmitting || url.value.isBlank()) return
        val isFeed = mode.value == AddSheetMode.SUBSCRIBE_FEED
        onSave(
            url.value,
            title.value.takeIf { it.isNotBlank() },
            tags.value,
            mode.value,
            if (isFeed) submittedFeedType else null,
            if (isFeed) showInInbox.value else true,
        )
    }
}

@Composable
private fun rememberAddSheetDraftState(
    initialUrl: String,
    initialTitle: String,
    defaultMode: AddSheetMode,
    initialHintedFeedType: FeedType?,
    sheetInstanceId: Long,
): AddSheetDraftState {
    val initialMode =
        remember(initialUrl, defaultMode) { resolveInitialAddMode(initialUrl, defaultMode) }
    val saveKey = arrayOf<Any>(initialUrl, initialTitle, defaultMode, sheetInstanceId)
    return AddSheetDraftState(
        url = rememberSaveable(*saveKey) { mutableStateOf(initialUrl) },
        title = rememberSaveable(*saveKey) { mutableStateOf(initialTitle) },
        tags = rememberSaveable(*saveKey) { mutableStateOf("") },
        mode = rememberSaveable(*saveKey) { mutableStateOf(initialMode) },
        modeManuallyPicked = rememberSaveable(*saveKey) { mutableStateOf(false) },
        feedTypeOverride = rememberSaveable(*saveKey) { mutableStateOf(null) },
        showInInbox = rememberSaveable(*saveKey) { mutableStateOf(true) },
        initialMode = initialMode,
        initialUrl = initialUrl,
        initialHintedFeedType = initialHintedFeedType,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddUrlOrFeedBottomSheet(
    initialUrl: String,
    initialTitle: String = "",
    defaultMode: AddSheetMode = AddSheetMode.WANT_TO_READ,
    initialHintedFeedType: FeedType? = null,
    sheetInstanceId: Long = 0L,
    isSubmitting: Boolean = false,
    errorMessage: String? = null,
    onClearError: () -> Unit = {},
    onImportDocument: () -> Unit = {},
    onDismiss: () -> Unit,
    onSave: (String, String?, String, AddSheetMode, FeedType?, Boolean) -> Unit,
) {
    val draft =
        rememberAddSheetDraftState(
            initialUrl = initialUrl,
            initialTitle = initialTitle,
            defaultMode = defaultMode,
            initialHintedFeedType = initialHintedFeedType,
            sheetInstanceId = sheetInstanceId,
        )
    val initialMode =
        remember(initialUrl, defaultMode) { resolveInitialAddMode(initialUrl, defaultMode) }
    val initialFeedType =
        remember(initialUrl) { resolveSubmittedAddFeedType(initialUrl, feedTypeOverride = null) }
    val submittedFeedType = draft.submittedFeedType
    val hasUnsavedChanges =
        !isSubmitting &&
            hasAddUrlSheetUnsavedChanges(
                url = draft.url.value,
                title = draft.title.value,
                tags = draft.tags.value,
                initialUrl = initialUrl,
                initialTitle = initialTitle,
                mode = draft.mode.value,
                initialMode = initialMode,
                feedType = submittedFeedType,
                initialFeedType = initialFeedType,
                showInInbox = draft.showInInbox.value,
            )

    RocheFormModalBottomSheet(
        hasUnsavedChanges = hasUnsavedChanges,
        guardKey = listOf(initialUrl, initialTitle, defaultMode, sheetInstanceId),
        dismissEnabled = true,
        onDismiss = onDismiss,
    ) { guard ->
        AddSheetFormBody(
            draft = draft,
            isSubmitting = isSubmitting,
            errorMessage = errorMessage,
            onClearError = onClearError,
            onImportDocument = {
                onDismiss()
                onImportDocument()
            },
            onCancel = if (isSubmitting) onDismiss else guard.requestDismiss,
            onSubmit = { draft.submitIfReady(isSubmitting, onSave) },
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

internal fun detectAutoPodcastHint(rawUrl: String): Boolean {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty() || detectAutoSubscribeFeedType(trimmed) != null) return false
    val normalized = normalizeUserSubmittedUrl(trimmed)
    return inferFeedTypeWireValue(trimmed) == FeedType.PODCAST.wireValue ||
        inferFeedTypeWireValue(normalized) == FeedType.PODCAST.wireValue ||
        isSubscribablePodcastDirectoryUrl(trimmed) ||
        isSubscribablePodcastDirectoryUrl(normalized)
}

internal fun resolveSubmittedAddFeedType(
    rawUrl: String,
    feedTypeOverride: FeedType?,
): FeedType? = detectAutoSubscribeFeedType(rawUrl) ?: feedTypeOverride

internal fun resolveAddSheetModeForUrl(
    nextUrl: String,
    currentMode: AddSheetMode,
    initialMode: AddSheetMode,
    modeManuallyPicked: Boolean,
): AddSheetMode {
    if (modeManuallyPicked) return currentMode
    val trimmed = nextUrl.trim()
    return if (isLikelyAddFeedInput(trimmed)) AddSheetMode.SUBSCRIBE_FEED else initialMode
}

private fun resolveInitialAddMode(initialUrl: String, defaultMode: AddSheetMode): AddSheetMode =
    if (isLikelyAddFeedInput(initialUrl)) {
        AddSheetMode.SUBSCRIBE_FEED
    } else {
        defaultMode
    }

@Composable
private fun AddSheetFormBody(
    draft: AddSheetDraftState,
    isSubmitting: Boolean,
    errorMessage: String?,
    onClearError: () -> Unit,
    onImportDocument: () -> Unit,
    onCancel: () -> Unit,
    onSubmit: () -> Unit,
) {
    val mode = draft.mode.value
    val isFeedMode = mode == AddSheetMode.SUBSCRIBE_FEED
    val url = draft.url.value
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp)
                .testTag("add_url_or_feed_sheet"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AddSheetHeaderTitle(isFeedMode = isFeedMode)
        AddSheetModeSelectorRow(
            selectedMode = mode,
            enabled = !isSubmitting,
            onSelectMode = { next ->
                draft.selectMode(next)
                onClearError()
            },
        )
        AddSheetUrlAndTitleFields(
            draft = draft,
            isFeedMode = isFeedMode,
            enabled = !isSubmitting,
            onClearError = onClearError,
            onSubmit = onSubmit,
        )
        AddSheetModeExtraField(
            draft = draft,
            isFeedMode = isFeedMode,
            enabled = !isSubmitting,
            onClearError = onClearError,
        )
        AddSheetImportDocumentButton(
            visible = !isFeedMode,
            enabled = !isSubmitting,
            onClick = onImportDocument,
        )
        AddSheetBusyIndicator(isSubmitting = isSubmitting, isFeedMode = isFeedMode)
        AddSheetInlineErrorText(errorMessage = errorMessage)
        SheetActionFooter(
            confirmLabel = resolveAddSheetConfirmLabel(isSubmitting, isFeedMode),
            cancelEnabled = true,
            confirmEnabled = !isSubmitting && url.isNotBlank(),
            cancelTestTag = "add_sheet_cancel_btn",
            confirmTestTag = "add_sheet_submit_btn",
            onCancel = onCancel,
            onConfirm = onSubmit,
        )
        Spacer(modifier = Modifier.height(14.dp))
    }
}

@Composable
private fun AddSheetHeaderTitle(isFeedMode: Boolean) {
    val colors = LocalRocheColors.current
    Text(
        text = if (isFeedMode) "Subscribe to Feed" else LABEL_ADD_TO_QUEUE,
        color = colors.textPrimary,
        fontFamily = currentHeadlineFontFamily(),
        fontSize = 18.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.semantics { heading() },
    )
}

@Composable
private fun AddSheetImportDocumentButton(
    visible: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    if (!visible) return
    HeaderActionButton(
        label = "Import EPUB / PDF…",
        style = RocheButtonStyle.SECONDARY,
        enabled = enabled,
        fillWidth = true,
        onClick = onClick,
        modifier = Modifier.testTag("add_sheet_import_document_btn"),
    )
}

private fun resolveAddSheetConfirmLabel(isSubmitting: Boolean, isFeedMode: Boolean): String =
    when {
        isSubmitting && isFeedMode -> "Finding feed…"
        isSubmitting -> "Saving…"
        isFeedMode -> "Subscribe Feed"
        else -> LABEL_ADD_TO_QUEUE
    }

@Composable
private fun AddSheetBusyIndicator(isSubmitting: Boolean, isFeedMode: Boolean) {
    if (!isSubmitting) return
    val colors = LocalRocheColors.current
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.testTag("add_sheet_busy_indicator"),
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(16.dp),
            strokeWidth = 2.dp,
            color = colors.accentBlue,
        )
        Text(
            text = if (isFeedMode) "Discovering feed…" else "Saving to queue…",
            color = colors.textSecondary,
            fontSize = 12.sp,
        )
    }
}

@Composable
private fun AddSheetInlineErrorText(errorMessage: String?) {
    if (errorMessage.isNullOrBlank()) return
    val colors = LocalRocheColors.current
    Text(
        text = errorMessage,
        color = colors.accentIndianRed,
        fontSize = 12.sp,
        modifier =
            Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                .testTag("add_sheet_error_text"),
    )
}

@Composable
private fun AddSheetUrlAndTitleFields(
    draft: AddSheetDraftState,
    isFeedMode: Boolean,
    enabled: Boolean,
    onClearError: () -> Unit,
    onSubmit: () -> Unit,
) {
    val url = draft.url.value
    val urlHint = resolveAddSheetUrlHint(isFeedMode)
    RocheOutlinedTextField(
        value = url,
        onValueChange = { next ->
            draft.updateUrl(next)
            onClearError()
        },
        enabled = enabled,
        label = { Text(urlHint) },
        keyboardOptions =
            KeyboardOptions(
                keyboardType = KeyboardType.Uri,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Done,
            ),
        onKeyboardAction = onSubmit,
        singleLine = true,
        modifier = Modifier.fillMaxWidth().testTag("add_sheet_url_input"),
    )
    AddSheetHomepageHintChip(
        visible = !isFeedMode && isBareHomepageCandidate(url),
        enabled = enabled,
        onSwitchToFeed = {
            draft.selectMode(AddSheetMode.SUBSCRIBE_FEED)
            onClearError()
        },
    )
    RocheOutlinedTextField(
        value = draft.title.value,
        onValueChange = { next ->
            draft.title.value = next
            onClearError()
        },
        enabled = enabled,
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
private fun AddSheetHomepageHintChip(
    visible: Boolean,
    enabled: Boolean,
    onSwitchToFeed: () -> Unit,
) {
    if (!visible) return
    FilterChipPill(
        label = "Site homepage? Switch to Subscribe Feed →",
        selected = false,
        enabled = enabled,
        onClick = onSwitchToFeed,
        modifier = Modifier.testTag("add_sheet_homepage_hint"),
    )
}

@Composable
private fun AddSheetModeExtraField(
    draft: AddSheetDraftState,
    isFeedMode: Boolean,
    enabled: Boolean,
    onClearError: () -> Unit,
) {
    val colors = LocalRocheColors.current
    if (isFeedMode) {
        SettingToggleRow(
            title = LABEL_SHOW_IN_INBOX,
            subtitle = SUBTITLE_SHOW_IN_INBOX,
            checked = draft.showInInbox.value,
            enabled = enabled,
            onCheckedChange = { checked ->
                draft.showInInbox.value = checked
                onClearError()
            },
            modifier = Modifier.testTag("add_feed_show_in_inbox_toggle"),
        )
        when (draft.detectedFeedType) {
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
                AddSheetFeedTypeSelector(
                    selectedOverride = draft.feedTypeOverride.value,
                    isAutoPodcastHint = draft.isAutoPodcastHint,
                    enabled = enabled,
                    onSelectOverride = { override ->
                        draft.selectFeedTypeOverride(override)
                        onClearError()
                    },
                )
        }
    } else {
        RocheOutlinedTextField(
            value = draft.tags.value,
            onValueChange = { next ->
                draft.tags.value = next
                onClearError()
            },
            enabled = enabled,
            label = { Text("Tags (comma-separated)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("add_sheet_tags_input"),
        )
    }
}

@Composable
private fun AddSheetFeedTypeSelector(
    selectedOverride: FeedType?,
    isAutoPodcastHint: Boolean,
    enabled: Boolean,
    onSelectOverride: (FeedType?) -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.testTag("add_feed_type_selector"),
    ) {
        Text(
            text = "FEED TYPE",
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
        )
        RocheSegmentedTrack(modifier = Modifier.fillMaxWidth()) {
            RocheSegmentedOption(
                label = "Auto",
                selected = selectedOverride == null,
                enabled = enabled,
                onClick = { onSelectOverride(null) },
                modifier = Modifier.weight(1f).testTag("add_feed_type_auto"),
            )
            RocheSegmentedOption(
                label = "RSS / Blog",
                selected = selectedOverride == FeedType.RSS,
                enabled = enabled,
                onClick = { onSelectOverride(FeedType.RSS) },
                modifier = Modifier.weight(1f).testTag("add_feed_type_rss"),
            )
            RocheSegmentedOption(
                label = "Podcast",
                selected = selectedOverride == FeedType.PODCAST,
                enabled = enabled,
                onClick = { onSelectOverride(FeedType.PODCAST) },
                modifier = Modifier.weight(1f).testTag("add_feed_type_podcast"),
            )
        }
        if (selectedOverride == null && isAutoPodcastHint) {
            Text(
                text = "Podcast detected automatically",
                color = colors.accentBlue,
                fontSize = 11.5.sp,
                modifier = Modifier.testTag("add_feed_podcast_detected"),
            )
        }
    }
}

@Composable
private fun AddSheetModeSelectorRow(
    selectedMode: AddSheetMode,
    enabled: Boolean,
    onSelectMode: (AddSheetMode) -> Unit,
) {
    RocheSegmentedTrack(modifier = Modifier.fillMaxWidth()) {
        RocheSegmentedOption(
            label = "Queue",
            selected = selectedMode == AddSheetMode.WANT_TO_READ,
            enabled = enabled,
            onClick = { onSelectMode(AddSheetMode.WANT_TO_READ) },
            modifier = Modifier.weight(1f).testTag("add_mode_want_to_read"),
        )
        RocheSegmentedOption(
            label = "Subscribe Feed",
            selected = selectedMode == AddSheetMode.SUBSCRIBE_FEED,
            enabled = enabled,
            onClick = { onSelectMode(AddSheetMode.SUBSCRIBE_FEED) },
            modifier = Modifier.weight(1f).testTag("add_mode_subscribe_feed"),
        )
    }
}

private fun isBareHomepageCandidate(rawInput: String): Boolean {
    val trimmed = rawInput.trim()
    if (trimmed.isEmpty() || isLikelyAddFeedInput(trimmed)) return false
    val normalized = normalizeUserSubmittedUrl(trimmed)
    if (isSubscriptionWrapperUrl(normalized)) return false
    val parsed = runCatching { URI.create(normalized) }.getOrNull() ?: return false
    val host = parsed.host.orEmpty()
    val hasValidHost = '.' in host && !host.startsWith('.') && !host.endsWith('.')
    val isRootPath = parsed.path.isNullOrEmpty() || parsed.path == "/"
    return hasValidHost && isRootPath && parsed.query.isNullOrEmpty()
}
