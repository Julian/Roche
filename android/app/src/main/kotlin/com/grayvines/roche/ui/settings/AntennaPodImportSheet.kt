package com.grayvines.roche.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.data.feeds.AntennaPodImportReport
import com.grayvines.roche.ui.components.RocheModalBottomSheet
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.SheetInlineFeedbackBanner
import com.grayvines.roche.ui.shell.ActiveModalSheet
import com.grayvines.roche.ui.shell.FeedSheetFeedback
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AntennaPodImportSheet(
    state: ActiveModalSheet.AntennaPodImport,
    onConfirmImport: () -> Unit,
    onChooseAnotherFile: () -> Unit = {},
    onDismissError: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val latestIsImporting by rememberUpdatedState(state.isImporting)
    val sheetState =
        rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            confirmValueChange = { target -> !latestIsImporting || target != SheetValue.Hidden },
        )
    val dismissSafe: () -> Unit = { if (!state.isImporting) onDismiss() }

    RocheModalBottomSheet(
        onDismissRequest = dismissSafe,
        sheetState = sheetState,
        sheetGesturesEnabled = !state.isImporting,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = !state.isImporting),
    ) {
        AntennaPodImportSheetBody(
            state = state,
            onConfirmImport = onConfirmImport,
            onChooseAnotherFile = onChooseAnotherFile,
            onDismissError = onDismissError,
            onDismiss = onDismiss,
            onDismissSafe = dismissSafe,
        )
    }
}

@Composable
private fun AntennaPodImportSheetBody(
    state: ActiveModalSheet.AntennaPodImport,
    onConfirmImport: () -> Unit,
    onChooseAnotherFile: () -> Unit,
    onDismissError: () -> Unit,
    onDismiss: () -> Unit,
    onDismissSafe: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .testTag("antennapod_import_sheet"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "Import AntennaPod Backup",
            color = colors.textPrimary,
            fontSize = 17.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.semantics { heading() },
        )
        if (state.displayName.isNotBlank()) {
            Text(
                text = state.displayName,
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        when {
            state.isLoadingPreview -> {
                AntennaPodImportLoadingBody(onCancel = onDismiss)
            }
            state.previewReport != null -> {
                AntennaPodPreviewSection(
                    state = state,
                    report = state.previewReport,
                    onConfirmImport = onConfirmImport,
                    onDismissError = onDismissError,
                    onCancel = onDismissSafe,
                )
            }
            state.errorMessage != null -> {
                AntennaPodImportErrorBody(
                    message = state.errorMessage,
                    onChooseAnotherFile = onChooseAnotherFile,
                    onClose = onDismiss,
                )
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
    }
}

@Composable
private fun AntennaPodPreviewSection(
    state: ActiveModalSheet.AntennaPodImport,
    report: AntennaPodImportReport,
    onConfirmImport: () -> Unit,
    onDismissError: () -> Unit,
    onCancel: () -> Unit,
) {
    if (state.errorMessage != null) {
        SheetInlineFeedbackBanner(
            feedback =
                FeedSheetFeedback(
                    message = state.errorMessage,
                    isError = true,
                    sequence = state.errorSequence,
                ),
            onDismiss = onDismissError,
            bannerTestTag = "antennapod_import_error_banner",
            textTestTag = "antennapod_import_error_text",
            dismissTestTag = "antennapod_import_error_dismiss_btn",
        )
    }
    AntennaPodImportPreviewBody(
        report = report,
        isImporting = state.isImporting,
        onConfirmImport = onConfirmImport,
        onCancel = onCancel,
    )
}

@Composable
private fun AntennaPodImportLoadingBody(onCancel: () -> Unit) {
    val colors = LocalRocheColors.current
    RocheSurfaceCard {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            CircularProgressIndicator(
                color = colors.accentBlue,
                strokeWidth = 2.dp,
                modifier = Modifier.size(22.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = "Scanning AntennaPod backup…",
                    color = colors.textPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = "Building a dry-run preview without modifying your library.",
                    color = colors.textSecondary,
                    fontSize = 12.sp,
                )
            }
        }
    }
    OutlinedButton(
        onClick = onCancel,
        shape = RocheShapes.Control,
        border = BorderStroke(1.dp, colors.border),
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("antennapod_cancel_btn"),
    ) {
        Text("Cancel", color = colors.textPrimary)
    }
}

@Composable
private fun AntennaPodInlineErrorBanner(message: String) {
    val colors = LocalRocheColors.current
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .clip(RocheShapes.Card)
                .background(colors.accentIndianRed.copy(alpha = 0.1f))
                .border(1.dp, colors.accentIndianRed.copy(alpha = 0.45f), RocheShapes.Card)
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = "Could not import backup",
            color = colors.accentIndianRed,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = message,
            color = colors.textPrimary,
            fontSize = 12.5.sp,
            modifier =
                Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    .testTag("antennapod_import_error_text"),
        )
    }
}

@Composable
private fun AntennaPodImportErrorBody(
    message: String,
    onChooseAnotherFile: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = LocalRocheColors.current
    AntennaPodInlineErrorBanner(message = message)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OutlinedButton(
            onClick = onClose,
            shape = RocheShapes.Control,
            border = BorderStroke(1.dp, colors.border),
            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("antennapod_close_btn"),
        ) {
            Text("Close", color = colors.textPrimary)
        }
        Button(
            onClick = onChooseAnotherFile,
            shape = RocheShapes.Control,
            colors =
                ButtonDefaults.buttonColors(
                    containerColor = colors.accentBlueFilled,
                    contentColor = Color.White,
                ),
            modifier =
                Modifier.weight(1.3f)
                    .heightIn(min = 48.dp)
                    .testTag("antennapod_choose_another_btn"),
        ) {
            Text("Choose Another File", maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun AntennaPodImportPreviewBody(
    report: AntennaPodImportReport,
    isImporting: Boolean,
    onConfirmImport: () -> Unit,
    onCancel: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val hasChanges = hasAnyImportChange(report)
    val noticeText = resolvePreviewNoticeText(report, hasChanges)
    RocheSurfaceCard {
        AntennaPodMetricRow(label = "Podcasts", summary = formatFeedPreviewSummary(report))
        HorizontalDivider(color = colors.border, thickness = 1.dp)
        AntennaPodMetricRow(label = "Episodes", summary = formatEpisodePreviewSummary(report))
        HorizontalDivider(color = colors.border, thickness = 1.dp)
        AntennaPodMetricRow(label = "Finished history", summary = "${report.finishedLogged} logged")
        HorizontalDivider(color = colors.border, thickness = 1.dp)
        AntennaPodMetricRow(label = "Starred", summary = "${report.favoritesAdded} to star")
        HorizontalDivider(color = colors.border, thickness = 1.dp)
        AntennaPodMetricRow(label = "Chapters", summary = "${report.chaptersImported} imported")
        HorizontalDivider(color = colors.border, thickness = 1.dp)
        AntennaPodMetricRow(
            label = "Up Next queue",
            summary = "${report.queueItemsRestored} queued",
        )
    }
    if (report.warningCount > 0) {
        AntennaPodWarningsSection(report = report)
    }
    Text(
        text = noticeText,
        color = if (hasChanges) colors.textMuted else colors.textSecondary,
        fontSize = 11.5.sp,
        lineHeight = 16.sp,
        modifier = Modifier.testTag("antennapod_preview_notice"),
    )
    AntennaPodActionButtonsRow(
        report = report,
        hasChanges = hasChanges,
        isImporting = isImporting,
        onCancel = onCancel,
        onConfirmImport = onConfirmImport,
    )
}

@Composable
private fun AntennaPodMetricRow(
    label: String,
    summary: String,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = colors.textSecondary,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = summary,
            color = colors.textPrimary,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun AntennaPodWarningsSection(report: AntennaPodImportReport) {
    val colors = LocalRocheColors.current
    var expanded by rememberSaveable { mutableStateOf(false) }
    val noun = if (report.warningCount == 1) "warning" else "warnings"
    RocheSurfaceCard {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable { expanded = !expanded }
                    .semantics {
                        role = Role.Button
                        stateDescription = if (expanded) "Expanded" else "Collapsed"
                    }
                    .padding(horizontal = 14.dp, vertical = 10.dp)
                    .testTag("antennapod_warnings_toggle"),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Warnings (${report.warningCount} $noun)",
                color = colors.accentVerdigris,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = if (expanded) "▴" else "▾",
                color = colors.textMuted,
                fontSize = 13.sp,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
        if (expanded) {
            AntennaPodWarningsList(report = report)
        }
    }
}

@Composable
private fun AntennaPodWarningsList(report: AntennaPodImportReport) {
    val colors = LocalRocheColors.current
    HorizontalDivider(color = colors.border, thickness = 1.dp)
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        report.warnings.forEach { warning ->
            Text(
                text = "• $warning",
                color = colors.textSecondary,
                fontSize = 11.5.sp,
                lineHeight = 16.sp,
            )
        }
        val hidden = report.warningCount - report.warnings.size
        if (hidden > 0) {
            Text(
                text = "+ $hidden more warnings not shown",
                color = colors.textMuted,
                fontSize = 11.sp,
            )
        }
    }
}

@Composable
private fun AntennaPodActionButtonsRow(
    report: AntennaPodImportReport,
    hasChanges: Boolean,
    isImporting: Boolean,
    onCancel: () -> Unit,
    onConfirmImport: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val secondaryLabel = if (hasChanges) "Cancel" else "Close"
    val primaryLabel =
        when {
            hasChanges -> "Import Backup"
            report.feedsMatched > 0 -> "Already Up to Date"
            else -> "Nothing to Import"
        }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OutlinedButton(
            onClick = onCancel,
            enabled = !isImporting,
            shape = RocheShapes.Control,
            border = BorderStroke(1.dp, colors.border),
            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("antennapod_cancel_btn"),
        ) {
            Text(secondaryLabel, color = if (isImporting) colors.textMuted else colors.textPrimary)
        }
        Button(
            onClick = onConfirmImport,
            enabled = hasChanges && !isImporting,
            shape = RocheShapes.Control,
            colors =
                ButtonDefaults.buttonColors(
                    containerColor = colors.accentBlueFilled,
                    contentColor = Color.White,
                ),
            modifier =
                Modifier.weight(1.2f)
                    .heightIn(min = 48.dp)
                    .testTag("antennapod_confirm_import_btn"),
        ) {
            if (isImporting) {
                CircularProgressIndicator(
                    color = Color.White,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Importing…")
            } else {
                Text(primaryLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

private fun resolvePreviewNoticeText(
    report: AntennaPodImportReport,
    hasChanges: Boolean,
): String =
    when {
        hasChanges ->
            "Safe to re-import: Roche feed settings, Up Next order, un-starred/removed items, " +
                "unfinished status, and forward progress are preserved."
        report.feedsMatched > 0 -> "Everything in this backup is already up to date in Roche."
        else -> "No podcasts or episodes were found in this backup."
    }

internal fun formatFeedPreviewSummary(report: AntennaPodImportReport): String {
    val parts = buildList {
        add("${report.feedsCreated} new")
        if (report.feedsMatched > 0) add("${report.feedsMatched} matched")
        if (report.feedsUpdated > 0) add("${report.feedsUpdated} updated")
        if (report.feedsSkipped > 0) add("${report.feedsSkipped} skipped")
    }
    return parts.joinToString(" · ")
}

internal fun formatEpisodePreviewSummary(report: AntennaPodImportReport): String {
    val parts = buildList {
        add("${report.episodesCreated} new")
        if (report.episodesUpdated > 0) add("${report.episodesUpdated} updated")
        if (report.episodesSkipped > 0) add("${report.episodesSkipped} skipped")
    }
    return parts.joinToString(" · ")
}

internal fun formatAntennaPodImportResultMessage(report: AntennaPodImportReport): String {
    if (!hasAnyImportChange(report)) return "AntennaPod backup already up to date"
    val parts = buildList {
        if (report.feedsCreated > 0) add("${report.feedsCreated} podcasts")
        if (report.episodesCreated > 0) add("${report.episodesCreated} episodes")
        if (report.finishedLogged > 0) add("${report.finishedLogged} finished")
        if (report.favoritesAdded > 0) add("${report.favoritesAdded} starred")
        if (report.chaptersImported > 0) add("${report.chaptersImported} chapters")
        if (report.queueItemsRestored > 0) add("${report.queueItemsRestored} queued")
    }
    val detail = if (parts.isEmpty()) "updated existing library" else parts.joinToString(", ")
    return "Imported AntennaPod backup ($detail)"
}

internal fun hasAnyImportChange(report: AntennaPodImportReport): Boolean {
    val contentChanged =
        report.feedsCreated +
            report.feedsUpdated +
            report.episodesCreated +
            report.episodesUpdated +
            report.chaptersImported
    val stateChanged = report.favoritesAdded + report.finishedLogged + report.queueItemsRestored
    return contentChanged > 0 || stateChanged > 0
}
