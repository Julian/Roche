package com.grayvines.roche.ui.share

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.ShareCatalogDraft
import com.grayvines.roche.ShareCatalogSubmission
import com.grayvines.roche.ShareCatalogUrlAnalysis
import com.grayvines.roche.analyzeCatalogShareUrl
import com.grayvines.roche.core.WANT_TO_READ_TITLE
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.normalizeCatalogShareUrlInput
import com.grayvines.roche.shouldAttachCatalogShareUrlByDefault
import com.grayvines.roche.ui.catalog.ConsumptionStatusSegmentedRow
import com.grayvines.roche.ui.catalog.creatorFieldLabelForKind
import com.grayvines.roche.ui.components.FilterChipPill
import com.grayvines.roche.ui.components.RocheFormModalBottomSheet
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheOutlinedTextField
import com.grayvines.roche.ui.components.RocheSegmentedOption
import com.grayvines.roche.ui.components.RocheSegmentedTrack
import com.grayvines.roche.ui.components.SettingToggleRow
import com.grayvines.roche.ui.components.SheetActionFooter
import com.grayvines.roche.ui.components.digitsOnlyInputTransformation
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

private const val SHARE_YEAR_MAX_DIGITS = 4
private const val CREATOR_WEIGHT = 1.45f
private const val YEAR_WEIGHT = 0.9f

internal data class ShareCatalogDirtySnapshot(
    val addToWant: Boolean,
    val kind: EntryKind,
    val status: ConsumptionStatus,
    val title: String,
    val creators: String,
    val yearText: String,
    val notes: String,
    val attachUrl: Boolean,
    val urlText: String,
)

internal fun hasShareCatalogUnsavedChanges(
    current: ShareCatalogDirtySnapshot,
    initial: ShareCatalogDirtySnapshot,
): Boolean {
    val notesVisible = !current.addToWant
    val urlChanged =
        current.attachUrl != initial.attachUrl ||
            current.attachUrl && current.urlText.trim() != initial.urlText.trim()
    return current.title.trim() != initial.title.trim() ||
        current.creators.trim() != initial.creators.trim() ||
        current.yearText.trim() != initial.yearText.trim() ||
        notesVisible && current.notes.trim().isNotEmpty() ||
        current.addToWant != initial.addToWant ||
        current.kind != initial.kind ||
        notesVisible && current.status != initial.status ||
        urlChanged
}

private class ShareCatalogFormState(
    val initial: ShareCatalogDirtySnapshot,
    val addToWant: MutableState<Boolean>,
    val kind: MutableState<EntryKind>,
    val status: MutableState<ConsumptionStatus>,
    val title: MutableState<String>,
    val creators: MutableState<String>,
    val yearText: MutableState<String>,
    val notes: MutableState<String>,
    val attachUrl: MutableState<Boolean>,
    val urlText: MutableState<String>,
    val hasUserEditedUrlChoice: MutableState<Boolean>,
) {
    fun hasUnsavedChanges(): Boolean =
        hasShareCatalogUnsavedChanges(
            current =
                ShareCatalogDirtySnapshot(
                    addToWant = addToWant.value,
                    kind = kind.value,
                    status = status.value,
                    title = title.value,
                    creators = creators.value,
                    yearText = yearText.value,
                    notes = notes.value,
                    attachUrl = attachUrl.value,
                    urlText = urlText.value,
                ),
            initial = initial,
        )

    fun toSubmission(): ShareCatalogSubmission =
        ShareCatalogSubmission(
            kind = kind.value,
            title = title.value,
            creatorsCsv = creators.value,
            releaseYear = yearText.value.toIntOrNull(),
            addToWant = addToWant.value,
            status = status.value,
            notes = notes.value,
            attachUrl = attachUrl.value,
            urlInput = urlText.value,
        )
}

private fun shareCatalogDraftKey(draft: ShareCatalogDraft): List<Any?> =
    listOf(
        draft.sharedUrl,
        draft.initialTitle,
        draft.initialKind,
        draft.initialYear,
        draft.defaultAttachUrl,
    )

@Composable
private fun rememberShareCatalogFormState(draft: ShareCatalogDraft): ShareCatalogFormState {
    val formKey = remember(draft) { shareCatalogDraftKey(draft) }
    val initial =
        remember(formKey) {
            ShareCatalogDirtySnapshot(
                addToWant = true,
                kind = draft.initialKind,
                status = ConsumptionStatus.CONSUMED,
                title = draft.initialTitle,
                creators = "",
                yearText = draft.initialYear?.toString().orEmpty(),
                notes = "",
                attachUrl = draft.defaultAttachUrl,
                urlText = draft.sharedUrl.orEmpty(),
            )
        }
    return ShareCatalogFormState(
        initial = initial,
        addToWant = rememberSaveable(formKey) { mutableStateOf(initial.addToWant) },
        kind = rememberSaveable(formKey) { mutableStateOf(initial.kind) },
        status = rememberSaveable(formKey) { mutableStateOf(initial.status) },
        title = rememberSaveable(formKey) { mutableStateOf(initial.title) },
        creators = rememberSaveable(formKey) { mutableStateOf(initial.creators) },
        yearText = rememberSaveable(formKey) { mutableStateOf(initial.yearText) },
        notes = rememberSaveable(formKey) { mutableStateOf(initial.notes) },
        attachUrl = rememberSaveable(formKey) { mutableStateOf(initial.attachUrl) },
        urlText = rememberSaveable(formKey) { mutableStateOf(initial.urlText) },
        hasUserEditedUrlChoice = rememberSaveable(formKey) { mutableStateOf(false) },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ShareCatalogQueueSheet(
    draft: ShareCatalogDraft,
    isBusy: Boolean,
    errorMessage: String?,
    onClearError: () -> Unit,
    onDismiss: () -> Unit,
    onSubmit: (ShareCatalogSubmission) -> Unit,
) {
    val form = rememberShareCatalogFormState(draft)
    val guardKey = remember(draft) { shareCatalogDraftKey(draft) }
    RocheFormModalBottomSheet(
        hasUnsavedChanges = form.hasUnsavedChanges(),
        guardKey = guardKey,
        dismissEnabled = !isBusy,
        onDismiss = onDismiss,
    ) { guard ->
        ShareCatalogSheetBody(
            draft = draft,
            form = form,
            isBusy = isBusy,
            errorMessage = errorMessage,
            onClearError = onClearError,
            onDismiss = guard.requestDismiss,
            onSubmit = onSubmit,
        )
    }
}

@Composable
private fun ShareCatalogSheetBody(
    draft: ShareCatalogDraft,
    form: ShareCatalogFormState,
    isBusy: Boolean,
    errorMessage: String?,
    onClearError: () -> Unit,
    onDismiss: () -> Unit,
    onSubmit: (ShareCatalogSubmission) -> Unit,
) {
    val selectedKind = form.kind.value
    val submitIfReady = {
        if (!isBusy && form.title.value.isNotBlank()) {
            onSubmit(form.toSubmission())
        }
    }
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 10.dp)
                .testTag("share_catalog_sheet"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ShareCatalogHeaderAndSelectors(draft, form, selectedKind, isBusy, onClearError)
        ShareCatalogMetadataFields(
            selectedKind = selectedKind,
            form = form,
            enabled = !isBusy,
            hasNextField = draft.sharedUrl != null && form.attachUrl.value || !form.addToWant.value,
            hasYearError = errorMessage?.contains("Year", ignoreCase = true) == true,
            onClearError = onClearError,
            onDone = submitIfReady,
        )
        ShareCatalogOptionalFields(
            draft = draft,
            form = form,
            selectedKind = selectedKind,
            isBusy = isBusy,
            hasUrlError = errorMessage?.contains("URL", ignoreCase = true) == true,
            onClearError = onClearError,
            onDone = submitIfReady,
        )
        ShareCatalogErrorText(errorMessage)
        ShareCatalogFooter(
            addToWant = form.addToWant.value,
            isBusy = isBusy,
            canSubmit = form.title.value.isNotBlank(),
            onDismiss = onDismiss,
            onSubmit = submitIfReady,
        )
        Spacer(modifier = Modifier.height(14.dp))
    }
}

@Composable
private fun ShareCatalogErrorText(errorMessage: String?) {
    if (errorMessage == null) return
    val colors = LocalRocheColors.current
    Text(
        text = errorMessage,
        color = colors.accentIndianRed,
        fontSize = 12.sp,
        modifier =
            Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                .testTag("share_catalog_error_text"),
    )
}

@Composable
private fun ShareCatalogHeaderAndSelectors(
    draft: ShareCatalogDraft,
    form: ShareCatalogFormState,
    selectedKind: EntryKind,
    isBusy: Boolean,
    onClearError: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val headingText = if (form.addToWant.value) "Add to $WANT_TO_READ_TITLE" else "Log to Diary"
    Text(
        text = headingText,
        color = colors.textPrimary,
        fontFamily = currentHeadlineFontFamily(),
        fontSize = 20.sp,
        fontWeight = FontWeight.Normal,
        modifier = Modifier.semantics { heading() },
    )
    ShareCatalogModeRow(
        addToWant = form.addToWant.value,
        enabled = !isBusy,
        onSelectWant = { want ->
            form.addToWant.value = want
            onClearError()
        },
    )
    ShareCatalogKindStrip(
        initialKind = draft.initialKind,
        selected = selectedKind,
        enabled = !isBusy,
        onSelect = { nextKind ->
            form.kind.value = nextKind
            if (!form.hasUserEditedUrlChoice.value) {
                form.attachUrl.value =
                    shouldAttachCatalogShareUrlByDefault(nextKind, draft.urlAnalysis)
            }
            onClearError()
        },
    )
    if (!form.addToWant.value) {
        ConsumptionStatusSegmentedRow(
            selected = form.status.value,
            enabled = !isBusy,
            onSelect = { status ->
                form.status.value = status
                onClearError()
            },
            testTagPrefix = "share_catalog_status_",
        )
    }
}

@Composable
private fun ShareCatalogOptionalFields(
    draft: ShareCatalogDraft,
    form: ShareCatalogFormState,
    selectedKind: EntryKind,
    isBusy: Boolean,
    hasUrlError: Boolean,
    onClearError: () -> Unit,
    onDone: () -> Unit,
) {
    if (draft.sharedUrl != null) {
        ShareCatalogUrlSection(
            selectedKind = selectedKind,
            analysis = draft.urlAnalysis,
            attachUrl = form.attachUrl.value,
            urlText = form.urlText.value,
            enabled = !isBusy,
            isError = hasUrlError,
            hasNotesField = !form.addToWant.value,
            onToggleAttach = { checked ->
                form.hasUserEditedUrlChoice.value = true
                form.attachUrl.value = checked
                onClearError()
            },
            onUrlChange = { nextUrl ->
                form.hasUserEditedUrlChoice.value = true
                form.urlText.value = nextUrl
                onClearError()
            },
            onDone = onDone,
        )
    }
    if (!form.addToWant.value) {
        RocheOutlinedTextField(
            value = form.notes.value,
            onValueChange = {
                form.notes.value = it
                onClearError()
            },
            enabled = !isBusy,
            label = { Text("Notes (optional)") },
            minLines = 2,
            maxLines = 4,
            modifier = Modifier.fillMaxWidth().testTag("share_catalog_notes_input"),
        )
    }
}

@Composable
private fun ShareCatalogModeRow(
    addToWant: Boolean,
    enabled: Boolean,
    onSelectWant: (Boolean) -> Unit,
) {
    RocheSegmentedTrack(modifier = Modifier.fillMaxWidth()) {
        RocheSegmentedOption(
            label = "Queue",
            selected = addToWant,
            enabled = enabled,
            onClick = { onSelectWant(true) },
            fontSize = 13.sp,
            modifier = Modifier.weight(1f).testTag("share_catalog_mode_queue"),
        )
        RocheSegmentedOption(
            label = "Log Diary",
            selected = !addToWant,
            enabled = enabled,
            onClick = { onSelectWant(false) },
            fontSize = 13.sp,
            modifier = Modifier.weight(1f).testTag("share_catalog_mode_log"),
        )
    }
}

@Composable
private fun ShareCatalogKindStrip(
    initialKind: EntryKind,
    selected: EntryKind,
    enabled: Boolean,
    onSelect: (EntryKind) -> Unit,
) {
    val colors = LocalRocheColors.current
    val kinds = remember { EntryKind.shareCatalogKinds }
    val listState = rememberLazyListState()
    LaunchedEffect(initialKind) {
        val idx = kinds.indexOf(selected)
        if (idx > 0) {
            listState.scrollToItem(idx)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = "MEDIA TYPE",
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            letterSpacing = 0.8.sp,
        )
        LazyRow(
            state = listState,
            modifier =
                Modifier.fillMaxWidth().selectableGroup().testTag("share_catalog_kind_strip"),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(kinds, key = { it.wireValue }) { kind ->
                FilterChipPill(
                    label = kind.displayLabel,
                    selected = kind == selected,
                    enabled = enabled,
                    role = Role.RadioButton,
                    onClick = { onSelect(kind) },
                    modifier = Modifier.testTag("share_catalog_kind_${kind.wireValue}"),
                )
            }
        }
    }
}

@Composable
private fun ShareCatalogMetadataFields(
    selectedKind: EntryKind,
    form: ShareCatalogFormState,
    enabled: Boolean,
    hasNextField: Boolean,
    hasYearError: Boolean,
    onClearError: () -> Unit,
    onDone: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        RocheOutlinedTextField(
            value = form.title.value,
            onValueChange = {
                form.title.value = it
                onClearError()
            },
            enabled = enabled,
            label = { Text("Title") },
            trailingIcon =
                if (form.title.value.isNotEmpty() && enabled) {
                    {
                        ClearFieldIconButton(
                            contentDescription = "Clear title",
                            testTag = "share_catalog_clear_title_btn",
                            onClick = {
                                form.title.value = ""
                                onClearError()
                            },
                        )
                    }
                } else {
                    null
                },
            keyboardOptions =
                KeyboardOptions(
                    capitalization = KeyboardCapitalization.Sentences,
                    imeAction = ImeAction.Next,
                ),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("share_catalog_title_input"),
        )
        ShareCatalogCreatorAndYearRow(
            selectedKind = selectedKind,
            form = form,
            enabled = enabled,
            hasNextField = hasNextField,
            hasYearError = hasYearError,
            onClearError = onClearError,
            onDone = onDone,
        )
    }
}

@Composable
private fun ShareCatalogCreatorAndYearRow(
    selectedKind: EntryKind,
    form: ShareCatalogFormState,
    enabled: Boolean,
    hasNextField: Boolean,
    hasYearError: Boolean,
    onClearError: () -> Unit,
    onDone: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RocheOutlinedTextField(
            value = form.creators.value,
            onValueChange = {
                form.creators.value = it
                onClearError()
            },
            enabled = enabled,
            label = { Text(creatorFieldLabelForKind(selectedKind)) },
            keyboardOptions =
                KeyboardOptions(
                    capitalization = KeyboardCapitalization.Words,
                    imeAction = ImeAction.Next,
                ),
            singleLine = true,
            modifier = Modifier.weight(CREATOR_WEIGHT).testTag("share_catalog_creator_input"),
        )
        RocheOutlinedTextField(
            value = form.yearText.value,
            onValueChange = {
                form.yearText.value = it.filter(Char::isDigit).take(SHARE_YEAR_MAX_DIGITS)
                onClearError()
            },
            enabled = enabled,
            label = { Text("Year") },
            placeholder = { Text("YYYY") },
            isError = hasYearError,
            singleLine = true,
            inputTransformation = digitsOnlyInputTransformation(SHARE_YEAR_MAX_DIGITS),
            keyboardOptions =
                KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = if (hasNextField) ImeAction.Next else ImeAction.Done,
                ),
            onKeyboardAction = if (hasNextField) null else onDone,
            modifier = Modifier.weight(YEAR_WEIGHT).testTag("share_catalog_year_input"),
        )
    }
}

private data class ShareCatalogUrlLabels(
    val toggleTitle: String,
    val toggleSubtitle: String,
)

private fun resolveShareCatalogUrlLabels(
    selectedKind: EntryKind,
    activeAnalysis: ShareCatalogUrlAnalysis?,
    attachUrl: Boolean,
    urlText: String,
): ShareCatalogUrlLabels {
    val isWikiCatalogLink =
        activeAnalysis?.isEnglishWikipedia == true && !selectedKind.isReaderOpenable
    val sourceLabel = activeAnalysis?.sourceLabel?.takeIf { it.isNotBlank() } ?: "shared link"
    val defaultAttached = shouldAttachCatalogShareUrlByDefault(selectedKind, activeAnalysis)
    val toggleTitle = if (isWikiCatalogLink) "Attach Wikipedia link" else "Attach source URL"
    val toggleSubtitle =
        when {
            attachUrl && urlText.isBlank() -> "Enter a URL to attach"
            attachUrl && isWikiCatalogLink -> "Saved as Wikipedia link on this entry"
            attachUrl -> "Saved on entry · $sourceLabel"
            !defaultAttached -> "Off by default for $sourceLabel"
            else -> "Link won't be attached"
        }
    return ShareCatalogUrlLabels(toggleTitle = toggleTitle, toggleSubtitle = toggleSubtitle)
}

private fun resolveLiveUrlAnalysis(
    urlText: String,
    initialAnalysis: ShareCatalogUrlAnalysis?,
    attachUrl: Boolean,
): ShareCatalogUrlAnalysis? {
    val trimmed = urlText.trim()
    return when {
        trimmed.isEmpty() -> if (attachUrl) null else initialAnalysis
        normalizeCatalogShareUrlInput(trimmed) == initialAnalysis?.normalizedUrl -> initialAnalysis
        else -> analyzeCatalogShareUrl(trimmed)
    }
}

@Composable
private fun ShareCatalogUrlSection(
    selectedKind: EntryKind,
    analysis: ShareCatalogUrlAnalysis?,
    attachUrl: Boolean,
    urlText: String,
    enabled: Boolean,
    isError: Boolean,
    hasNotesField: Boolean,
    onToggleAttach: (Boolean) -> Unit,
    onUrlChange: (String) -> Unit,
    onDone: () -> Unit,
) {
    val activeAnalysis =
        remember(urlText, analysis, attachUrl) {
            resolveLiveUrlAnalysis(urlText, analysis, attachUrl)
        }
    val labels = resolveShareCatalogUrlLabels(selectedKind, activeAnalysis, attachUrl, urlText)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingToggleRow(
            title = labels.toggleTitle,
            subtitle = labels.toggleSubtitle,
            checked = attachUrl,
            onCheckedChange = onToggleAttach,
            enabled = enabled,
            modifier = Modifier.testTag("share_catalog_attach_url_toggle"),
        )
        if (attachUrl) {
            ShareCatalogUrlTextField(
                urlText = urlText,
                enabled = enabled,
                isError = isError,
                hasNotesField = hasNotesField,
                onUrlChange = onUrlChange,
                onDone = onDone,
            )
        }
    }
}

@Composable
private fun ShareCatalogUrlTextField(
    urlText: String,
    enabled: Boolean,
    isError: Boolean,
    hasNotesField: Boolean,
    onUrlChange: (String) -> Unit,
    onDone: () -> Unit,
) {
    RocheOutlinedTextField(
        value = urlText,
        onValueChange = onUrlChange,
        enabled = enabled,
        isError = isError,
        label = { Text("Source URL") },
        placeholder = { Text("https://…") },
        trailingIcon =
            if (urlText.isNotEmpty() && enabled) {
                {
                    ClearFieldIconButton(
                        contentDescription = "Clear source URL",
                        testTag = "share_catalog_clear_url_btn",
                        onClick = { onUrlChange("") },
                    )
                }
            } else {
                null
            },
        singleLine = true,
        keyboardOptions =
            KeyboardOptions(
                keyboardType = KeyboardType.Uri,
                autoCorrectEnabled = false,
                imeAction = if (hasNotesField) ImeAction.Next else ImeAction.Done,
            ),
        onKeyboardAction = if (hasNotesField) null else onDone,
        modifier = Modifier.fillMaxWidth().testTag("share_catalog_url_input"),
    )
}

@Composable
private fun ClearFieldIconButton(
    contentDescription: String,
    testTag: String,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    RocheIconActionButton(
        contentDescription = contentDescription,
        outlined = false,
        onClick = onClick,
        modifier = Modifier.testTag(testTag),
    ) {
        Text(
            text = "✕",
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp,
        )
    }
}

@Composable
private fun ShareCatalogFooter(
    addToWant: Boolean,
    isBusy: Boolean,
    canSubmit: Boolean,
    onDismiss: () -> Unit,
    onSubmit: () -> Unit,
) {
    val confirmLabel =
        when {
            isBusy -> "Saving…"
            addToWant -> "Add to Queue"
            else -> "Save Log"
        }
    SheetActionFooter(
        confirmLabel = confirmLabel,
        cancelEnabled = !isBusy,
        confirmEnabled = !isBusy && canSubmit,
        cancelTestTag = "share_catalog_cancel_btn",
        confirmTestTag = "share_catalog_submit_btn",
        onCancel = onDismiss,
        onConfirm = onSubmit,
    )
}
