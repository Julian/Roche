package com.grayvines.roche.ui.catalog

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.deriveCollectionIdentity
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.components.BackArrowIcon
import com.grayvines.roche.ui.components.CatalogCoverThumbnail
import com.grayvines.roche.ui.components.DeArrowUiResult
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheMetaPill
import com.grayvines.roche.ui.components.RocheOutlinedTextField
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.TrackUnsavedChanges
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

private val RESERVED_LIST_SLUGS = setOf("starred", "up_next", "up-next")

internal fun validateNewListTargetTitle(
    rawTitle: String,
    isMove: Boolean,
    sourceCollectionId: String?,
    memberCollectionIds: Set<String>,
    allLists: List<CatalogListSummary>,
): String? {
    val trimmed = rawTitle.trim()
    if (trimmed.isEmpty()) return null
    val derived =
        deriveCollectionIdentity(trimmed, CollectionRole.LIST.wireValue)
            ?: return "Include at least one letter or number."
    if (derived.slug in RESERVED_LIST_SLUGS) {
        return "\"$trimmed\" is a reserved list name."
    }
    val existing = allLists.firstOrNull { list ->
        list.slug.equals(derived.slug, ignoreCase = true) ||
            list.collectionId == derived.collectionId
    }
    return existing?.let { match ->
        validateExistingListCollision(
            trimmed,
            match,
            isMove,
            sourceCollectionId,
            memberCollectionIds,
        )
    }
}

private fun validateExistingListCollision(
    trimmed: String,
    existing: CatalogListSummary,
    isMove: Boolean,
    sourceCollectionId: String?,
    memberCollectionIds: Set<String>,
): String? =
    when {
        existing.isDynamic ||
            existing.role != CollectionRole.LIST ||
            existing.collectionId == STARRED_COLLECTION_ID ||
            existing.collectionId == UP_NEXT_COLLECTION_ID ->
            "\"$trimmed\" is a reserved list name."
        existing.hasGenerator -> "Cannot move or add into a Collection Draw list."
        isMove && existing.collectionId == sourceCollectionId -> "Entry is already in this list."
        !isMove && existing.collectionId in memberCollectionIds ->
            "Entry is already in \"${existing.title}\"."
        else -> null
    }

@Composable
internal fun CatalogContextListPickerBody(
    mode: CatalogListPickerMode,
    presentation: CatalogEntryContextState,
    allLists: List<CatalogListSummary>,
    onBack: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val entry = presentation.entry
    val sourceId = presentation.sourceCollectionId
    val isMove =
        mode == CatalogListPickerMode.MOVE && sourceId != null && presentation.canModifySourceList
    val destinationLists = if (isMove) presentation.moveTargetLists else presentation.addTargetLists
    val emptyNote =
        if (isMove) {
            "No other custom lists yet — create one below."
        } else {
            "No additional custom lists — create one below."
        }

    val deArrow = rememberDeArrowUi(entry.url, entry.title, entry.thumbnailUrl)
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .testTag("catalog_entry_list_picker_sheet"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CatalogListPickerHeader(
            headingLabel = if (isMove) "Move to List" else "Add to List",
            entryKind = entry.kind,
            deArrow = deArrow,
            onBack = onBack,
        )
        CatalogPickerListsCard(
            lists = destinationLists,
            memberCollectionIds = presentation.memberCollectionIds,
            emptyNote = emptyNote,
            onSelectList = { dest ->
                onAction(buildListPickAction(isMove, sourceId, dest.collectionId, entry.id))
            },
        )
        CatalogContextNewListCreator(
            draftKey = "${entry.id}_${mode.name}",
            submitLabel = if (isMove) "Move" else "Add",
            isMove = isMove,
            sourceCollectionId = sourceId,
            memberCollectionIds = presentation.memberCollectionIds,
            allLists = allLists,
            onSubmit = { title ->
                onAction(
                    MainAction.CreateCustomListWithEntry(
                        title = title,
                        entryId = entry.id,
                        moveFromCollectionId = sourceId.takeIf { isMove },
                    )
                )
            },
        )
        Spacer(modifier = Modifier.height(16.dp))
    }
}

private fun buildListPickAction(
    isMove: Boolean,
    sourceId: String?,
    targetId: String,
    entryId: String,
): MainAction =
    if (isMove && sourceId != null) {
        MainAction.MoveCatalogEntryToList(sourceId, targetId, entryId)
    } else {
        MainAction.AddCatalogEntryToList(targetId, entryId)
    }

@Composable
private fun CatalogListPickerHeader(
    headingLabel: String,
    entryKind: EntryKind,
    deArrow: DeArrowUiResult,
    onBack: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RocheIconActionButton(
            contentDescription = "Back",
            outlined = false,
            onClick = onBack,
            modifier = Modifier.offset(x = (-12).dp).testTag("catalog_ctx_picker_back_btn"),
        ) {
            BackArrowIcon(tint = colors.textSecondary, size = 18.dp)
        }
        CatalogCoverThumbnail(
            thumbnailUrl = deArrow.primaryThumbnailUrl,
            fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
            preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
            kind = entryKind,
            size = 40.dp,
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = headingLabel,
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 18.sp,
                fontWeight = FontWeight.Normal,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text =
                    remember(deArrow.displayTitle) {
                        formatInlineMathAnnotated(deArrow.displayTitle)
                    },
                color = colors.textMuted,
                fontSize = 12.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun CatalogPickerListsCard(
    lists: List<CatalogListSummary>,
    memberCollectionIds: Set<String>,
    emptyNote: String,
    onSelectList: (CatalogListSummary) -> Unit,
) {
    val colors = LocalRocheColors.current
    RocheSurfaceCard {
        if (lists.isEmpty()) {
            Text(
                text = emptyNote,
                color = colors.textMuted,
                fontSize = 12.5.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            )
        } else {
            lists.forEachIndexed { idx, list ->
                if (idx > 0) {
                    HorizontalDivider(color = colors.border, thickness = 1.dp)
                }
                CatalogPickerListRow(
                    list = list,
                    alreadyInList = list.collectionId in memberCollectionIds,
                    onClick = { onSelectList(list) },
                )
            }
        }
    }
}

@Composable
private fun CatalogPickerListRow(
    list: CatalogListSummary,
    alreadyInList: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val countLabel = if (list.entryCount == 1) "1 item" else "${list.entryCount} items"
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(onClick = onClick)
                .semantics { role = Role.Button }
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .testTag("catalog_ctx_pick_list_${list.collectionId}"),
    ) {
        Text(
            text = remember(list.title) { stripInlineMathDelimiters(list.title) },
            color = colors.textPrimary,
            fontSize = 14.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (alreadyInList) {
            RocheMetaPill(
                text = "In list",
                textColor = colors.textSecondary,
                backgroundColor = colors.surfaceElevated,
                borderColor = colors.border,
            )
        }
        Text(
            text = formatIntegerCount(list.entryCount),
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            modifier = Modifier.semantics { contentDescription = countLabel },
        )
    }
}

@Composable
private fun CatalogContextNewListCreator(
    draftKey: String,
    submitLabel: String,
    isMove: Boolean,
    sourceCollectionId: String?,
    memberCollectionIds: Set<String>,
    allLists: List<CatalogListSummary>,
    onSubmit: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    var listTitle by rememberSaveable(draftKey) { mutableStateOf("") }
    val trimmed = listTitle.trim()
    TrackUnsavedChanges(key = "new_list_$draftKey", isDirty = trimmed.isNotEmpty())
    val validationError =
        remember(trimmed, isMove, sourceCollectionId, memberCollectionIds, allLists) {
            validateNewListTargetTitle(
                rawTitle = trimmed,
                isMove = isMove,
                sourceCollectionId = sourceCollectionId,
                memberCollectionIds = memberCollectionIds,
                allLists = allLists,
            )
        }
    val canSubmit = trimmed.isNotEmpty() && validationError == null
    val submit: () -> Unit = {
        if (canSubmit) {
            onSubmit(trimmed)
            listTitle = ""
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "OR CREATE NEW LIST",
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            letterSpacing = 0.6.sp,
        )
        CatalogNewListInputRow(
            listTitle = listTitle,
            validationError = validationError,
            submitLabel = submitLabel,
            canSubmit = canSubmit,
            onValueChange = { listTitle = it },
            onSubmit = submit,
        )
    }
}

@Composable
private fun CatalogNewListInputRow(
    listTitle: String,
    validationError: String?,
    submitLabel: String,
    canSubmit: Boolean,
    onValueChange: (String) -> Unit,
    onSubmit: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RocheOutlinedTextField(
            value = listTitle,
            onValueChange = onValueChange,
            placeholder = { Text("New list name…", fontSize = 12.5.sp) },
            isError = validationError != null,
            supportingText =
                validationError?.let { msg ->
                    {
                        Text(
                            text = msg,
                            color = colors.accentIndianRed,
                            fontSize = 11.5.sp,
                            modifier = Modifier.testTag("catalog_ctx_new_list_error"),
                        )
                    }
                },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            onKeyboardAction = onSubmit,
            modifier = Modifier.weight(1f).testTag("catalog_ctx_new_list_input"),
        )
        HeaderActionButton(
            label = submitLabel,
            style = RocheButtonStyle.PRIMARY,
            enabled = canSubmit,
            onClick = onSubmit,
            modifier = Modifier.testTag("catalog_ctx_new_list_submit_btn"),
        )
    }
}
