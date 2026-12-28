package com.grayvines.roche.ui.inbox

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.data.InboxBatchDismissSummary
import com.grayvines.roche.data.MAX_DISMISS_BATCH_IDS
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.ui.components.RocheAlertDialog
import com.grayvines.roche.ui.components.RocheOutlinedTextField
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.shell.InboxUiState
import com.grayvines.roche.ui.shell.batchDismissSummaryForScope
import com.grayvines.roche.ui.theme.LocalRocheColors

internal const val BULK_DISMISS_CONFIRM_THRESHOLD = 50
internal const val BATCH_DISMISS_PROTECTED_NOTE =
    "In-progress items and Audio Up Next episodes are kept."

private val BULK_COUNT_SEPARATOR_REGEX = Regex("""[\s,\u00A0\u202F]+""")
private const val SAVER_INDEX_COUNT = 0
private const val SAVER_INDEX_PROTECTED = 1
private const val SAVER_INDEX_DAYS = 2
private const val SAVER_INDEX_CUTOFF = 3
private const val SAVER_INDEX_CAPPED = 4
private const val SAVER_LIST_SIZE = 5

internal data class PendingBatchDismissConfirm(
    val count: Int,
    val protectedCount: Int,
    val olderThanDays: Int?,
    val cutoffIso: String?,
    val isCapped: Boolean = false,
)

internal fun InboxBatchDismissSummary.toPendingConfirm(
    olderThanDays: Int?
): PendingBatchDismissConfirm =
    PendingBatchDismissConfirm(
        count = dismissibleCountFor(olderThanDays),
        protectedCount = protectedCountFor(olderThanDays),
        olderThanDays = olderThanDays,
        cutoffIso = cutoffIsoFor(olderThanDays),
        isCapped = olderThanDays == null && isDismissibleCapped,
    )

internal val pendingBatchDismissConfirmSaver: Saver<PendingBatchDismissConfirm?, Any> =
    listSaver<PendingBatchDismissConfirm?, String>(
        save = { confirm ->
            if (confirm == null) {
                emptyList()
            } else {
                listOf(
                    confirm.count.toString(),
                    confirm.protectedCount.toString(),
                    confirm.olderThanDays?.toString().orEmpty(),
                    confirm.cutoffIso.orEmpty(),
                    confirm.isCapped.toString(),
                )
            }
        },
        restore = { saved ->
            if (saved.size < SAVER_LIST_SIZE) {
                null
            } else {
                PendingBatchDismissConfirm(
                    count = saved[SAVER_INDEX_COUNT].toIntOrNull() ?: 0,
                    protectedCount = saved[SAVER_INDEX_PROTECTED].toIntOrNull() ?: 0,
                    olderThanDays = saved[SAVER_INDEX_DAYS].toIntOrNull()?.takeIf { it > 0 },
                    cutoffIso = saved[SAVER_INDEX_CUTOFF].takeIf { it.isNotEmpty() },
                    isCapped = saved[SAVER_INDEX_CAPPED].toBooleanStrictOrNull() == true,
                )
            }
        },
    )

internal data class BatchDismissDialogCopy(
    val title: String,
    val message: String,
    val confirmLabel: String,
)

internal fun buildBatchDismissDialogCopy(
    confirm: PendingBatchDismissConfirm,
    scopeTitle: String,
): BatchDismissDialogCopy {
    val noun = if (confirm.count == 1) "entry" else "entries"
    val formattedCount = formatIntegerCount(confirm.count)
    val agePhrase = confirm.olderThanDays?.let { " older than $it days" }.orEmpty()
    val capPhrase =
        if (confirm.isCapped) {
            " (up to ${formatIntegerCount(MAX_DISMISS_BATCH_IDS)} per batch)"
        } else {
            ""
        }
    return BatchDismissDialogCopy(
        title = "Dismiss $formattedCount new $noun$agePhrase?",
        message =
            "This clears $formattedCount new $noun$agePhrase$capPhrase in \"$scopeTitle\" from New without logging them as Finished.",
        confirmLabel = confirm.olderThanDays?.let { "Dismiss Older Than ${it}d" } ?: "Dismiss All",
    )
}

internal fun requiresTypedCountConfirmation(count: Int): Boolean =
    count > BULK_DISMISS_CONFIRM_THRESHOLD

internal fun matchesBulkDismissCountInput(rawInput: String, expectedCount: Int): Boolean {
    if (expectedCount <= 0) return false
    return rawInput.replace(BULK_COUNT_SEPARATOR_REGEX, "") == expectedCount.toString()
}

internal fun isBulkDismissConfirmEnabled(count: Int, typedInput: String): Boolean =
    count > 0 &&
        (!requiresTypedCountConfirmation(count) || matchesBulkDismissCountInput(typedInput, count))

internal fun isInboxBatchDismissSummaryPending(
    state: InboxUiState,
    selectedFeedId: String?,
    selectedTag: String?,
): Boolean {
    if (
        selectedFeedId != null ||
            state.activeFilter == InboxFilter.ARCHIVED ||
            state.activeFilter == InboxFilter.FINISHED
    ) {
        return false
    }
    val cachedForTarget = state.batchDismissSummaryForScope(selectedFeedId, selectedTag)
    val isActiveNavScope =
        state.selectedFeedId == selectedFeedId &&
            state.selectedTag.equals(selectedTag, ignoreCase = true)
    return if (cachedForTarget != null) {
        isActiveNavScope && state.isBatchDismissSummaryPending
    } else {
        state.isBatchDismissSummaryPending || state.hasMore
    }
}

internal fun resolveInboxBatchDismissSummary(
    state: InboxUiState,
    entries: List<InboxEntry>,
    selectedFeedId: String?,
    selectedTag: String?,
): InboxBatchDismissSummary {
    if (
        selectedFeedId != null ||
            state.activeFilter == InboxFilter.ARCHIVED ||
            state.activeFilter == InboxFilter.FINISHED
    ) {
        return InboxBatchDismissSummary()
    }
    val cached = state.batchDismissSummaryForScope(selectedFeedId, selectedTag)
    if (cached != null) return cached
    val queueIds = state.audioQueueEntryIds.toHashSet()
    val isUnscoped = selectedTag == null
    var dismissible = 0
    var protectedCount = 0
    for (entry in entries) {
        if (!isFallbackSummaryCandidate(entry, isUnscoped, state.activeFilter)) continue
        if (entry.isInProgress || entry.id in queueIds) {
            protectedCount++
        } else {
            dismissible++
        }
    }
    return InboxBatchDismissSummary(
        dismissibleCount = dismissible,
        protectedCount = protectedCount,
    )
}

private fun isFallbackSummaryCandidate(
    entry: InboxEntry,
    isUnscoped: Boolean,
    activeFilter: InboxFilter,
): Boolean =
    entry.isNew &&
        entry.inFeedInbox &&
        (activeFilter == InboxFilter.STARRED ||
            !isUnscoped ||
            !entry.isShadowedByNewerRebroadcast) &&
        (!isUnscoped ||
            entry.visibleInFeedInbox &&
                (activeFilter == InboxFilter.STARRED || !entry.isShadowedInGlobalInbox))

internal fun formatBatchDismissProtectedNote(protectedCount: Int): String =
    if (protectedCount > 0) {
        "$BATCH_DISMISS_PROTECTED_NOTE (${formatIntegerCount(protectedCount)} protected)"
    } else {
        BATCH_DISMISS_PROTECTED_NOTE
    }

@Composable
internal fun BulkDismissConfirmDialog(
    count: Int,
    protectedCount: Int = 0,
    title: String,
    message: String,
    confirmLabel: String,
    confirmTestTag: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val needsTypedConfirm = requiresTypedCountConfirmation(count)
    var typedCount by rememberSaveable(count, title) { mutableStateOf("") }
    val confirmEnabled = isBulkDismissConfirmEnabled(count, typedCount)

    RocheAlertDialog(
        title = title,
        onDismissRequest = onDismiss,
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = message,
                    color = colors.textSecondary,
                    fontSize = 14.sp,
                )
                Text(
                    text = formatBatchDismissProtectedNote(protectedCount),
                    color = colors.textMuted,
                    fontSize = 13.sp,
                )
                if (needsTypedConfirm) {
                    RocheOutlinedTextField(
                        value = typedCount,
                        onValueChange = { typedCount = it },
                        label = { Text("Type $count to confirm") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth().testTag("confirm_archive_count_input"),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = confirmEnabled,
                modifier = Modifier.testTag(confirmTestTag),
            ) {
                Text(
                    confirmLabel,
                    color = if (confirmEnabled) colors.accentIndianRed else colors.textMuted,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = colors.textSecondary) }
        },
    )
}
