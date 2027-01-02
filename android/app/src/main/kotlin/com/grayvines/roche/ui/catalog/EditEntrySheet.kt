package com.grayvines.roche.ui.catalog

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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.CATALOG_YEAR_MAX
import com.grayvines.roche.core.CATALOG_YEAR_MIN
import com.grayvines.roche.core.SCHEME_ARXIV
import com.grayvines.roche.core.SCHEME_DOI
import com.grayvines.roche.core.SCHEME_ISBN
import com.grayvines.roche.core.extractArxivIdentifier
import com.grayvines.roche.core.isHttpOrHttpsUrl
import com.grayvines.roche.core.isHttpsUrl
import com.grayvines.roche.core.isLocalDocumentUrl
import com.grayvines.roche.core.normalizeDoi
import com.grayvines.roche.core.normalizeIsbn
import com.grayvines.roche.core.parseCreatorsCsv
import com.grayvines.roche.core.parsePublicationDateStr
import com.grayvines.roche.core.validateCatalogReleaseYear
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.UpdateCatalogEntryInput
import com.grayvines.roche.data.catalog.validateEditableThumbnailUrl
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.components.CatalogCoverThumbnail
import com.grayvines.roche.ui.components.FilterChipPill
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheFormModalBottomSheet
import com.grayvines.roche.ui.components.RocheOutlinedTextField
import com.grayvines.roche.ui.components.SheetActionFooter
import com.grayvines.roche.ui.components.digitsOnlyInputTransformation
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.ModalUiState
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditEntryBottomSheet(
    entryId: String,
    state: ModalUiState,
    onAction: (MainAction) -> Unit,
) {
    val entry = remember(entryId, state) { resolveEditableEntry(entryId, state) } ?: return
    val form = rememberEditEntryFormState(entry)
    RocheFormModalBottomSheet(
        hasUnsavedChanges = form.hasUnsavedChanges(),
        guardKey = entry.id,
        onDismiss = { onAction(MainAction.CloseEditEntrySheet) },
    ) { guard ->
        EditEntrySheetBody(
            form = form,
            onDismiss = guard.requestDismiss,
            onSubmit = { input -> onAction(MainAction.UpdateCatalogEntry(entry.id, input)) },
        )
    }
}

internal data class EditEntryInitialValues(
    val title: String,
    val kindWire: String,
    val creators: String,
    val date: String,
    val year: String,
    val url: String,
    val summary: String,
    val doi: String,
    val arxiv: String,
    val isbn: String,
    val thumbnailUrl: String = "",
)

internal fun hasEditEntryUnsavedChanges(
    initial: EditEntryInitialValues,
    current: EditEntryInitialValues,
): Boolean =
    current.title.trim() != initial.title.trim() ||
        current.kindWire != initial.kindWire ||
        current.creators.trim() != initial.creators.trim() ||
        current.date.trim() != initial.date.trim() ||
        current.year.trim() != initial.year.trim() ||
        current.url.trim() != initial.url.trim() ||
        current.summary.trim() != initial.summary.trim() ||
        current.thumbnailUrl.trim() != initial.thumbnailUrl.trim() ||
        current.doi.trim() != initial.doi.trim() ||
        current.arxiv.trim() != initial.arxiv.trim() ||
        current.isbn.trim() != initial.isbn.trim()

private class EditEntryFormState(
    val initial: MutableState<EditEntryInitialValues>,
    val title: MutableState<String>,
    val kindWire: MutableState<String>,
    val creators: MutableState<String>,
    val date: MutableState<String>,
    val year: MutableState<String>,
    val url: MutableState<String>,
    val thumbnailUrl: MutableState<String>,
    val summary: MutableState<String>,
    val doi: MutableState<String>,
    val arxiv: MutableState<String>,
    val isbn: MutableState<String>,
    val error: MutableState<String?>,
) {
    val initialYear: String
        get() = initial.value.year

    fun hasUnsavedChanges(): Boolean =
        hasEditEntryUnsavedChanges(
            initial = initial.value,
            current =
                EditEntryInitialValues(
                    title = title.value,
                    kindWire = kindWire.value,
                    creators = creators.value,
                    date = date.value,
                    year = year.value,
                    url = url.value,
                    summary = summary.value,
                    doi = doi.value,
                    arxiv = arxiv.value,
                    isbn = isbn.value,
                    thumbnailUrl = thumbnailUrl.value,
                ),
        )

    fun syncCleanValuesFrom(next: EditEntryInitialValues) {
        if (next == initial.value || hasUnsavedChanges()) return
        initial.value = next
        title.value = next.title
        kindWire.value = next.kindWire
        creators.value = next.creators
        date.value = next.date
        year.value = next.year
        url.value = next.url
        thumbnailUrl.value = next.thumbnailUrl
        summary.value = next.summary
        doi.value = next.doi
        arxiv.value = next.arxiv
        isbn.value = next.isbn
    }
}

private val EditEntryInitialSaver =
    listSaver<EditEntryInitialValues, String>(
        save = { v ->
            listOf(
                v.title,
                v.kindWire,
                v.creators,
                v.date,
                v.year,
                v.url,
                v.summary,
                v.doi,
                v.arxiv,
                v.isbn,
                v.thumbnailUrl,
            )
        },
        restore = { s ->
            EditEntryInitialValues(
                title = s[0],
                kindWire = s[1],
                creators = s[2],
                date = s[3],
                year = s[4],
                url = s[5],
                summary = s[6],
                doi = s[7],
                arxiv = s[8],
                isbn = s[9],
                thumbnailUrl = s.getOrElse(THUMBNAIL_SAVER_INDEX) { "" },
            )
        },
    )

private fun CatalogEntryItem.toEditEntryInitialValues(): EditEntryInitialValues =
    EditEntryInitialValues(
        title = title,
        kindWire = kind.wireValue,
        creators = creators.joinToString(", "),
        date = extractIsoDatePrefix(publishedAt),
        year = releaseYear?.toString().orEmpty(),
        url = url.orEmpty(),
        summary = summary.orEmpty(),
        doi = findIdentVal(this, SCHEME_DOI),
        arxiv = findIdentVal(this, SCHEME_ARXIV),
        isbn = findIdentVal(this, SCHEME_ISBN),
        thumbnailUrl = thumbnailUrl.orEmpty(),
    )

@Composable
private fun rememberEditEntryFormState(entry: CatalogEntryItem): EditEntryFormState {
    val latestInitial = remember(entry) { entry.toEditEntryInitialValues() }
    val initial =
        rememberSaveable(entry.id, stateSaver = EditEntryInitialSaver) {
            mutableStateOf(latestInitial)
        }
    val form =
        EditEntryFormState(
            initial = initial,
            title = rememberSaveable(entry.id) { mutableStateOf(initial.value.title) },
            kindWire = rememberSaveable(entry.id) { mutableStateOf(initial.value.kindWire) },
            creators = rememberSaveable(entry.id) { mutableStateOf(initial.value.creators) },
            date = rememberSaveable(entry.id) { mutableStateOf(initial.value.date) },
            year = rememberSaveable(entry.id) { mutableStateOf(initial.value.year) },
            url = rememberSaveable(entry.id) { mutableStateOf(initial.value.url) },
            thumbnailUrl =
                rememberSaveable(entry.id) { mutableStateOf(initial.value.thumbnailUrl) },
            summary = rememberSaveable(entry.id) { mutableStateOf(initial.value.summary) },
            doi = rememberSaveable(entry.id) { mutableStateOf(initial.value.doi) },
            arxiv = rememberSaveable(entry.id) { mutableStateOf(initial.value.arxiv) },
            isbn = rememberSaveable(entry.id) { mutableStateOf(initial.value.isbn) },
            error = rememberSaveable(entry.id) { mutableStateOf<String?>(null) },
        )
    LaunchedEffect(latestInitial) { form.syncCleanValuesFrom(latestInitial) }
    return form
}

@Composable
private fun EditEntrySheetBody(
    form: EditEntryFormState,
    onDismiss: () -> Unit,
    onSubmit: (UpdateCatalogEntryInput) -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .testTag("edit_entry_bottom_sheet"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "Edit Entry Details",
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 19.sp,
            fontWeight = FontWeight.Normal,
            modifier = Modifier.semantics { heading() },
        )
        EditEntryCoreFields(form)
        EditEntryDateAndUrlFields(form)
        EditEntryThumbnailUrlField(form)
        EditEntryIdentifierFields(form)
        form.error.value?.let { message ->
            Text(
                text = message,
                color = colors.accentIndianRed,
                fontSize = 12.sp,
                modifier = Modifier.testTag("edit_entry_error_text"),
            )
        }
        EditEntryActionButtons(
            onDismiss = onDismiss,
            onSave = {
                buildValidatedUpdateInput(form).onSuccess(onSubmit).onFailure { err ->
                    form.error.value = err.message ?: "Invalid input"
                }
            },
        )
        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
private fun EditEntryCoreFields(form: EditEntryFormState) {
    val selectedKind =
        remember(form.kindWire.value) { EntryKind.fromWireValue(form.kindWire.value) }
    val titleLabel = if (selectedKind == EntryKind.ARTIST) "Name" else "Title"
    val showCreators = selectedKind != EntryKind.ARTIST || form.initial.value.creators.isNotBlank()
    RocheOutlinedTextField(
        value = form.title.value,
        onValueChange = {
            form.title.value = it
            form.error.value = null
        },
        label = { Text(titleLabel) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().testTag("edit_entry_title_input"),
    )
    EditEntryKindStrip(
        selected = selectedKind,
        onSelect = { form.kindWire.value = it.wireValue },
    )
    if (showCreators) {
        RocheOutlinedTextField(
            value = form.creators.value,
            onValueChange = {
                form.creators.value = it
                form.error.value = null
            },
            label = { Text(creatorFieldLabelForKind(selectedKind)) },
            placeholder = { Text("Comma-separated names") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("edit_entry_creators_input"),
        )
    }
}

@Composable
private fun EditEntryDateAndUrlFields(form: EditEntryFormState) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RocheOutlinedTextField(
            value = form.date.value,
            onValueChange = {
                form.date.value = it
                form.error.value = null
            },
            label = { Text("Published Date") },
            placeholder = { Text("YYYY-MM-DD") },
            singleLine = true,
            modifier = Modifier.weight(1.3f).testTag("edit_entry_date_input"),
        )
        RocheOutlinedTextField(
            value = form.year.value,
            onValueChange = {
                form.year.value = it.filter(Char::isDigit).take(YEAR_MAX_DIGITS)
                form.error.value = null
            },
            label = { Text("Year") },
            placeholder = { Text("YYYY") },
            singleLine = true,
            inputTransformation = digitsOnlyInputTransformation(YEAR_MAX_DIGITS),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.weight(0.9f).testTag("edit_entry_year_input"),
        )
    }
    EditEntrySourceUrlField(form)
    RocheOutlinedTextField(
        value = form.summary.value,
        onValueChange = {
            form.summary.value = it
            form.error.value = null
        },
        label = { Text("Summary / Abstract") },
        minLines = 2,
        maxLines = 5,
        modifier = Modifier.fillMaxWidth().testTag("edit_entry_summary_input"),
    )
}

@Composable
private fun EditEntrySourceUrlField(form: EditEntryFormState) {
    val isLocalDoc = isLocalDocumentUrl(form.initial.value.url)
    RocheOutlinedTextField(
        value = form.url.value,
        onValueChange = {
            if (!isLocalDoc) {
                form.url.value = it
                form.error.value = null
            }
        },
        label = { Text("Source URL") },
        placeholder =
            if (isLocalDoc) {
                null
            } else {
                { Text("https://…") }
            },
        supportingText =
            if (isLocalDoc) {
                { Text("Local document stored on this device") }
            } else {
                null
            },
        enabled = !isLocalDoc,
        readOnly = isLocalDoc,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        modifier = Modifier.fillMaxWidth().testTag("edit_entry_url_input"),
    )
}

@Composable
private fun EditEntryThumbnailUrlField(form: EditEntryFormState) {
    val colors = LocalRocheColors.current
    val rawThumb = form.thumbnailUrl.value
    val validatedCandidate =
        remember(rawThumb) { runCatching { parseOptionalEditThumbnailUrl(rawThumb) }.getOrNull() }
    val httpsPreview = validatedCandidate?.takeIf(::isHttpsUrl)
    val isCleartextHttp = validatedCandidate != null && httpsPreview == null
    val kind = remember(form.kindWire.value) { EntryKind.fromWireValue(form.kindWire.value) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CatalogCoverThumbnail(
                thumbnailUrl = httpsPreview,
                kind = kind,
                size = 44.dp,
                modifier = Modifier.testTag("edit_entry_thumbnail_preview"),
            )
            RocheOutlinedTextField(
                value = rawThumb,
                onValueChange = {
                    form.thumbnailUrl.value = it.replace("\n", "").replace("\r", "")
                    form.error.value = null
                },
                label = { Text("Thumbnail URL") },
                placeholder = { Text("https://…") },
                singleLine = true,
                keyboardOptions =
                    KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                modifier = Modifier.weight(1f).testTag("edit_entry_thumbnail_input"),
            )
            if (rawThumb.isNotBlank()) {
                HeaderActionButton(
                    label = "Clear",
                    style = RocheButtonStyle.SECONDARY,
                    onClick = {
                        form.thumbnailUrl.value = ""
                        form.error.value = null
                    },
                    modifier = Modifier.testTag("edit_entry_thumbnail_clear_btn"),
                )
            }
        }
        if (isCleartextHttp) {
            Text(
                text =
                    "HTTP cover URL — live preview requires HTTPS (HTTP URLs can still be saved).",
                color = colors.textMuted,
                fontSize = 11.sp,
                modifier = Modifier.testTag("edit_entry_thumbnail_http_note"),
            )
        }
    }
}

@Composable
private fun EditEntryIdentifierFields(form: EditEntryFormState) {
    val selectedKind =
        remember(form.kindWire.value) { EntryKind.fromWireValue(form.kindWire.value) }
    val showDoi = selectedKind in DOI_IDENTIFIER_KINDS || form.initial.value.doi.isNotBlank()
    val showArxiv = selectedKind in ARXIV_IDENTIFIER_KINDS || form.initial.value.arxiv.isNotBlank()
    val showIsbn = selectedKind == EntryKind.BOOK || form.initial.value.isbn.isNotBlank()
    if (!showDoi && !showArxiv && !showIsbn) return
    if (showDoi) {
        RocheOutlinedTextField(
            value = form.doi.value,
            onValueChange = {
                form.doi.value = it
                form.error.value = null
            },
            label = { Text("DOI") },
            placeholder = { Text("10.xxxx/…") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("edit_entry_doi_input"),
        )
    }
    if (showArxiv || showIsbn) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (showArxiv) {
                RocheOutlinedTextField(
                    value = form.arxiv.value,
                    onValueChange = {
                        form.arxiv.value = it
                        form.error.value = null
                    },
                    label = { Text("arXiv ID") },
                    placeholder = { Text("2610.12345") },
                    singleLine = true,
                    modifier = Modifier.weight(1f).testTag("edit_entry_arxiv_input"),
                )
            }
            if (showIsbn) {
                RocheOutlinedTextField(
                    value = form.isbn.value,
                    onValueChange = {
                        form.isbn.value = it
                        form.error.value = null
                    },
                    label = { Text("ISBN") },
                    placeholder = { Text("978…") },
                    singleLine = true,
                    modifier = Modifier.weight(1f).testTag("edit_entry_isbn_input"),
                )
            }
        }
    }
}

@Composable
private fun EditEntryActionButtons(
    onDismiss: () -> Unit,
    onSave: () -> Unit,
) {
    SheetActionFooter(
        confirmLabel = "Save Details",
        cancelTestTag = "edit_entry_cancel_btn",
        confirmTestTag = "edit_entry_save_btn",
        onCancel = onDismiss,
        onConfirm = onSave,
        modifier = Modifier.padding(top = 4.dp),
    )
}

@Composable
private fun EditEntryKindStrip(
    selected: EntryKind,
    onSelect: (EntryKind) -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = "KIND",
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            letterSpacing = 0.8.sp,
        )
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            EntryKind.systemDynamicKinds.forEach { kind ->
                FilterChipPill(
                    label = kind.displayLabel,
                    selected = kind == selected,
                    onClick = { onSelect(kind) },
                    modifier = Modifier.testTag("edit_entry_kind_${kind.wireValue}"),
                )
            }
        }
    }
}

private fun buildValidatedUpdateInput(form: EditEntryFormState): Result<UpdateCatalogEntryInput> =
    runCatching {
        val cleanTitle = form.title.value.trim()
        require(cleanTitle.isNotEmpty()) { "Title cannot be empty" }
        val creators = parseCreatorsCsv(form.creators.value)
        val parsedDate = parseOptionalEditDate(form.date.value)
        val explicitYear = parseOptionalEditYear(form.year.value)
        val parsedYear =
            if (
                parsedDate != null &&
                    parsedDate.publishedAt == null &&
                    form.year.value.trim() == form.initialYear
            ) {
                parsedDate.releaseYear ?: explicitYear
            } else {
                explicitYear ?: parsedDate?.releaseYear
            }
        val isLocalDoc = isLocalDocumentUrl(form.initial.value.url)
        val cleanUrl =
            if (isLocalDoc) {
                form.initial.value.url.trim()
            } else {
                parseOptionalEditUrl(form.url.value)
            }
        val (thumbPatchUrl, clearThumb) =
            resolveEditedThumbnailPatch(form.thumbnailUrl.value, form.initial.value.thumbnailUrl)
        val normDoi = parseOptionalIdent(form.doi.value, ::normalizeDoi, "Invalid DOI format")
        val normArxiv =
            parseOptionalIdent(form.arxiv.value, ::extractArxivIdentifier, "Invalid arXiv ID")
        val normIsbn = parseOptionalIdent(form.isbn.value, ::normalizeIsbn, "Invalid ISBN")
        val cleanSummary = form.summary.value.trim()
        UpdateCatalogEntryInput(
            kind = EntryKind.fromWireValue(form.kindWire.value),
            title = cleanTitle,
            creators = creators,
            url = cleanUrl,
            clearUrl = !isLocalDoc && cleanUrl == null,
            publishedAt = parsedDate?.publishedAt,
            clearPublishedAt = parsedDate?.publishedAt == null,
            releaseYear = parsedYear,
            clearReleaseYear = parsedYear == null,
            summary = cleanSummary.takeIf { it.isNotEmpty() },
            clearSummary = cleanSummary.isEmpty(),
            thumbnailUrl = thumbPatchUrl,
            clearThumbnailUrl = clearThumb,
            doi = normDoi,
            clearDoi = normDoi == null,
            arxivId = normArxiv,
            clearArxivId = normArxiv == null,
            isbn = normIsbn,
            clearIsbn = normIsbn == null,
        )
    }

internal fun resolveEditedThumbnailPatch(
    currentRaw: String,
    initialRaw: String,
): Pair<String?, Boolean> {
    if (currentRaw.trim() == initialRaw.trim()) {
        return null to false
    }
    val parsed = parseOptionalEditThumbnailUrl(currentRaw)
    return parsed to (parsed == null)
}

private fun parseOptionalEditDate(raw: String): com.grayvines.roche.core.ParsedPublicationDate? {
    val clean = raw.trim()
    if (clean.isEmpty()) return null
    return parsePublicationDateStr(clean)
        ?: throw IllegalArgumentException("Invalid published date (use YYYY-MM-DD)")
}

private fun parseOptionalEditYear(raw: String): Int? {
    val clean = raw.trim()
    if (clean.isEmpty()) return null
    val yr = clean.toIntOrNull()
    require(yr != null) { "Year must be between $CATALOG_YEAR_MIN and $CATALOG_YEAR_MAX" }
    return validateCatalogReleaseYear(yr)
}

internal fun parseOptionalEditUrl(raw: String): String? {
    val clean = raw.trim()
    if (clean.isEmpty()) return null
    require(isHttpOrHttpsUrl(clean) || isLocalDocumentUrl(clean)) {
        "URL must start with http://, https://, localpdf://, or localepub://"
    }
    return clean
}

internal fun parseOptionalEditThumbnailUrl(raw: String): String? {
    val clean = raw.trim()
    return if (clean.isEmpty()) null else validateEditableThumbnailUrl(clean)
}

private fun parseOptionalIdent(
    raw: String,
    normalizer: (String) -> String?,
    errorMsg: String,
): String? {
    val clean = raw.trim()
    if (clean.isEmpty()) return null
    return normalizer(clean) ?: throw IllegalArgumentException(errorMsg)
}

private fun findIdentVal(entry: CatalogEntryItem, scheme: String): String =
    entry.identifiers.firstOrNull { it.scheme.equals(scheme, ignoreCase = true) }?.value.orEmpty()

private fun resolveEditableEntry(entryId: String, state: ModalUiState): CatalogEntryItem? =
    resolveCatalogEntryById(entryId, state)

private val DOI_IDENTIFIER_KINDS = setOf(EntryKind.PAPER, EntryKind.ARTICLE, EntryKind.BOOK)
private val ARXIV_IDENTIFIER_KINDS = setOf(EntryKind.PAPER, EntryKind.ARTICLE)

private fun extractIsoDatePrefix(publishedAt: String?): String {
    val clean = publishedAt?.trim().orEmpty()
    val isIso =
        clean.length >= ISO_DATE_PREFIX_LEN &&
            clean[ISO_YEAR_DASH_IDX] == '-' &&
            clean[ISO_MONTH_DASH_IDX] == '-'
    return if (isIso) clean.substring(0, ISO_DATE_PREFIX_LEN) else ""
}

private const val YEAR_MAX_DIGITS = 4
private const val ISO_YEAR_DASH_IDX = 4
private const val ISO_MONTH_DASH_IDX = 7
private const val ISO_DATE_PREFIX_LEN = 10
private const val THUMBNAIL_SAVER_INDEX = 10
