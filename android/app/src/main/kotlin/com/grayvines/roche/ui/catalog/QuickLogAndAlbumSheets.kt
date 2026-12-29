package com.grayvines.roche.ui.catalog

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.CollectionGeneratorState
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.components.CatalogCoverThumbnail
import com.grayvines.roche.ui.components.RocheDropdownMenu
import com.grayvines.roche.ui.components.RocheDropdownValuePill
import com.grayvines.roche.ui.components.RocheFormModalBottomSheet
import com.grayvines.roche.ui.components.RocheOutlinedTextField
import com.grayvines.roche.ui.components.RocheSegmentedOption
import com.grayvines.roche.ui.components.RocheSegmentedTrack
import com.grayvines.roche.ui.components.RocheSelectMenuItem
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.SettingToggleRow
import com.grayvines.roche.ui.components.SheetActionFooter
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.shell.DrawNoteDialogMode
import com.grayvines.roche.ui.shell.DrawNoteDialogState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CollectionDrawNoteModalSheet(
    dialog: DrawNoteDialogState,
    generator: CollectionGeneratorState?,
    onAction: (MainAction) -> Unit,
) {
    val draw = generator?.currentDraw
    var notes by
        rememberSaveable(dialog.collectionId, draw?.entryId, dialog.mode) { mutableStateOf("") }
    val isAbandon = dialog.mode == DrawNoteDialogMode.ABANDON

    RocheFormModalBottomSheet(
        hasUnsavedChanges = notes.trim().isNotEmpty(),
        guardKey = "${dialog.collectionId}_${draw?.entryId}_${dialog.mode}",
        onDismiss = { onAction(MainAction.CloseDrawNoteDialog) },
    ) { guard ->
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 10.dp)
                    .testTag("draw_note_modal_sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            DrawNoteSheetHeader(generator = generator, isAbandon = isAbandon)
            RocheOutlinedTextField(
                value = notes,
                onValueChange = { notes = it },
                label = { Text("Diary notes (optional)") },
                placeholder = { Text("Standout moments, impressions…") },
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth().testTag("draw_notes_input"),
            )
            DrawNoteSheetFooter(
                collectionId = dialog.collectionId,
                isAbandon = isAbandon,
                notes = notes,
                canConfirm = draw != null,
                onCancel = guard.requestDismiss,
                onAction = onAction,
            )
            Spacer(modifier = Modifier.height(14.dp))
        }
    }
}

@Composable
private fun DrawNoteSheetHeader(
    generator: CollectionGeneratorState?,
    isAbandon: Boolean,
) {
    val colors = LocalRocheColors.current
    val draw = generator?.currentDraw
    val listTitle = generator?.collectionTitle ?: "List"
    Text(
        text = if (isAbandon) "Skip Draw" else "Finish & Rank",
        color = colors.textPrimary,
        fontFamily = currentHeadlineFontFamily(),
        fontSize = 20.sp,
        fontWeight = FontWeight.Normal,
        modifier = Modifier.semantics { heading() },
    )
    if (draw != null) {
        val deArrow = rememberDeArrowUi(draw.url, draw.title, draw.imageUrl ?: draw.thumbnailUrl)
        val subtitle =
            if (draw.creator.isNotBlank()) {
                "${deArrow.displayTitle} — ${draw.creator}"
            } else {
                deArrow.displayTitle
            }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CatalogCoverThumbnail(
                thumbnailUrl = deArrow.primaryThumbnailUrl,
                fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
                preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
                kind = draw.kind,
                size = 44.dp,
            )
            Text(
                text = subtitle,
                color = colors.textSecondary,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f),
            )
        }
    }
    Text(
        text =
            if (isAbandon) {
                "Records this entry as skipped in your Diary and draws your next item from $listTitle."
            } else {
                "Logs this entry as finished, settles its ranking, and draws your next item from $listTitle."
            },
        color = colors.textMuted,
        fontSize = 12.sp,
        lineHeight = 17.sp,
    )
}

@Composable
private fun DrawNoteSheetFooter(
    collectionId: String,
    isAbandon: Boolean,
    notes: String,
    canConfirm: Boolean,
    onCancel: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    SheetActionFooter(
        confirmLabel = if (isAbandon) "Skip & Draw Next" else "Finish & Rank",
        confirmEnabled = canConfirm,
        confirmTestTag = "draw_confirm_action_btn",
        onCancel = onCancel,
        onConfirm = {
            val action =
                if (isAbandon) {
                    MainAction.ConfirmAbandonDraw(collectionId, notes)
                } else {
                    MainAction.ConfirmFinishDraw(collectionId, notes)
                }
            onAction(action)
        },
    )
}

internal data class QuickLogDirtySnapshot(
    val title: String,
    val creators: String,
    val yearText: String,
    val notes: String,
    val addToWant: Boolean = false,
    val addToListOnly: Boolean = false,
    val kind: EntryKind = EntryKind.ALBUM,
    val status: ConsumptionStatus = ConsumptionStatus.CONSUMED,
    val rankAfterLog: Boolean = true,
)

internal fun hasQuickLogUnsavedChanges(
    current: QuickLogDirtySnapshot,
    initial: QuickLogDirtySnapshot,
): Boolean {
    val notesVisible = !current.addToWant && !current.addToListOnly
    val textEdited =
        current.title.trim() != initial.title.trim() ||
            current.creators.trim() != initial.creators.trim() ||
            current.yearText.trim() != initial.yearText.trim() ||
            notesVisible && current.notes.trim().isNotEmpty()
    if (textEdited) return true
    if (current.title.trim().isEmpty()) return false
    val optionsEdited =
        current.addToWant != initial.addToWant ||
            current.addToListOnly != initial.addToListOnly ||
            current.kind != initial.kind ||
            notesVisible &&
                (current.status != initial.status || current.rankAfterLog != initial.rankAfterLog)
    return optionsEdited
}

private class QuickLogFormState(
    val initial: QuickLogDirtySnapshot,
    val addToListOnly: MutableState<Boolean>,
    val addToWant: MutableState<Boolean>,
    val kind: MutableState<EntryKind>,
    val status: MutableState<ConsumptionStatus>,
    val title: MutableState<String>,
    val creators: MutableState<String>,
    val yearText: MutableState<String>,
    val notes: MutableState<String>,
    val rankAfterLog: MutableState<Boolean>,
) {
    fun hasUnsavedChanges(): Boolean =
        hasQuickLogUnsavedChanges(
            current =
                QuickLogDirtySnapshot(
                    title = title.value,
                    creators = creators.value,
                    yearText = yearText.value,
                    notes = notes.value,
                    addToWant = addToWant.value,
                    addToListOnly = addToListOnly.value,
                    kind = kind.value,
                    status = status.value,
                    rankAfterLog = rankAfterLog.value,
                ),
            initial = initial,
        )
}

@Suppress("LongParameterList")
@Composable
private fun rememberQuickLogFormState(
    formKey: Any,
    defaultToWant: Boolean,
    hasTargetList: Boolean,
    prefillKind: EntryKind?,
    prefillTitle: String,
    prefillCreators: String,
    prefillReleaseYear: Int?,
    defaultRankAfterLog: Boolean,
): QuickLogFormState {
    val initial =
        remember(formKey) {
            QuickLogDirtySnapshot(
                title = prefillTitle,
                creators = prefillCreators,
                yearText = prefillReleaseYear?.takeIf { it > 0 }?.toString().orEmpty(),
                notes = "",
                addToWant = defaultToWant,
                addToListOnly = hasTargetList && !defaultToWant,
                kind = prefillKind ?: EntryKind.ALBUM,
                status = ConsumptionStatus.CONSUMED,
                rankAfterLog = defaultRankAfterLog,
            )
        }
    return QuickLogFormState(
        initial = initial,
        addToListOnly = rememberSaveable(formKey) { mutableStateOf(initial.addToListOnly) },
        addToWant = rememberSaveable(formKey) { mutableStateOf(initial.addToWant) },
        kind = rememberSaveable(formKey) { mutableStateOf(initial.kind) },
        status = rememberSaveable(formKey) { mutableStateOf(initial.status) },
        title = rememberSaveable(formKey) { mutableStateOf(initial.title) },
        creators = rememberSaveable(formKey) { mutableStateOf(initial.creators) },
        yearText = rememberSaveable(formKey) { mutableStateOf(initial.yearText) },
        notes = rememberSaveable(formKey) { mutableStateOf(initial.notes) },
        rankAfterLog = rememberSaveable(formKey) { mutableStateOf(initial.rankAfterLog) },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Suppress("LongParameterList")
@Composable
internal fun QuickLogBottomSheet(
    defaultToWant: Boolean,
    targetCollectionId: String? = null,
    targetCollectionTitle: String? = null,
    prefillKind: EntryKind? = null,
    prefillTitle: String = "",
    prefillCreators: String = "",
    prefillReleaseYear: Int? = null,
    existingEntryId: String? = null,
    prefillThumbnailUrl: String? = null,
    prefillAppleMusicId: String? = null,
    prefillReleaseType: String? = null,
    defaultRankAfterLog: Boolean = true,
    onAction: (MainAction) -> Unit,
) {
    val hasTargetList = !targetCollectionId.isNullOrBlank()
    val formKey =
        listOf(
            defaultToWant,
            targetCollectionId,
            existingEntryId,
            prefillKind,
            prefillTitle,
            prefillCreators,
            prefillReleaseYear,
            defaultRankAfterLog,
        )
    val form =
        rememberQuickLogFormState(
            formKey = formKey,
            defaultToWant = defaultToWant,
            hasTargetList = hasTargetList,
            prefillKind = prefillKind,
            prefillTitle = prefillTitle,
            prefillCreators = prefillCreators,
            prefillReleaseYear = prefillReleaseYear,
            defaultRankAfterLog = defaultRankAfterLog,
        )
    RocheFormModalBottomSheet(
        hasUnsavedChanges = form.hasUnsavedChanges(),
        guardKey = formKey,
        onDismiss = { onAction(MainAction.CloseQuickLogSheet) },
    ) { guard ->
        QuickLogSheetBody(
            form = form,
            hasTargetList = hasTargetList,
            targetCollectionId = targetCollectionId,
            targetCollectionTitle = targetCollectionTitle,
            existingEntryId = existingEntryId,
            prefillThumbnailUrl = prefillThumbnailUrl,
            prefillAppleMusicId = prefillAppleMusicId,
            prefillReleaseType = prefillReleaseType,
            onCancel = guard.requestDismiss,
            onAction = onAction,
        )
    }
}

private const val DEFAULT_LIST_LABEL = "List"

private fun formatAddToListLabel(targetCollectionTitle: String?): String =
    "Add to ${targetCollectionTitle ?: DEFAULT_LIST_LABEL}"

@Composable
private fun QuickLogSheetBody(
    form: QuickLogFormState,
    hasTargetList: Boolean,
    targetCollectionId: String?,
    targetCollectionTitle: String?,
    existingEntryId: String?,
    prefillThumbnailUrl: String?,
    prefillAppleMusicId: String?,
    prefillReleaseType: String?,
    onCancel: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val isStreamlinedExistingLog =
        !existingEntryId.isNullOrBlank() &&
            !hasTargetList &&
            !form.addToWant.value &&
            !form.addToListOnly.value
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 10.dp)
                .testTag("quick_log_sheet"),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (isStreamlinedExistingLog) {
            QuickLogExistingEntryHeader(
                kind = form.kind.value,
                title = form.title.value,
                creators = form.creators.value,
                yearText = form.yearText.value,
                thumbnailUrl = prefillThumbnailUrl,
                selectedStatus = form.status.value,
                onSelectStatus = { form.status.value = it },
            )
        } else {
            QuickLogCreateEntryFields(
                form = form,
                hasTargetList = hasTargetList,
                targetCollectionTitle = targetCollectionTitle,
            )
        }
        if (!form.addToWant.value && !form.addToListOnly.value) {
            QuickLogDiaryOptions(
                form.notes.value,
                targetCollectionTitle ?: form.kind.value.systemListTitle,
                form.status.value,
                form.rankAfterLog.value,
                { form.notes.value = it },
            ) {
                form.rankAfterLog.value = it
            }
        }
        QuickLogSubmitFooter(
            form = form,
            targetCollectionId = targetCollectionId,
            targetCollectionTitle = targetCollectionTitle,
            existingEntryId = existingEntryId,
            prefillThumbnailUrl = prefillThumbnailUrl,
            prefillAppleMusicId = prefillAppleMusicId,
            prefillReleaseType = prefillReleaseType,
            onCancel = onCancel,
            onAction = onAction,
        )
        Spacer(modifier = Modifier.height(14.dp))
    }
}

@Composable
private fun QuickLogSubmitFooter(
    form: QuickLogFormState,
    targetCollectionId: String?,
    targetCollectionTitle: String?,
    existingEntryId: String?,
    prefillThumbnailUrl: String?,
    prefillAppleMusicId: String?,
    prefillReleaseType: String?,
    onCancel: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val submitAction =
        buildQuickLogAction(
            kind = form.kind.value,
            title = form.title.value,
            creators = form.creators.value,
            yearText = form.yearText.value,
            status = form.status.value,
            notes = form.notes.value,
            addToWant = form.addToWant.value,
            addToListOnly = form.addToListOnly.value,
            rankAfterLog = form.rankAfterLog.value,
            targetCollectionId = targetCollectionId,
            existingEntryId = existingEntryId,
            prefillThumbnailUrl = prefillThumbnailUrl,
            prefillAppleMusicId = prefillAppleMusicId,
            prefillReleaseType = prefillReleaseType,
        )
    val submitLabel =
        when {
            form.addToListOnly.value -> formatAddToListLabel(targetCollectionTitle)
            form.addToWant.value -> "Add to Queue"
            else -> "Save Log"
        }
    SheetActionFooter(
        confirmLabel = submitLabel,
        confirmEnabled = form.title.value.isNotBlank(),
        confirmTestTag = "quick_log_submit_btn",
        onCancel = onCancel,
        onConfirm = { onAction(submitAction) },
    )
}

internal fun buildQuickLogAction(
    kind: EntryKind,
    title: String,
    creators: String,
    yearText: String,
    status: ConsumptionStatus,
    notes: String,
    addToWant: Boolean,
    addToListOnly: Boolean,
    rankAfterLog: Boolean,
    targetCollectionId: String? = null,
    existingEntryId: String? = null,
    prefillThumbnailUrl: String? = null,
    prefillAppleMusicId: String? = null,
    prefillReleaseType: String? = null,
): MainAction.SubmitQuickLog {
    val appleId = prefillAppleMusicId?.trim()?.takeIf { it.isNotEmpty() && kind == EntryKind.ALBUM }
    val identifiers =
        if (appleId != null) {
            listOf(EntryIdentifierDto(scheme = "apple_music", value = appleId))
        } else {
            emptyList()
        }
    return MainAction.SubmitQuickLog(
        kind = kind,
        title = title,
        creatorsCsv = creators,
        releaseYear = yearText.toIntOrNull(),
        status = status,
        notes = notes,
        addToWant = addToWant,
        rankAfterLog = rankAfterLog && !addToListOnly && status == ConsumptionStatus.CONSUMED,
        targetCollectionId = targetCollectionId,
        addToListOnly = addToListOnly,
        existingEntryId = existingEntryId,
        thumbnailUrl = prefillThumbnailUrl?.trim()?.takeIf { it.isNotEmpty() },
        identifiers = identifiers,
        releaseType =
            prefillReleaseType?.trim()?.takeIf { it.isNotEmpty() && kind == EntryKind.ALBUM },
    )
}

@Composable
private fun QuickLogCreateEntryFields(
    form: QuickLogFormState,
    hasTargetList: Boolean,
    targetCollectionTitle: String?,
) {
    QuickLogSelectorsSection(
        addToListOnly = form.addToListOnly.value,
        addToWant = form.addToWant.value,
        hasTargetList = hasTargetList,
        targetCollectionTitle = targetCollectionTitle,
        selectedKind = form.kind.value,
        selectedStatus = form.status.value,
        onSelectMode = { listOnly, want ->
            form.addToListOnly.value = listOnly
            form.addToWant.value = want
        },
        onSelectKind = { form.kind.value = it },
        onSelectStatus = { form.status.value = it },
    )
    QuickLogMetadataFields(
        selectedKind = form.kind.value,
        title = form.title.value,
        creators = form.creators.value,
        yearText = form.yearText.value,
        onTitleChange = { form.title.value = it },
        onCreatorsChange = { form.creators.value = it },
        onYearChange = { form.yearText.value = it.filter(Char::isDigit).take(MAX_YEAR_DIGITS) },
    )
}

@Suppress("LongParameterList")
@Composable
private fun QuickLogExistingEntryHeader(
    kind: EntryKind,
    title: String,
    creators: String,
    yearText: String,
    thumbnailUrl: String?,
    selectedStatus: ConsumptionStatus,
    onSelectStatus: (ConsumptionStatus) -> Unit,
) {
    val colors = LocalRocheColors.current
    val formattedTitle = remember(title) { formatInlineMathAnnotated(title.trim()) }
    val subtitle =
        remember(creators, yearText) {
            listOf(stripInlineMathDelimiters(creators).trim(), yearText.trim())
                .filter { it.isNotEmpty() }
                .joinToString(" · ")
        }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = "Log to Diary",
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 20.sp,
            fontWeight = FontWeight.Normal,
            modifier = Modifier.semantics { heading() },
        )
        if (formattedTitle.isNotEmpty()) {
            QuickLogExistingEntryPreviewCard(
                kind = kind,
                formattedTitle = formattedTitle,
                subtitle = subtitle,
                thumbnailUrl = thumbnailUrl,
            )
        }
        ConsumptionStatusSegmentedRow(
            selected = selectedStatus,
            onSelect = onSelectStatus,
            testTagPrefix = "quick_log_status_",
        )
    }
}

@Composable
private fun QuickLogExistingEntryPreviewCard(
    kind: EntryKind,
    formattedTitle: androidx.compose.ui.text.AnnotatedString,
    subtitle: String,
    thumbnailUrl: String?,
) {
    val colors = LocalRocheColors.current
    RocheSurfaceCard {
        Row(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CatalogCoverThumbnail(thumbnailUrl = thumbnailUrl, kind = kind, size = 40.dp)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = formattedTitle,
                    color = colors.textPrimary,
                    fontFamily = currentHeadlineFontFamily(),
                    fontSize = 15.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotEmpty()) {
                    Text(
                        text = subtitle,
                        color = colors.textMuted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun QuickLogSelectorsSection(
    addToListOnly: Boolean,
    addToWant: Boolean,
    hasTargetList: Boolean,
    targetCollectionTitle: String?,
    selectedKind: EntryKind,
    selectedStatus: ConsumptionStatus,
    onSelectMode: (listOnly: Boolean, want: Boolean) -> Unit,
    onSelectKind: (EntryKind) -> Unit,
    onSelectStatus: (ConsumptionStatus) -> Unit,
) {
    val colors = LocalRocheColors.current
    val loggableKinds = remember { EntryKind.quickLogKinds }
    val heading =
        when {
            addToListOnly -> formatAddToListLabel(targetCollectionTitle)
            addToWant && !targetCollectionTitle.isNullOrBlank() ->
                "Queue & Add to $targetCollectionTitle"
            addToWant -> "Add to Queue"
            !targetCollectionTitle.isNullOrBlank() -> "Log & Add to $targetCollectionTitle"
            else -> "Log to Diary"
        }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = heading,
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 20.sp,
            fontWeight = FontWeight.Normal,
            modifier = Modifier.semantics { heading() },
        )
        QuickLogModeChipsRow(
            hasTargetList = hasTargetList,
            addToListOnly = addToListOnly,
            addToWant = addToWant,
            onSelectMode = onSelectMode,
        )
        QuickLogKindSelectorRow(
            loggableKinds = loggableKinds,
            selectedKind = selectedKind,
            onSelectKind = onSelectKind,
        )
        if (!addToWant && !addToListOnly) {
            ConsumptionStatusSegmentedRow(
                selected = selectedStatus,
                onSelect = onSelectStatus,
                testTagPrefix = "quick_log_status_",
            )
        }
    }
}

@Composable
internal fun ConsumptionStatusSegmentedRow(
    selected: ConsumptionStatus,
    onSelect: (ConsumptionStatus) -> Unit,
    testTagPrefix: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    RocheSegmentedTrack(modifier = modifier.fillMaxWidth()) {
        ConsumptionStatus.entries.forEach { status ->
            RocheSegmentedOption(
                label = status.displayLabel,
                selected = selected == status,
                enabled = enabled,
                onClick = { onSelect(status) },
                modifier = Modifier.weight(1f).testTag("$testTagPrefix${status.wireValue}"),
            )
        }
    }
}

@Composable
private fun QuickLogKindSelectorRow(
    loggableKinds: List<EntryKind>,
    selectedKind: EntryKind,
    onSelectKind: (EntryKind) -> Unit,
) {
    val colors = LocalRocheColors.current
    val haptic = LocalHapticFeedback.current
    var kindMenuExpanded by rememberSaveable { mutableStateOf(false) }
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(RocheShapes.Control)
                .clickable {
                    haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                    kindMenuExpanded = true
                }
                .semantics {
                    role = Role.DropdownList
                    contentDescription = "Media type: ${selectedKind.displayLabel}"
                    stateDescription = if (kindMenuExpanded) "Expanded" else "Collapsed"
                }
                .padding(horizontal = 4.dp, vertical = 4.dp)
                .testTag("quick_log_kind_dropdown"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "Media Type",
            color = colors.textSecondary,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f).clearAndSetSemantics {},
        )
        Box {
            RocheDropdownValuePill(label = selectedKind.displayLabel, active = true)
            RocheDropdownMenu(
                expanded = kindMenuExpanded,
                onDismissRequest = { kindMenuExpanded = false },
            ) {
                loggableKinds.forEach { kind ->
                    RocheSelectMenuItem(
                        label = kind.displayLabel,
                        selected = selectedKind == kind,
                        onClick = {
                            kindMenuExpanded = false
                            onSelectKind(kind)
                        },
                        modifier = Modifier.testTag("quick_log_kind_${kind.wireValue}"),
                    )
                }
            }
        }
    }
}

@Composable
private fun QuickLogModeChipsRow(
    hasTargetList: Boolean,
    addToListOnly: Boolean,
    addToWant: Boolean,
    onSelectMode: (listOnly: Boolean, want: Boolean) -> Unit,
) {
    RocheSegmentedTrack(modifier = Modifier.fillMaxWidth()) {
        if (hasTargetList) {
            QuickLogModeSegment(
                label = "List Only",
                selected = addToListOnly,
                onClick = { onSelectMode(true, false) },
            )
            QuickLogModeSegment(
                label = "Log & Add",
                selected = !addToListOnly && !addToWant,
                onClick = { onSelectMode(false, false) },
            )
            QuickLogModeSegment(
                label = "Queue & Add",
                selected = !addToListOnly && addToWant,
                onClick = { onSelectMode(false, true) },
            )
        } else {
            QuickLogModeSegment(
                label = "Log Diary",
                selected = !addToWant,
                onClick = { onSelectMode(false, false) },
            )
            QuickLogModeSegment(
                label = "Queue",
                selected = addToWant,
                onClick = { onSelectMode(false, true) },
            )
        }
    }
}

@Composable
private fun RowScope.QuickLogModeSegment(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    RocheSegmentedOption(
        label = label,
        selected = selected,
        onClick = onClick,
        fontSize = 13.sp,
        modifier = Modifier.weight(1f),
    )
}

internal fun creatorFieldLabelForKind(kind: EntryKind): String =
    when (kind) {
        EntryKind.MOVIE -> "Director"
        EntryKind.BOOK -> "Author"
        EntryKind.GAME -> "Developer / Studio"
        EntryKind.ALBUM,
        EntryKind.ARTIST,
        EntryKind.SONG -> "Artist"
        EntryKind.TV -> "Creator / Showrunner"
        EntryKind.PODCAST,
        EntryKind.PODCAST_EPISODE -> "Host / Show"
        else -> "Creator"
    }

@Composable
private fun QuickLogMetadataFields(
    selectedKind: EntryKind,
    title: String,
    creators: String,
    yearText: String,
    onTitleChange: (String) -> Unit,
    onCreatorsChange: (String) -> Unit,
    onYearChange: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        RocheOutlinedTextField(
            value = title,
            onValueChange = onTitleChange,
            label = { Text("Title") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("quick_log_title_input"),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            RocheOutlinedTextField(
                value = creators,
                onValueChange = onCreatorsChange,
                label = { Text(creatorFieldLabelForKind(selectedKind)) },
                singleLine = true,
                modifier = Modifier.weight(CREATOR_FIELD_WEIGHT).testTag("quick_log_creator_input"),
            )
            RocheOutlinedTextField(
                value = yearText,
                onValueChange = onYearChange,
                label = { Text("Year") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(YEAR_FIELD_WEIGHT),
            )
        }
    }
}

@Composable
private fun QuickLogDiaryOptions(
    notes: String,
    rankTargetTitle: String,
    selectedStatus: ConsumptionStatus,
    rankAfterLog: Boolean,
    onNotesChange: (String) -> Unit,
    onRankToggle: (Boolean) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        RocheOutlinedTextField(
            value = notes,
            onValueChange = onNotesChange,
            label = { Text("Notes (optional)") },
            minLines = 2,
            maxLines = 3,
            modifier = Modifier.fillMaxWidth(),
        )
        if (selectedStatus == ConsumptionStatus.CONSUMED) {
            SettingToggleRow(
                title = "Rank immediately after logging",
                subtitle = "Compare against entries in $rankTargetTitle",
                checked = rankAfterLog,
                onCheckedChange = onRankToggle,
            )
        }
    }
}

private const val MAX_YEAR_DIGITS = 4
private const val CREATOR_FIELD_WEIGHT = 1.4f
private const val YEAR_FIELD_WEIGHT = 0.6f
