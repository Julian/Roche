@file:Suppress("MagicNumber")

package com.grayvines.roche.ui.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.model.ReaderRebroadcastBundle
import com.grayvines.roche.model.ReaderRebroadcastEdition
import com.grayvines.roche.model.ReaderStandaloneRebroadcast
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheModalBottomSheet
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

private val EDITION_CALENDAR_DATE_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US).withZone(ZoneOffset.UTC)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReaderRebroadcastBanner(
    bundle: ReaderRebroadcastBundle,
    onOpenEditionsSheet: () -> Unit,
    onOpenLatestEdition: (String) -> Unit,
    onUnlinkEntry: (String) -> Unit,
    onDismissCue: (String) -> Unit,
    modifier: Modifier = Modifier,
    onLinkRebroadcast: (String) -> Unit = {},
) {
    if (bundle.hasEditionChain) {
        ReaderRebroadcastChainBanner(
            bundle = bundle,
            onOpenEditionsSheet = onOpenEditionsSheet,
            onOpenLatestEdition = onOpenLatestEdition,
            onUnlinkEntry = onUnlinkEntry,
            modifier = modifier,
        )
    } else if (bundle.standalone != null) {
        ReaderStandaloneRebroadcastBanner(
            entryId = bundle.resolvedEntryId,
            standalone = bundle.standalone,
            onLinkRebroadcast = onLinkRebroadcast,
            onDismissCue = onDismissCue,
            modifier = modifier,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReaderRebroadcastChainBanner(
    bundle: ReaderRebroadcastBundle,
    onOpenEditionsSheet: () -> Unit,
    onOpenLatestEdition: (String) -> Unit,
    onUnlinkEntry: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val current = bundle.currentEdition
    val newerHint = bundle.newerUnconsumedEdition
    val isHighlighted = bundle.redirectedToLatest || current?.isLatest == false && newerHint != null
    val borderColor = if (isHighlighted) colors.accentBlue.copy(alpha = 0.45f) else colors.border
    val shape = RocheShapes.Small
    Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier =
            modifier
                .fillMaxWidth()
                .clip(shape)
                .background(colors.surfaceElevated)
                .border(1.dp, borderColor, shape)
                .padding(horizontal = 10.dp, vertical = 8.dp)
                .testTag("reader_rebroadcast_banner"),
    ) {
        ReaderRebroadcastSummaryText(bundle = bundle)
        ReaderRebroadcastNotesFallbackNote(bundle = bundle)
        ReaderRebroadcastChainActions(
            bundle = bundle,
            onOpenEditionsSheet = onOpenEditionsSheet,
            onOpenLatestEdition = onOpenLatestEdition,
            onUnlinkEntry = onUnlinkEntry,
        )
    }
}

@Composable
private fun ReaderRebroadcastNotesFallbackNote(bundle: ReaderRebroadcastBundle) {
    if (bundle.richerProseEntryId == null) return
    val colors = LocalRocheColors.current
    val fallbackDate = formatEditionDateOrNull(bundle.richerProsePublishedAt)
    val noteText =
        if (fallbackDate != null) {
            "Showing fuller show notes from the $fallbackDate edition"
        } else {
            "Showing fuller show notes from another edition"
        }
    Text(
        text = noteText,
        color = colors.textMuted,
        fontSize = 11.5.sp,
        lineHeight = 15.sp,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.testTag("reader_rebroadcast_notes_fallback"),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReaderRebroadcastChainActions(
    bundle: ReaderRebroadcastBundle,
    onOpenEditionsSheet: () -> Unit,
    onOpenLatestEdition: (String) -> Unit,
    onUnlinkEntry: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val current = bundle.currentEdition
    val newerHint = bundle.newerUnconsumedEdition
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        if (current?.isLatest == false && newerHint != null) {
            RebroadcastInlineActionPill(
                label = "Open latest →",
                tint = colors.accentBlue,
                testTag = "reader_rebroadcast_open_latest_btn",
                onClick = { onOpenLatestEdition(newerHint.entryId) },
            )
        }
        RebroadcastInlineActionPill(
            label = "Editions (${bundle.editions.size})",
            tint = colors.textSecondary,
            testTag = "reader_rebroadcast_editions_btn",
            onClick = onOpenEditionsSheet,
        )
        if (bundle.redirectedToLatest) {
            RebroadcastInlineActionPill(
                label = "Not a rebroadcast",
                tint = colors.textMuted,
                testTag = "reader_rebroadcast_unlink_btn",
                onClick = { onUnlinkEntry(bundle.resolvedEntryId) },
            )
        }
    }
}

private data class RebroadcastSummaryModel(
    val badgeText: String?,
    val isUpdatedAccent: Boolean,
    val summary: String,
)

private fun buildRebroadcastSummaryModel(bundle: ReaderRebroadcastBundle): RebroadcastSummaryModel {
    val current = bundle.currentEdition
    val newerHint = bundle.newerUnconsumedEdition
    val currentDate = formatEditionDateOrNull(current?.publishedAt)
    val origDate = formatEditionDateOrNull(bundle.originalPublishedAt)
    return when {
        bundle.redirectedToLatest -> buildRedirectedSummary(current, currentDate, origDate)
        current?.isLatest == false && newerHint != null -> buildNewerHintSummary(newerHint)
        current?.isLatest == false ->
            buildViewingOlderSummary(current, bundle.originalEditionId, currentDate)
        else -> buildLatestDirectSummary(current, origDate, bundle.editions.size)
    }
}

internal fun formatEditionDateOrNull(raw: String?): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
    val instant = parseIsoInstant(trimmed) ?: return null
    return EDITION_CALENDAR_DATE_FORMATTER.format(instant)
}

private fun buildRedirectedSummary(
    current: ReaderRebroadcastEdition?,
    currentDate: String?,
    origDate: String?,
): RebroadcastSummaryModel {
    val updated = current?.hasUpdates == true
    val curPart = currentDate?.let { " ($it)" }.orEmpty()
    val origPart = origDate?.let { " · Originally aired $it" }.orEmpty()
    return RebroadcastSummaryModel(
        badgeText = if (updated) "Updated edition" else "Latest edition",
        isUpdatedAccent = updated,
        summary = "Showing latest edition$curPart$origPart",
    )
}

private fun buildNewerHintSummary(
    newerHint: com.grayvines.roche.model.ReaderNewerEditionHint
): RebroadcastSummaryModel {
    val newerDate = formatEditionDateOrNull(newerHint.publishedAt)
    val copy =
        newerDate?.let { "Rebroadcasted $it" } ?: "A newer edition of this episode is available"
    return RebroadcastSummaryModel(
        badgeText =
            if (newerHint.hasUpdates) "Updated edition available" else "Newer edition available",
        isUpdatedAccent = newerHint.hasUpdates,
        summary = copy,
    )
}

private fun buildViewingOlderSummary(
    current: ReaderRebroadcastEdition,
    originalEditionId: String?,
    currentDate: String?,
): RebroadcastSummaryModel {
    val kind = if (current.entryId == originalEditionId) "original" else "earlier"
    val datePart = currentDate?.let { " ($it)" }.orEmpty()
    return RebroadcastSummaryModel(
        badgeText = null,
        isUpdatedAccent = false,
        summary = "Viewing $kind edition$datePart",
    )
}

private fun buildLatestDirectSummary(
    current: ReaderRebroadcastEdition?,
    origDate: String?,
    editionCount: Int,
): RebroadcastSummaryModel {
    val updated = current?.hasUpdates == true
    return RebroadcastSummaryModel(
        badgeText = if (updated) "Updated rebroadcast" else "Rebroadcast",
        isUpdatedAccent = updated,
        summary = origDate?.let { "Originally aired $it" } ?: "$editionCount editions in feed",
    )
}

@Composable
private fun ReaderRebroadcastSummaryText(bundle: ReaderRebroadcastBundle) {
    val colors = LocalRocheColors.current
    val model = remember(bundle) { buildRebroadcastSummaryModel(bundle) }
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (model.badgeText != null) {
            val badgeColor = if (model.isUpdatedAccent) colors.accentBlue else colors.textSecondary
            RebroadcastStatusPill(label = model.badgeText, color = badgeColor)
        }
        Text(
            text = model.summary,
            color = colors.textSecondary,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReaderStandaloneRebroadcastBanner(
    entryId: String,
    standalone: ReaderStandaloneRebroadcast,
    onLinkRebroadcast: (String) -> Unit,
    onDismissCue: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Small
    val badgeLabel = if (standalone.hasUpdates) "Updated rebroadcast" else "Rebroadcast"
    val badgeColor = if (standalone.hasUpdates) colors.accentBlue else colors.textSecondary
    val detailText =
        standalone.originalAirHint?.let { "Originally aired $it" }
            ?: "Original episode not in this feed archive"
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
        modifier =
            modifier
                .fillMaxWidth()
                .clip(shape)
                .border(1.dp, colors.border, shape)
                .padding(horizontal = 10.dp, vertical = 7.dp)
                .testTag("reader_rebroadcast_standalone_banner"),
    ) {
        RebroadcastStatusPill(label = badgeLabel, color = badgeColor)
        Text(
            text = detailText,
            color = colors.textMuted,
            fontSize = 12.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        RebroadcastInlineActionPill(
            label = "Link original…",
            tint = colors.accentBlue,
            testTag = "reader_rebroadcast_link_original_btn",
            onClick = { onLinkRebroadcast(entryId) },
        )
        RebroadcastInlineActionPill(
            label = "Dismiss",
            tint = colors.textMuted,
            testTag = "reader_rebroadcast_dismiss_cue_btn",
            onClick = { onDismissCue(entryId) },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReaderRebroadcastEditionsBottomSheet(
    bundle: ReaderRebroadcastBundle,
    onDismiss: () -> Unit,
    onSelectEdition: (entryId: String, exactEdition: Boolean) -> Unit,
    onUnlinkEntry: (String) -> Unit,
    onLinkAnotherEdition: (String) -> Unit = {},
) {
    val colors = LocalRocheColors.current
    val newestFirst = remember(bundle.editions) { bundle.editions.reversed() }
    val originalId = bundle.originalEditionId
    RocheModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 10.dp)
                    .testTag("reader_rebroadcast_editions_sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Editions (${bundle.editions.size})",
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 18.sp,
                modifier = Modifier.semantics { heading() },
            )
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                newestFirst.forEach { edition ->
                    RebroadcastEditionRow(
                        edition = edition,
                        isOriginal = edition.entryId == originalId,
                        onClick = {
                            if (!edition.isCurrent) {
                                onDismiss()
                                onSelectEdition(edition.entryId, !edition.isLatest)
                            }
                        },
                    )
                }
            }
            HorizontalDivider(color = colors.border, thickness = 1.dp)
            RebroadcastEditionsSheetActions(
                resolvedEntryId = bundle.resolvedEntryId,
                onDismiss = onDismiss,
                onLinkAnotherEdition = onLinkAnotherEdition,
                onUnlinkEntry = onUnlinkEntry,
            )
            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RebroadcastEditionsSheetActions(
    resolvedEntryId: String,
    onDismiss: () -> Unit,
    onLinkAnotherEdition: (String) -> Unit,
    onUnlinkEntry: (String) -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HeaderActionButton(
            label = "Link another edition…",
            contentDescription = "Link another edition in this feed",
            style = RocheButtonStyle.PRIMARY,
            onClick = {
                onDismiss()
                onLinkAnotherEdition(resolvedEntryId)
            },
            modifier = Modifier.testTag("reader_rebroadcast_sheet_link_btn"),
        )
        HeaderActionButton(
            label = "Not a rebroadcast",
            contentDescription = "Mark this episode as not a rebroadcast",
            style = RocheButtonStyle.SECONDARY,
            onClick = {
                onDismiss()
                onUnlinkEntry(resolvedEntryId)
            },
            modifier = Modifier.testTag("reader_rebroadcast_sheet_unlink_btn"),
        )
    }
}

@Composable
private fun RebroadcastEditionRow(
    edition: ReaderRebroadcastEdition,
    isOriginal: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Small
    val cleanTitle = remember(edition.title) { stripInlineMathDelimiters(edition.title) }
    val bgColor = if (edition.isCurrent) colors.surfaceElevated else Color.Transparent
    val borderColor =
        if (edition.isCurrent) colors.accentBlue.copy(alpha = 0.45f) else colors.border
    val clickMod =
        if (edition.isCurrent) {
            Modifier
        } else {
            Modifier.clickable(role = Role.Button, onClick = onClick)
        }
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .clip(shape)
                .background(bgColor)
                .border(width = 1.dp, color = borderColor, shape = shape)
                .then(clickMod)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = cleanTitle,
            color = colors.textPrimary,
            fontSize = 14.sp,
            fontWeight = if (edition.isCurrent) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        RebroadcastEditionBadges(edition = edition, isOriginal = isOriginal)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RebroadcastEditionBadges(
    edition: ReaderRebroadcastEdition,
    isOriginal: Boolean,
) {
    val colors = LocalRocheColors.current
    val metaText =
        listOfNotNull(
                formatEditionDateOrNull(edition.publishedAt),
                edition.duration?.takeIf { it.isNotBlank() },
            )
            .joinToString(" · ")
    val badges = buildEditionBadgePairs(edition, isOriginal, colors)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        if (metaText.isNotBlank()) {
            Text(text = metaText, color = colors.textMuted, fontSize = 11.5.sp)
        }
        badges.forEach { (label, tint) -> RebroadcastStatusPill(label = label, color = tint) }
    }
}

private fun buildEditionBadgePairs(
    edition: ReaderRebroadcastEdition,
    isOriginal: Boolean,
    colors: com.grayvines.roche.ui.theme.RocheColors,
): List<Pair<String, Color>> = buildList {
    if (edition.isCurrent) add("Viewing" to colors.accentBlue)
    if (edition.isLatest) add("Latest" to colors.textSecondary)
    if (isOriginal) add("Original" to colors.textMuted)
    if (edition.hasUpdates) add("Updated" to colors.accentBlue)
    if (edition.isConsumed) add("Finished" to colors.accentVerdigris)
}

@Composable
private fun RebroadcastStatusPill(label: String, color: Color) {
    val shape = RocheShapes.Small
    Text(
        text = label,
        color = color,
        fontSize = 10.5.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        modifier =
            Modifier.clip(shape)
                .background(color.copy(alpha = 0.12f))
                .border(1.dp, color.copy(alpha = 0.3f), shape)
                .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
private fun RebroadcastInlineActionPill(
    label: String,
    tint: Color,
    testTag: String,
    onClick: () -> Unit,
) {
    val shape = RocheShapes.Small
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.minimumInteractiveComponentSize()
                .clip(shape)
                .clickable(onClick = onClick)
                .semantics { role = Role.Button }
                .testTag(testTag),
    ) {
        Text(
            text = label,
            color = tint,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            modifier =
                Modifier.clip(shape)
                    .background(tint.copy(alpha = 0.1f))
                    .border(1.dp, tint.copy(alpha = 0.3f), shape)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}
