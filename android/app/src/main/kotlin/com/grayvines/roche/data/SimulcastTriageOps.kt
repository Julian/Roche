package com.grayvines.roche.data

import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.data.boards.clearBoardDismissalsInTx
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.deleteConsumedLogsInDao
import com.grayvines.roche.data.catalog.removeFromWantQueuesInDao
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.followMergedIdInDao
import com.grayvines.roche.data.local.getLiveLinkedComponentSiblingIds
import com.grayvines.roche.data.local.listSatisfiedRebroadcastIds
import com.grayvines.roche.data.local.listSatisfyingRebroadcastIds
import com.grayvines.roche.data.local.removeEntryFromUpNextInTx

private const val INBOX_STATE_DISMISSED = "dismissed"
private const val INBOX_STATE_UNREAD = "unread"

internal suspend fun logGroupAwareCompletionInTx(
    dao: RocheDao,
    catalog: CatalogStore,
    itemId: String,
    nowIso: String,
    nodeId: String,
    skipIfDirectTerminalLog: Boolean = false,
): String? {
    val resolvedId = followMergedIdInDao(dao, itemId) ?: itemId
    val siblingIds = dao.getLiveLinkedComponentSiblingIds(resolvedId)
    val satisfyingRebIds = dao.listSatisfyingRebroadcastIds(resolvedId)
    val groupAlreadyConsumed =
        siblingIds.any { dao.hasConsumedLogForEntry(it) } ||
            satisfyingRebIds.any { dao.hasConsumedLogForEntry(it) }
    val completedId =
        when {
            groupAlreadyConsumed ->
                completeAlreadyConsumedSiblingInTx(dao, resolvedId, nowIso, nodeId)
            skipIfDirectTerminalLog ->
                catalog.logCompletionIfUnloggedInTx(resolvedId, nowIso, nodeId)
            else -> catalog.logFeedItemCompletionInTx(resolvedId, nowIso, nodeId)
        }
    if (completedId != null) {
        val satisfiedRebIds = dao.listSatisfiedRebroadcastIds(resolvedId)
        for (sibId in siblingIds) {
            removeFromWantQueuesInDao(dao, sibId, nowIso, nodeId)
            dao.removeEntryFromUpNextInTx(sibId, nowIso, nodeId)
        }
        for (rebId in satisfiedRebIds) {
            removeFromWantQueuesInDao(dao, rebId, nowIso, nodeId)
            dao.removeEntryFromUpNextInTx(rebId, nowIso, nodeId)
        }
    }
    return completedId
}

internal suspend fun pruneSatisfiedRebroadcastQueuesInTx(
    dao: RocheDao,
    itemId: String,
    nowIso: String,
    nodeId: String,
) {
    val resolvedId = followMergedIdInDao(dao, itemId) ?: itemId
    for (rebId in dao.listSatisfiedRebroadcastIds(resolvedId)) {
        removeFromWantQueuesInDao(dao, rebId, nowIso, nodeId)
        dao.removeEntryFromUpNextInTx(rebId, nowIso, nodeId)
    }
}

private suspend fun completeAlreadyConsumedSiblingInTx(
    dao: RocheDao,
    resolvedId: String,
    nowIso: String,
    nodeId: String,
): String {
    removeFromWantQueuesInDao(dao, resolvedId, nowIso, nodeId)
    dao.removeEntryFromUpNextInTx(resolvedId, nowIso, nodeId)
    return resolvedId
}

internal suspend fun clearGroupConsumedLogsInTx(
    dao: RocheDao,
    itemId: String,
    nowIso: String,
    nodeId: String,
): Pair<Int, Set<String>> {
    val resolvedId = followMergedIdInDao(dao, itemId) ?: itemId
    var totalDeleted = deleteConsumedLogsInDao(dao, resolvedId, nowIso, nodeId)
    val clearedSiblings = HashSet<String>()
    for (sibId in dao.getLiveLinkedComponentSiblingIds(resolvedId)) {
        val deleted = deleteConsumedLogsInDao(dao, sibId, nowIso, nodeId)
        if (deleted > 0) {
            totalDeleted += deleted
            clearedSiblings.add(sibId)
        }
    }
    return totalDeleted to clearedSiblings
}

internal suspend fun restoreDismissedLinkedSiblingsInTx(
    dao: RocheDao,
    itemId: String,
    resetProgressIds: Set<String>,
    nowIso: String,
    nodeId: String,
) {
    val resolvedId = followMergedIdInDao(dao, itemId) ?: itemId
    val targets = LinkedHashSet<String>()
    targets.addAll(dao.getLiveLinkedComponentSiblingIds(resolvedId))
    targets.addAll(dao.listSatisfyingRebroadcastIds(resolvedId))
    for (sibId in targets) {
        restoreSingleLinkedSiblingInTx(
            dao = dao,
            sibId = sibId,
            resetProgress = sibId in resetProgressIds,
            nowIso = nowIso,
            nodeId = nodeId,
        )
    }
}

private suspend fun restoreSingleLinkedSiblingInTx(
    dao: RocheDao,
    sibId: String,
    resetProgress: Boolean,
    nowIso: String,
    nodeId: String,
) {
    val state = dao.getEntryStateById(sibId) ?: return
    val isDismissed = state.inboxState.equals(INBOX_STATE_DISMISSED, ignoreCase = true)
    val needsProgressReset = resetProgress && (state.progress > 0.0 || state.readAt != null)
    if (!isDismissed && !needsProgressReset) return
    val isSyncable = dao.getEntryById(sibId)?.url?.let(::isSyncableItemUrl) != false
    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
    dao.upsertEntryState(
        state.copy(
            inboxState = if (isDismissed) INBOX_STATE_UNREAD else state.inboxState,
            readAt = if (isDismissed || resetProgress) null else state.readAt,
            progress = if (resetProgress) 0.0 else state.progress,
            interactionUpdatedAt = nowIso,
            updatedAt = nowIso,
            hlc = hlc,
            isLocalDirty = isSyncable || state.isLocalDirty,
        )
    )
    if (isDismissed) {
        dao.clearBoardDismissalsInTx(sibId, nowIso, nodeId)
    }
}
