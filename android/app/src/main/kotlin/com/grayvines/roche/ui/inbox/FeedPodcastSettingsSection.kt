package com.grayvines.roche.ui.inbox

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.MAX_PODCAST_FILTER_LENGTH
import com.grayvines.roche.model.MAX_PODCAST_MIN_DURATION_SECONDS
import com.grayvines.roche.model.MAX_PODCAST_SKIP_SECONDS
import com.grayvines.roche.model.NewEpisodesAction
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.model.podcastSettings
import com.grayvines.roche.playback.formatPlaybackSpeedLabel
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.LocalUnsavedChangesTracker
import com.grayvines.roche.ui.components.PodcastSpeedStrip
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheOutlinedTextField
import com.grayvines.roche.ui.components.RocheSegmentedOption
import com.grayvines.roche.ui.components.RocheSegmentedTrack
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.SettingToggleRow
import com.grayvines.roche.ui.components.TrackUnsavedChanges
import com.grayvines.roche.ui.components.VolumeBoostStrip
import com.grayvines.roche.ui.components.digitsOnlyInputTransformation
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors

private const val SKIP_STEP_SECONDS = 15
private const val SECONDS_PER_MINUTE = 60
private const val MAX_SKIP_DIGITS = 4
private const val MAX_MIN_DURATION_DIGITS = 5

@Composable
internal fun FeedPodcastSettingsSection(
    feed: FeedItem,
    onAction: (MainAction) -> Unit,
    defaultVolumeBoost: VolumeBoost = VolumeBoost.DEFAULT_FOR_PODCAST,
) {
    val colors = LocalRocheColors.current
    val currentSettings = feed.podcastSettings
    if (feed.feedType != FeedType.PODCAST && !currentSettings.hasNonDefaultSettings) return

    val updateSettings: (PodcastFeedSettings, String?) -> Unit = { updated, message ->
        onAction(
            MainAction.UpdatePodcastFeedSettings(
                feedId = feed.id,
                settings = updated,
                statusMessage = message,
            )
        )
    }

    HorizontalDivider(color = colors.border, thickness = 1.dp)
    FeedPodcastPlaybackControls(
        feed = feed,
        currentSettings = currentSettings,
        defaultVolumeBoost = defaultVolumeBoost,
        onAction = onAction,
        onUpdateSettings = { updated -> updateSettings(updated, null) },
    )
    PodcastNewEpisodesControl(
        selected = currentSettings.newEpisodesAction,
        onSelect = { next -> updateSettings(currentSettings.copy(newEpisodesAction = next), null) },
    )
    PodcastEpisodeFiltersCard(
        feedId = feed.id,
        settings = currentSettings,
        onSaveFilters = { include, exclude, minDuration, message ->
            updateSettings(
                currentSettings.copy(
                    includeFilter = include,
                    excludeFilter = exclude,
                    minDurationSecs = minDuration,
                ),
                message,
            )
        },
    )
    HorizontalDivider(color = colors.border, thickness = 1.dp)
}

@Composable
private fun FeedPodcastPlaybackControls(
    feed: FeedItem,
    currentSettings: PodcastFeedSettings,
    defaultVolumeBoost: VolumeBoost,
    onAction: (MainAction) -> Unit,
    onUpdateSettings: (PodcastFeedSettings) -> Unit,
) {
    SettingToggleRow(
        title = "Always download new episodes of this podcast",
        subtitle =
            "Automatically cache new episodes from ${stripInlineMathDelimiters(feed.title)} on this device",
        checked = feed.autoDownloadEpisodes,
        onCheckedChange = { enabled ->
            onAction(MainAction.SetFeedAutoDownload(feedId = feed.id, enabled = enabled))
        },
    )
    PodcastSpeedOverrideControl(feed = feed, onAction = onAction)
    PodcastSkipSilenceControl(
        selected = currentSettings.skipSilence,
        onSelect = { next -> onUpdateSettings(currentSettings.copy(skipSilence = next)) },
    )
    PodcastVolumeBoostControl(
        selected = currentSettings.volumeBoost,
        defaultVolumeBoost = defaultVolumeBoost,
        onSelect = { next -> onUpdateSettings(currentSettings.copy(volumeBoost = next)) },
    )
    PodcastSkipSecondsRow(
        feedId = feed.id,
        label = "Skip Intro",
        seconds = currentSettings.skipIntroSecs,
        testTagPrefix = "podcast_skip_intro",
        onSecondsChange = { next -> onUpdateSettings(currentSettings.copy(skipIntroSecs = next)) },
    )
    PodcastSkipSecondsRow(
        feedId = feed.id,
        label = "Skip Outro",
        seconds = currentSettings.skipEndingSecs,
        testTagPrefix = "podcast_skip_ending",
        onSecondsChange = { next -> onUpdateSettings(currentSettings.copy(skipEndingSecs = next)) },
    )
}

@Composable
internal fun PodcastSpeedOverrideControl(
    feed: FeedItem,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val speedLabel = feed.customPlaybackSpeed?.let(::formatPlaybackSpeedLabel) ?: "Global default"
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "PODCAST PLAYBACK SPEED OVERRIDE",
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
        )
        Text(
            text = speedLabel,
            color = if (feed.customPlaybackSpeed != null) colors.accentBlue else colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            modifier = Modifier.testTag("podcast_speed_value_label"),
        )
    }
    PodcastSpeedStrip(
        selectedSpeed = feed.customPlaybackSpeed,
        includeDefaultChip = true,
        onSelectDefault = {
            onAction(MainAction.SetFeedPlaybackSpeed(feedId = feed.id, speed = null))
        },
        onSelectSpeed = { preset ->
            onAction(MainAction.SetFeedPlaybackSpeed(feedId = feed.id, speed = preset))
        },
    )
}

@Composable
private fun PodcastSkipSilenceControl(
    selected: Boolean?,
    onSelect: (Boolean?) -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = "SKIP SILENCE",
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
        )
        RocheSegmentedTrack(modifier = Modifier.fillMaxWidth()) {
            RocheSegmentedOption(
                label = "Default",
                selected = selected == null,
                onClick = { onSelect(null) },
                modifier = Modifier.weight(1f).testTag("podcast_skip_silence_default"),
            )
            RocheSegmentedOption(
                label = "Off",
                selected = selected == false,
                onClick = { onSelect(false) },
                modifier = Modifier.weight(1f).testTag("podcast_skip_silence_off"),
            )
            RocheSegmentedOption(
                label = "On",
                selected = selected == true,
                onClick = { onSelect(true) },
                modifier = Modifier.weight(1f).testTag("podcast_skip_silence_on"),
            )
        }
    }
}

@Composable
private fun PodcastVolumeBoostControl(
    selected: VolumeBoost?,
    defaultVolumeBoost: VolumeBoost,
    onSelect: (VolumeBoost?) -> Unit,
) {
    val colors = LocalRocheColors.current
    val valueLabel = selected?.label ?: "Default (${defaultVolumeBoost.label})"
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "VOLUME BOOST",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
            )
            Text(
                text = valueLabel,
                color = if (selected != null) colors.accentBlue else colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                modifier = Modifier.testTag("podcast_volume_boost_value_label"),
            )
        }
        VolumeBoostStrip(
            selectedBoost = selected,
            defaultChipLabel = "Default (${defaultVolumeBoost.label})",
            onSelectDefault = { onSelect(null) },
            onSelectBoost = { preset -> onSelect(preset) },
            chipTestTagPrefix = "podcast_volume_boost_",
        )
    }
}

@Composable
private fun PodcastNewEpisodesControl(
    selected: NewEpisodesAction,
    onSelect: (NewEpisodesAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "NEW EPISODES",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
            )
            Text(
                text = selected.label,
                color = colors.textSecondary,
                fontSize = 11.sp,
                modifier = Modifier.testTag("podcast_new_episodes_subtitle"),
            )
        }
        RocheSegmentedTrack(modifier = Modifier.fillMaxWidth()) {
            RocheSegmentedOption(
                label = "Inbox",
                selected = selected == NewEpisodesAction.INBOX,
                onClick = { onSelect(NewEpisodesAction.INBOX) },
                modifier = Modifier.weight(1f).testTag("podcast_new_episodes_inbox"),
            )
            RocheSegmentedOption(
                label = "Up Next Top",
                selected = selected == NewEpisodesAction.QUEUE_TOP,
                onClick = { onSelect(NewEpisodesAction.QUEUE_TOP) },
                modifier = Modifier.weight(1f).testTag("podcast_new_episodes_queue_top"),
            )
            RocheSegmentedOption(
                label = "Up Next End",
                selected = selected == NewEpisodesAction.QUEUE_BOTTOM,
                onClick = { onSelect(NewEpisodesAction.QUEUE_BOTTOM) },
                modifier = Modifier.weight(1f).testTag("podcast_new_episodes_queue_bottom"),
            )
        }
    }
}

@Composable
internal fun AutoFlushSkipDraftEffect(
    feedId: String,
    testTagPrefix: String,
    draft: String,
    seconds: Int,
    onSecondsChange: (Int) -> Unit,
) {
    val tracker = LocalUnsavedChangesTracker.current
    val latestDraft by rememberUpdatedState(draft)
    val latestSeconds by rememberUpdatedState(seconds)
    val latestOnChange by rememberUpdatedState(onSecondsChange)
    val parsedDraft = draft.toIntOrNull()?.coerceIn(0, MAX_PODCAST_SKIP_SECONDS) ?: 0
    TrackUnsavedChanges(
        key = "podcast_skip_${feedId}_$testTagPrefix",
        isDirty = parsedDraft != seconds,
    )
    DisposableEffect(feedId, testTagPrefix) {
        onDispose {
            if (tracker?.isDiscarding != true) {
                val next = latestDraft.toIntOrNull()?.coerceIn(0, MAX_PODCAST_SKIP_SECONDS) ?: 0
                if (next != latestSeconds) latestOnChange(next)
            }
        }
    }
}

@Composable
private fun PodcastSkipSecondsRow(
    feedId: String,
    label: String,
    seconds: Int,
    testTagPrefix: String,
    onSecondsChange: (Int) -> Unit,
) {
    val colors = LocalRocheColors.current
    var draft by rememberSaveable(feedId, testTagPrefix) { mutableStateOf(seconds.toString()) }
    var hadFocus by remember(feedId, testTagPrefix) { mutableStateOf(false) }

    LaunchedEffect(seconds) {
        val draftValue = draft.toIntOrNull()?.coerceIn(0, MAX_PODCAST_SKIP_SECONDS) ?: 0
        if (draftValue != seconds) draft = seconds.toString()
    }
    AutoFlushSkipDraftEffect(feedId, testTagPrefix, draft, seconds, onSecondsChange)
    val commitDraft = {
        val next = draft.toIntOrNull()?.coerceIn(0, MAX_PODCAST_SKIP_SECONDS) ?: 0
        draft = next.toString()
        if (next != seconds) onSecondsChange(next)
    }

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = label, color = colors.textPrimary, fontSize = 13.5.sp)
            Text(
                text = formatCompactSecondsLabel(seconds),
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
        }
        PodcastSkipStepperBar(
            label = label,
            seconds = seconds,
            draft = draft,
            testTagPrefix = testTagPrefix,
            onDraftChange = { draft = it },
            onCommit = commitDraft,
            onFocusChanged = { focused ->
                if (hadFocus && !focused) commitDraft()
                hadFocus = focused
            },
            onStep = { next ->
                draft = next.toString()
                if (next != seconds) onSecondsChange(next)
            },
        )
    }
}

@Composable
private fun PodcastSkipStepperBar(
    label: String,
    seconds: Int,
    draft: String,
    testTagPrefix: String,
    onDraftChange: (String) -> Unit,
    onCommit: () -> Unit,
    onFocusChanged: (Boolean) -> Unit,
    onStep: (Int) -> Unit,
) {
    val baseSeconds = (draft.trim().toIntOrNull() ?: seconds).coerceIn(0, MAX_PODCAST_SKIP_SECONDS)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HeaderActionButton(
            label = "−15s",
            contentDescription = "Decrease $label by 15 seconds",
            enabled = baseSeconds > 0,
            onClick = { onStep((baseSeconds - SKIP_STEP_SECONDS).coerceAtLeast(0)) },
            modifier = Modifier.testTag("${testTagPrefix}_minus"),
        )
        RocheOutlinedTextField(
            value = draft,
            onValueChange = { raw ->
                onDraftChange(raw.filter(Char::isDigit).take(MAX_SKIP_DIGITS))
            },
            singleLine = true,
            suffix = { Text("s", fontSize = 11.sp) },
            textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
            inputTransformation = digitsOnlyInputTransformation(MAX_SKIP_DIGITS),
            keyboardOptions =
                KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Done,
                    autoCorrectEnabled = false,
                ),
            onKeyboardAction = onCommit,
            modifier =
                Modifier.weight(1f)
                    .widthIn(min = 96.dp)
                    .onFocusChanged { state -> onFocusChanged(state.isFocused) }
                    .semantics { contentDescription = "$label in seconds" }
                    .testTag("${testTagPrefix}_input"),
        )
        HeaderActionButton(
            label = "+15s",
            contentDescription = "Increase $label by 15 seconds",
            enabled = baseSeconds < MAX_PODCAST_SKIP_SECONDS,
            onClick = {
                onStep((baseSeconds + SKIP_STEP_SECONDS).coerceAtMost(MAX_PODCAST_SKIP_SECONDS))
            },
            modifier = Modifier.testTag("${testTagPrefix}_plus"),
        )
    }
}

@Composable
private fun PodcastEpisodeFiltersCard(
    feedId: String,
    settings: PodcastFeedSettings,
    onSaveFilters: (String, String, Int?, String?) -> Unit,
) {
    val hasActive = hasActivePodcastFilters(settings)
    var expanded by rememberSaveable(feedId) { mutableStateOf(hasActive) }
    var includeDraft by
        rememberSaveable(feedId, settings.includeFilter) { mutableStateOf(settings.includeFilter) }
    var excludeDraft by
        rememberSaveable(feedId, settings.excludeFilter) { mutableStateOf(settings.excludeFilter) }
    var minDurDraft by
        rememberSaveable(feedId, settings.minDurationSecs) {
            mutableStateOf(settings.minDurationSecs?.takeIf { it > 0 }?.toString().orEmpty())
        }
    val parsedMin = parseMinDurationDraft(minDurDraft)
    val hasDirty =
        includeDraft.trim() != settings.includeFilter ||
            excludeDraft.trim() != settings.excludeFilter ||
            parsedMin != settings.minDurationSecs?.takeIf { it > 0 }
    TrackUnsavedChanges(key = "podcast_filters_$feedId", isDirty = hasDirty)

    PodcastFiltersCardShell(
        settings = settings,
        hasActive = hasActive,
        hasDirty = hasDirty,
        expanded = expanded,
        includeDraft = includeDraft,
        excludeDraft = excludeDraft,
        minDurDraft = minDurDraft,
        parsedMin = parsedMin,
        onToggleExpanded = { expanded = !expanded },
        onIncludeChange = { includeDraft = it.take(MAX_PODCAST_FILTER_LENGTH) },
        onExcludeChange = { excludeDraft = it.take(MAX_PODCAST_FILTER_LENGTH) },
        onMinDurChange = { raw ->
            minDurDraft = raw.filter(Char::isDigit).take(MAX_MIN_DURATION_DIGITS)
        },
        onSave = {
            onSaveFilters(
                includeDraft.trim(),
                excludeDraft.trim(),
                parsedMin,
                "Saved episode filters",
            )
        },
        onClear = {
            clearPodcastFilterDrafts(
                hasPersistedFilters = hasActive,
                onResetDrafts = {
                    includeDraft = ""
                    excludeDraft = ""
                    minDurDraft = ""
                },
                onPersistClear = { onSaveFilters("", "", null, "Cleared episode filters") },
            )
        },
    )
}

@Composable
internal fun PodcastFiltersCardShell(
    settings: PodcastFeedSettings,
    hasActive: Boolean,
    hasDirty: Boolean,
    expanded: Boolean,
    includeDraft: String,
    excludeDraft: String,
    minDurDraft: String,
    parsedMin: Int?,
    onToggleExpanded: () -> Unit,
    onIncludeChange: (String) -> Unit,
    onExcludeChange: (String) -> Unit,
    onMinDurChange: (String) -> Unit,
    onSave: () -> Unit,
    onClear: () -> Unit,
) {
    val collapsedSummary = if (!expanded && hasActive) summarizePodcastFilters(settings) else null
    RocheSurfaceCard {
        Column(modifier = Modifier.fillMaxWidth()) {
            PodcastFiltersHeader(
                hasActiveFilters = hasActive,
                hasUnsavedChanges = hasDirty,
                expanded = expanded,
                collapsedSummary = collapsedSummary,
                onToggleExpanded = onToggleExpanded,
            )
            if (expanded) {
                Column(
                    modifier =
                        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PodcastEpisodeFiltersBody(
                        includeDraft = includeDraft,
                        excludeDraft = excludeDraft,
                        minDurDraft = minDurDraft,
                        parsedMin = parsedMin,
                        hasDirty = hasDirty,
                        onIncludeChange = onIncludeChange,
                        onExcludeChange = onExcludeChange,
                        onMinDurChange = onMinDurChange,
                        onSave = onSave,
                        onClear = onClear,
                    )
                }
            }
        }
    }
}

internal fun hasActivePodcastFilters(settings: PodcastFeedSettings): Boolean =
    settings.includeFilter.isNotBlank() ||
        settings.excludeFilter.isNotBlank() ||
        settings.minDurationSecs != null && settings.minDurationSecs > 0

@Composable
private fun PodcastFiltersHeader(
    hasActiveFilters: Boolean,
    hasUnsavedChanges: Boolean,
    expanded: Boolean,
    collapsedSummary: String?,
    onToggleExpanded: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val toggleState = if (expanded) "Expanded" else "Collapsed"
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClick = onToggleExpanded)
                .semantics { stateDescription = toggleState }
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .testTag("podcast_filters_toggle"),
        verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
    ) {
        PodcastFiltersHeaderRow(
            hasActiveFilters = hasActiveFilters,
            hasUnsavedChanges = hasUnsavedChanges,
            expanded = expanded,
        )
        if (collapsedSummary != null) {
            Text(text = collapsedSummary, color = colors.textMuted, fontSize = 11.5.sp)
        }
    }
}

@Composable
private fun PodcastFiltersHeaderRow(
    hasActiveFilters: Boolean,
    hasUnsavedChanges: Boolean,
    expanded: Boolean,
) {
    val colors = LocalRocheColors.current
    val headerTitle = if (hasActiveFilters) "EPISODE FILTERS · ACTIVE" else "EPISODE FILTERS"
    val headerColor = if (hasActiveFilters) colors.accentBlue else colors.textMuted
    val toggleLabel = if (expanded) "Hide" else "Edit"
    val chevron = if (expanded) "▴" else "▾"
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = headerTitle,
                color = headerColor,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
            )
            if (hasUnsavedChanges) {
                Text(
                    text = "Unsaved changes",
                    color = colors.accentBlue,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.testTag("podcast_filters_unsaved_badge"),
                )
            }
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = toggleLabel,
                color = colors.textSecondary,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                maxLines = 1,
            )
            Text(
                text = chevron,
                color = colors.textSecondary,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

@Composable
private fun PodcastEpisodeFiltersBody(
    includeDraft: String,
    excludeDraft: String,
    minDurDraft: String,
    parsedMin: Int?,
    hasDirty: Boolean,
    onIncludeChange: (String) -> Unit,
    onExcludeChange: (String) -> Unit,
    onMinDurChange: (String) -> Unit,
    onSave: () -> Unit,
    onClear: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val hasAnyDraft =
        includeDraft.isNotBlank() || excludeDraft.isNotBlank() || minDurDraft.isNotBlank()

    PodcastFilterTextFields(
        includeDraft = includeDraft,
        excludeDraft = excludeDraft,
        minDurDraft = minDurDraft,
        parsedMin = parsedMin,
        onIncludeChange = onIncludeChange,
        onExcludeChange = onExcludeChange,
        onMinDurChange = onMinDurChange,
        onDone = onSave,
    )
    Text(
        text =
            "Case-insensitive title match (any keyword). Separate with commas or spaces with " +
                "\"quotes\". Exclude overrides include; applies to new episodes.",
        color = colors.textMuted,
        fontSize = 11.sp,
        lineHeight = 15.sp,
    )
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        HeaderActionButton(
            label = "Save Filters",
            style = if (hasDirty) RocheButtonStyle.PRIMARY else RocheButtonStyle.SECONDARY,
            enabled = hasDirty,
            onClick = onSave,
            modifier = Modifier.testTag("podcast_filters_save_btn"),
        )
        if (hasAnyDraft) {
            HeaderActionButton(
                label = "Clear",
                onClick = onClear,
                modifier = Modifier.testTag("podcast_filters_clear_btn"),
            )
        }
    }
}

@Composable
private fun PodcastFilterTextFields(
    includeDraft: String,
    excludeDraft: String,
    minDurDraft: String,
    parsedMin: Int?,
    onIncludeChange: (String) -> Unit,
    onExcludeChange: (String) -> Unit,
    onMinDurChange: (String) -> Unit,
    onDone: () -> Unit,
) {
    RocheOutlinedTextField(
        value = includeDraft,
        onValueChange = onIncludeChange,
        label = { Text("Include keywords", fontSize = 12.sp) },
        placeholder = { Text("e.g. interview, \"deep dive\"", fontSize = 12.sp) },
        maxLines = 2,
        modifier = Modifier.fillMaxWidth().testTag("podcast_include_filter_input"),
    )
    RocheOutlinedTextField(
        value = excludeDraft,
        onValueChange = onExcludeChange,
        label = { Text("Exclude keywords", fontSize = 12.sp) },
        placeholder = { Text("e.g. trailer, bonus", fontSize = 12.sp) },
        maxLines = 2,
        modifier = Modifier.fillMaxWidth().testTag("podcast_exclude_filter_input"),
    )
    RocheOutlinedTextField(
        value = minDurDraft,
        onValueChange = onMinDurChange,
        label = { Text("Min duration (seconds)", fontSize = 12.sp) },
        placeholder = { Text("No minimum (e.g. 300 = 5m)", fontSize = 12.sp) },
        supportingText = {
            val preview =
                parsedMin?.let { "Ignores episodes shorter than ${formatCompactSecondsLabel(it)}" }
                    ?: "Leave blank to keep episodes of any length"
            Text(preview, fontSize = 11.sp)
        },
        singleLine = true,
        keyboardOptions =
            KeyboardOptions(
                keyboardType = KeyboardType.Number,
                imeAction = ImeAction.Done,
                autoCorrectEnabled = false,
            ),
        onKeyboardAction = onDone,
        modifier = Modifier.fillMaxWidth().testTag("podcast_min_duration_input"),
    )
}

internal fun parseMinDurationDraft(raw: String): Int? =
    raw.trim()
        .takeIf { it.isNotEmpty() }
        ?.toIntOrNull()
        ?.takeIf { it > 0 }
        ?.coerceAtMost(MAX_PODCAST_MIN_DURATION_SECONDS)

internal fun formatCompactSecondsLabel(seconds: Int): String {
    val clean = seconds.coerceAtLeast(0)
    if (clean < SECONDS_PER_MINUTE) return "${clean}s"
    val mins = clean / SECONDS_PER_MINUTE
    val rem = clean % SECONDS_PER_MINUTE
    return if (rem == 0) "${mins}m" else "${mins}m ${rem}s"
}

internal fun clearPodcastFilterDrafts(
    hasPersistedFilters: Boolean,
    onResetDrafts: () -> Unit,
    onPersistClear: () -> Unit,
) {
    onResetDrafts()
    if (hasPersistedFilters) {
        onPersistClear()
    }
}

internal fun summarizePodcastFilters(settings: PodcastFeedSettings): String = buildList {
    if (settings.includeFilter.isNotBlank()) add("Include: ${settings.includeFilter}")
    if (settings.excludeFilter.isNotBlank()) add("Exclude: ${settings.excludeFilter}")
    settings.minDurationSecs
        ?.takeIf { it > 0 }
        ?.let { add("Min: ${formatCompactSecondsLabel(it)}") }
}
    .joinToString(" · ")
