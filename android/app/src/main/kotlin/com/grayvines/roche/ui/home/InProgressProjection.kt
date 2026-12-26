package com.grayvines.roche.ui.home

import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.ui.shell.InProgressItem
import com.grayvines.roche.ui.shell.OptimisticEntryTriagePatch

internal fun filterOptimisticStartedEntries(
    activeStartedEntries: List<DiaryEntryItem>,
    optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
): List<DiaryEntryItem> {
    if (activeStartedEntries.isEmpty() || optimisticArchives.isEmpty()) return activeStartedEntries
    return activeStartedEntries.filter { started ->
        val patch = optimisticArchives[started.entryId]
        patch == null || !patch.isDeleted && !patch.isFinished && !patch.isDismissed
    }
}

internal fun computeInProgressItems(
    allEntries: List<InboxEntry>,
    activeStartedEntries: List<DiaryEntryItem>,
): List<InProgressItem> {
    if (allEntries.isEmpty() && activeStartedEntries.isEmpty()) return emptyList()
    val byEntryId = LinkedHashMap<String, InProgressItem>()
    allEntries
        .filter { it.isInProgress }
        .forEach { entry ->
            byEntryId[entry.id] =
                InProgressItem.ReaderItem(
                    entry = entry,
                    activityTs = resolveReaderActivityTs(entry),
                )
        }
    activeStartedEntries.forEach { started -> mergeStartedIntoInProgress(byEntryId, started) }
    return byEntryId.values.sortedWith { a, b ->
        val tsCmp = compareIsoDesc(a.activityTs, b.activityTs)
        if (tsCmp != 0) tsCmp else b.entryId.compareTo(a.entryId)
    }
}

private fun resolveReaderActivityTs(entry: InboxEntry): String =
    entry.interactionUpdatedAt?.takeIf { it.isNotBlank() }
        ?: entry.readAt?.takeIf { it.isNotBlank() }
        ?: entry.publishedAt?.takeIf { it.isNotBlank() }
        ?: entry.createdAt

private fun mergeStartedIntoInProgress(
    byEntryId: MutableMap<String, InProgressItem>,
    started: DiaryEntryItem,
) {
    val existing = byEntryId[started.entryId]
    if (existing is InProgressItem.ReaderItem) {
        val latestTs =
            if (compareIsoDesc(started.ts, existing.activityTs) < 0) {
                started.ts
            } else {
                existing.activityTs
            }
        byEntryId[started.entryId] = existing.copy(activityTs = latestTs)
    } else if (existing == null) {
        byEntryId[started.entryId] =
            InProgressItem.StartedCatalogItem(item = started, activityTs = started.ts)
    }
}

private fun compareIsoDesc(a: String, b: String): Int {
    val instA = parseIsoInstant(a)
    val instB = parseIsoInstant(b)
    return when {
        instA != null && instB != null -> {
            instB.compareTo(instA)
        }
        instA != null -> {
            -1
        }
        instB != null -> {
            1
        }
        else -> {
            b.compareTo(a)
        }
    }
}
