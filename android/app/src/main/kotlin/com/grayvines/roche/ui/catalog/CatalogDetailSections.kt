package com.grayvines.roche.ui.catalog

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.SCHEME_ARXIV
import com.grayvines.roche.core.SCHEME_DOI
import com.grayvines.roche.core.SCHEME_ISBN
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListAppearance
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.components.DismissIcon
import com.grayvines.roche.ui.components.MoreDotsIcon
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheLoadingMoreFooter
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.TierBadgePill
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import java.net.URLEncoder
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
internal fun DetailSectionHeaderRow(
    title: String,
    trailingNote: String = "",
    content: (@Composable () -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title.uppercase(Locale.US),
            color = colors.textMuted,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.8.sp,
            modifier = Modifier.semantics { heading() },
        )
        if (content != null) {
            content()
        } else if (trailingNote.isNotBlank()) {
            Text(
                text = trailingNote,
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
        }
    }
}

@Composable
internal fun CatalogSummaryCard(
    entryId: String,
    summary: String?,
    testTag: String = "catalog_detail_summary",
) {
    val cleanSummary = summary?.trim()?.takeIf { it.isNotEmpty() } ?: return
    val colors = LocalRocheColors.current
    var expanded by rememberSaveable(entryId) { mutableStateOf(false) }
    var isOverflowing by remember(entryId, cleanSummary) { mutableStateOf(false) }
    val formatted = remember(cleanSummary) { formatInlineMathAnnotated(cleanSummary) }
    val canToggle = expanded || isOverflowing
    val actionLabel = if (expanded) "Show less" else "Read more"
    val toggleMod =
        Modifier.summaryToggleModifier(canToggle, expanded, actionLabel) { expanded = !expanded }
    RocheSurfaceCard {
        Column(
            modifier = Modifier.fillMaxWidth().then(toggleMod).padding(14.dp).testTag(testTag),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = formatted,
                color = colors.textSecondary,
                fontSize = 13.5.sp,
                lineHeight = 20.sp,
                maxLines = if (expanded) Int.MAX_VALUE else SUMMARY_COLLAPSED_LINES,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { layoutResult ->
                    if (!expanded) {
                        isOverflowing = layoutResult.hasVisualOverflow
                    }
                },
            )
            if (canToggle) {
                Text(
                    text = actionLabel,
                    color = colors.accentBlue,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
        }
    }
}

private fun Modifier.summaryToggleModifier(
    canToggle: Boolean,
    expanded: Boolean,
    actionLabel: String,
    onToggle: () -> Unit,
): Modifier {
    if (!canToggle) return this
    val stateLabel = if (expanded) "Expanded" else "Collapsed"
    return clickable(
            role = Role.Button,
            onClickLabel = actionLabel,
            onClick = onToggle,
        )
        .semantics { stateDescription = stateLabel }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CatalogIdentifiersRow(
    identifiers: List<EntryIdentifierDto>,
    onOpenExternalUrl: (String) -> Unit,
    centered: Boolean = false,
) {
    val doi =
        remember(identifiers) {
            identifiers
                .firstOrNull { it.scheme.equals(SCHEME_DOI, ignoreCase = true) }
                ?.value
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }
    val arxiv =
        remember(identifiers) {
            identifiers
                .firstOrNull { it.scheme.equals(SCHEME_ARXIV, ignoreCase = true) }
                ?.value
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }
    val isbn =
        remember(identifiers) {
            identifiers
                .firstOrNull { it.scheme.equals(SCHEME_ISBN, ignoreCase = true) }
                ?.value
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }
    if (doi == null && arxiv == null && isbn == null) return

    FlowRow(
        modifier = Modifier.fillMaxWidth().testTag("catalog_detail_identifiers"),
        horizontalArrangement =
            Arrangement.spacedBy(
                6.dp,
                if (centered) Alignment.CenterHorizontally else Alignment.Start,
            ),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        doi?.let { value ->
            IdentifierChip(
                label = "DOI: $value ↗",
                onClick = {
                    val encoded = URLEncoder.encode(value, Charsets.UTF_8)
                    onOpenExternalUrl("https://doi.org/$encoded")
                },
            )
        }
        arxiv?.let { value ->
            IdentifierChip(
                label = "arXiv: $value ↗",
                onClick = {
                    val encoded = URLEncoder.encode(value, Charsets.UTF_8)
                    onOpenExternalUrl("https://arxiv.org/abs/$encoded")
                },
            )
        }
        isbn?.let { value -> IdentifierChip(label = "ISBN: $value", onClick = null) }
    }
}

@Composable
private fun IdentifierChip(label: String, onClick: (() -> Unit)?) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Small
    val baseMod =
        if (onClick != null) {
            Modifier.minimumInteractiveComponentSize()
                .clip(shape)
                .clickable(role = Role.Button, onClick = onClick)
        } else {
            Modifier
        }
    Box(contentAlignment = Alignment.Center, modifier = baseMod) {
        Text(
            text = label,
            color = if (onClick != null) colors.accentBlue else colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier =
                Modifier.clip(shape)
                    .background(colors.surfaceElevated)
                    .border(1.dp, colors.border, shape)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

@Composable
internal fun CatalogListsSection(
    entryId: String,
    appearances: List<CatalogListAppearance>,
    removableManualListIds: Set<String>,
    onAction: (MainAction) -> Unit,
) {
    if (appearances.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DetailSectionHeaderRow(title = "Lists")
        RocheSurfaceCard {
            appearances.forEachIndexed { idx, app ->
                if (idx > 0) {
                    HorizontalDivider(color = LocalRocheColors.current.border, thickness = 1.dp)
                }
                CatalogListAppearanceRow(
                    appearance = app,
                    canRemove = app.collectionId in removableManualListIds,
                    onOpenList = { onAction(MainAction.OpenCatalogCollection(app.collectionId)) },
                    onRank = { startFocusedRank(app, entryId, onAction) },
                    onRemove = {
                        onAction(MainAction.RemoveWantEntry(app.collectionId, entryId))
                    },
                )
            }
        }
    }
}

@Composable
private fun CatalogListAppearanceRow(
    appearance: CatalogListAppearance,
    canRemove: Boolean,
    onOpenList: () -> Unit,
    onRank: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val headlineFamily = currentHeadlineFontFamily()
    val cleanTitle = remember(appearance.title) { stripInlineMathDelimiters(appearance.title) }
    val formattedTitle = remember(appearance.title) { formatInlineMathAnnotated(appearance.title) }
    val standingSub = remember(appearance) { formatAppearanceStanding(appearance) }
    val canRank = canRankAppearance(appearance)
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 52.dp)
                .clickable(onClick = onOpenList)
                .semantics { role = Role.Button }
                .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp)
                .testTag("catalog_detail_list_btn_${appearance.collectionId}"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = formattedTitle,
                color = colors.textPrimary,
                fontFamily = headlineFamily,
                fontSize = 14.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = standingSub,
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        CatalogListAppearanceTrailingControls(
            appearance = appearance,
            cleanTitle = cleanTitle,
            canRank = canRank,
            canRemove = canRemove,
            onRank = onRank,
            onRemove = onRemove,
        )
    }
}

@Composable
private fun CatalogListAppearanceTrailingControls(
    appearance: CatalogListAppearance,
    cleanTitle: String,
    canRank: Boolean,
    canRemove: Boolean,
    onRank: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (appearance.tier != null) {
            TierBadgePill(tier = appearance.tier)
            appearance.scoreOutOfTen?.let { score ->
                Text(
                    text = String.format(Locale.US, "%.1f", score),
                    color = colors.textSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    softWrap = false,
                    modifier =
                        Modifier.testTag("catalog_detail_list_score_${appearance.collectionId}"),
                )
            }
        }
        if (canRank) {
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                    Modifier.minimumInteractiveComponentSize()
                        .clip(RocheShapes.Small)
                        .clickable(onClick = onRank)
                        .semantics {
                            role = Role.Button
                            contentDescription = "Rank in $cleanTitle"
                        }
                        .padding(horizontal = 6.dp, vertical = 4.dp)
                        .testTag("catalog_detail_list_rank_${appearance.collectionId}"),
            ) {
                Text(text = "Rank", color = colors.accentBlue, fontSize = 12.sp)
            }
        }
        if (canRemove) {
            RocheIconActionButton(
                contentDescription = "Remove from $cleanTitle",
                outlined = false,
                onClick = onRemove,
                modifier =
                    Modifier.testTag("catalog_detail_list_remove_${appearance.collectionId}"),
            ) {
                DismissIcon(tint = colors.textMuted, size = 15.dp)
            }
        }
    }
}

internal fun formatAppearanceStanding(appearance: CatalogListAppearance): String =
    when {
        appearance.rank != null && appearance.totalCount > 0 ->
            "#${appearance.rank} of ${appearance.totalCount}"
        appearance.rank != null -> "#${appearance.rank}"
        appearance.totalCount > 0 -> "Unranked · ${appearance.totalCount} in list"
        else -> "Unranked"
    }

@Composable
internal fun CatalogDiarySection(
    entry: CatalogEntryItem,
    logs: List<DiaryEntryItem>,
    totalCount: Int,
    isLoading: Boolean = false,
    onEditDiaryLog: (DiaryEntryItem) -> Unit,
) {
    val trailingNote =
        when {
            totalCount > logs.size -> "${logs.size} of $totalCount"
            totalCount > 0 -> "$totalCount"
            else -> ""
        }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DetailSectionHeaderRow(title = "Diary", trailingNote = trailingNote)
        RocheSurfaceCard {
            CatalogDiaryCardBody(
                kind = entry.kind,
                logs = logs,
                isLoading = isLoading,
                onEditDiaryLog = onEditDiaryLog,
            )
        }
    }
}

@Composable
private fun CatalogDiaryCardBody(
    kind: EntryKind,
    logs: List<DiaryEntryItem>,
    isLoading: Boolean,
    onEditDiaryLog: (DiaryEntryItem) -> Unit,
) {
    val colors = LocalRocheColors.current
    if (logs.isEmpty()) {
        Text(
            text = if (isLoading) "Loading diary…" else diaryEmptyStateCopy(kind),
            color = colors.textMuted,
            fontSize = 12.sp,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
        )
        return
    }
    logs.forEachIndexed { idx, log ->
        if (idx > 0) {
            HorizontalDivider(color = colors.border, thickness = 1.dp)
        }
        CatalogDiaryHistoryRow(log = log, onEdit = { onEditDiaryLog(log) })
    }
    RocheLoadingMoreFooter(isLoadingMore = isLoading, showTopDivider = true)
}

@Composable
private fun CatalogDiaryHistoryRow(
    log: DiaryEntryItem,
    onEdit: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val dateText = remember(log.ts, log.dateLabel) { formatDiaryFullDate(log.ts, log.dateLabel) }
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(
                    role = Role.Button,
                    onClickLabel = "Edit diary log",
                    onClick = onEdit,
                )
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .testTag("catalog_diary_edit_${log.id}"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        CatalogDiaryHistoryHeader(log = log, dateText = dateText)
        if (!log.notes.isNullOrBlank()) {
            Text(
                text = log.notes,
                color = colors.accentEcru,
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
            )
        }
    }
}

@Composable
private fun CatalogDiaryHistoryHeader(
    log: DiaryEntryItem,
    dateText: String,
) {
    val colors = LocalRocheColors.current
    val statusTint =
        when (log.status) {
            ConsumptionStatus.CONSUMED -> colors.accentVerdigris
            ConsumptionStatus.STARTED -> colors.accentBlue
            ConsumptionStatus.ABANDONED -> colors.accentIndianRed
        }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = dateText,
            color = colors.textSecondary,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier =
                    Modifier.clip(RocheShapes.Pill)
                        .background(statusTint.copy(alpha = 0.14f))
                        .padding(horizontal = 8.dp, vertical = 2.dp)
            ) {
                Text(
                    text = log.status.displayLabel,
                    color = statusTint,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                )
            }
            Box(modifier = Modifier.clearAndSetSemantics {}) {
                MoreDotsIcon(tint = colors.textMuted, size = 15.dp)
            }
        }
    }
}

internal fun diaryEmptyStateCopy(kind: EntryKind): String =
    when (kind) {
        EntryKind.ALBUM,
        EntryKind.SONG,
        EntryKind.PODCAST,
        EntryKind.PODCAST_EPISODE -> "No listens logged yet."
        EntryKind.BOOK,
        EntryKind.ARTICLE,
        EntryKind.PAPER,
        EntryKind.PUBLICATION -> "No reads logged yet."
        EntryKind.MOVIE,
        EntryKind.TV,
        EntryKind.VIDEO,
        EntryKind.CHANNEL -> "No watches logged yet."
        EntryKind.GAME -> "No plays logged yet."
        EntryKind.COLLECTION,
        EntryKind.ARTIST -> "No activity logged yet."
    }

internal fun formatLoggedCountLabel(kind: EntryKind, count: Int): String? {
    if (count <= 0) return null
    val (singular, plural) =
        when (kind) {
            EntryKind.ALBUM,
            EntryKind.SONG,
            EntryKind.PODCAST,
            EntryKind.PODCAST_EPISODE -> "listen" to "listens"
            EntryKind.BOOK,
            EntryKind.ARTICLE,
            EntryKind.PAPER,
            EntryKind.PUBLICATION -> "read" to "reads"
            EntryKind.MOVIE,
            EntryKind.TV,
            EntryKind.VIDEO,
            EntryKind.CHANNEL -> "watch" to "watches"
            EntryKind.GAME -> "play" to "plays"
            EntryKind.COLLECTION,
            EntryKind.ARTIST -> "log" to "logs"
        }
    val noun = if (count == 1) singular else plural
    return "$count $noun"
}

private fun formatDiaryFullDate(rawIso: String, fallback: String): String {
    val parsed = parseIsoInstant(rawIso) ?: return fallback
    return DIARY_FULL_DATE_FMT.format(parsed.atZone(ZoneOffset.UTC))
}

internal val DIARY_FULL_DATE_FMT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)

private const val SUMMARY_COLLAPSED_LINES = 4
