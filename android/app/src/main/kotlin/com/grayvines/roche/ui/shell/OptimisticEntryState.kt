package com.grayvines.roche.ui.shell

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.HlcClock
import com.grayvines.roche.core.clampNonFinishEpubProgress
import com.grayvines.roche.core.extractEpubPosition
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.core.writeEpubPositionIntoMetadata
import com.grayvines.roche.data.ArchiveRevisionStamp
import com.grayvines.roche.data.ArchiveStateSnapshot
import com.grayvines.roche.data.ShellUnreadSnapshot
import com.grayvines.roche.data.computeRequiredArchiveStamp
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.components.formatIntegerCount
import uniffi.roche_core.EpubReadingPosition

internal const val STATUS_DISMISSING = "Dismissing…"
internal const val STATUS_RESTORING = "Restoring…"
private const val FULL_READ_PROGRESS = 1.0
private val NOOP_SUSPEND_OP: suspend () -> Unit = {}

internal data class OptimisticEntryTriagePatch(
    val status: ItemStatus,
    val isFinished: Boolean = false,
    val isDeleted: Boolean = false,
    val wasVisibleUnreadInInbox: Boolean = false,
    val isVisibleInGlobalInbox: Boolean = false,
    val knownVisibility: Boolean = true,
    val persistedBefore: InboxEntry? = null,
    val readProgressOverride: Double? = null,
    val metadataJsonOverride: String? = null,
) {
    val isDismissed: Boolean
        get() = !isDeleted && status == ItemStatus.ARCHIVED && !isFinished

    val isNew: Boolean
        get() = !isDeleted && status == ItemStatus.UNREAD && !isFinished

    val shouldCountAsVisibleInboxUnread: Boolean
        get() = isNew && isVisibleInGlobalInbox

    fun applyTo(entry: InboxEntry): InboxEntry =
        entry.copy(
            status = status,
            isFinished = isFinished,
            readProgress =
                readProgressOverride
                    ?: if (!isFinished && entry.isFinished) 0.0 else entry.readProgress,
            metadataJson = metadataJsonOverride ?: entry.metadataJson,
        )
}

internal fun buildOptimisticTriagePatch(
    entry: InboxEntry?,
    status: ItemStatus,
    isFinished: Boolean = false,
    isDeleted: Boolean = false,
    previousPatch: OptimisticEntryTriagePatch? = null,
    readProgressOverride: Double? = null,
    metadataJsonOverride: String? = previousPatch?.metadataJsonOverride,
): OptimisticEntryTriagePatch {
    val knownVisibility = entry != null || previousPatch?.knownVisibility == true
    val isVisibleGlobal =
        entry?.let {
            it.visibleInFeedInbox && !it.isShadowedInGlobalInbox && !it.isShadowedByNewerRebroadcast
        } ?: previousPatch?.isVisibleInGlobalInbox ?: false
    val wasVisibleUnread =
        previousPatch?.wasVisibleUnreadInInbox ?: (isVisibleGlobal && entry?.isNew == true)
    return OptimisticEntryTriagePatch(
        status = status,
        isFinished = isFinished,
        isDeleted = isDeleted,
        wasVisibleUnreadInInbox = wasVisibleUnread,
        isVisibleInGlobalInbox = isVisibleGlobal,
        knownVisibility = knownVisibility,
        persistedBefore = previousPatch?.persistedBefore ?: entry,
        readProgressOverride = readProgressOverride,
        metadataJsonOverride = metadataJsonOverride,
    )
}

internal fun applyOptimisticEntryOverlays(
    entries: List<InboxEntry>,
    optimisticFavorites: Map<String, Boolean>,
    optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
): List<InboxEntry> {
    if (optimisticFavorites.isEmpty() && optimisticArchives.isEmpty()) return entries
    var anyChanged = false
    val result = ArrayList<InboxEntry>(entries.size)
    for (entry in entries) {
        val archivePatch = optimisticArchives[entry.id]
        if (archivePatch?.isDeleted == true) {
            anyChanged = true
            continue
        }
        val mapped = applySingleEntryOverlays(entry, archivePatch, optimisticFavorites[entry.id])
        if (mapped !== entry) {
            anyChanged = true
        }
        result.add(mapped)
    }
    return if (anyChanged) result else entries
}

internal fun applyOptimisticEntryOverlaysById(
    entryById: Map<String, InboxEntry>,
    optimisticFavorites: Map<String, Boolean>,
    optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
): Map<String, InboxEntry> {
    if (optimisticFavorites.isEmpty() && optimisticArchives.isEmpty()) return entryById
    var anyChanged = false
    val result = HashMap<String, InboxEntry>(entryById.size)
    for ((id, entry) in entryById) {
        val archivePatch = optimisticArchives[id]
        if (archivePatch?.isDeleted == true) {
            anyChanged = true
            continue
        }
        val mapped = applySingleEntryOverlays(entry, archivePatch, optimisticFavorites[id])
        if (mapped !== entry) {
            anyChanged = true
        }
        result[id] = mapped
    }
    return if (anyChanged) result else entryById
}

internal fun applySingleEntryOverlays(
    entry: InboxEntry,
    archivePatch: OptimisticEntryTriagePatch?,
    optimisticFavorite: Boolean?,
): InboxEntry {
    var mapped = entry
    if (archivePatch != null) {
        val patched = archivePatch.applyTo(mapped)
        if (patched != mapped) {
            mapped = patched
        }
    }
    if (optimisticFavorite != null && optimisticFavorite != mapped.isFavorite) {
        mapped = mapped.copy(isFavorite = optimisticFavorite)
    }
    return mapped
}

internal fun computeEffectiveShellUnreadCount(
    snapshot: ShellUnreadSnapshot?,
    optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
): Int? {
    val base = snapshot ?: return null
    if (optimisticArchives.isEmpty()) return base.count
    var delta = 0
    for ((id, patch) in optimisticArchives) {
        if (!patch.knownVisibility) continue
        val countedInSnapshot =
            if (id in base.queriedIds) {
                id in base.countedVisibleUnreadIds
            } else {
                patch.wasVisibleUnreadInInbox
            }
        val shouldCount = patch.shouldCountAsVisibleInboxUnread
        if (countedInSnapshot && !shouldCount) {
            delta--
        } else if (!countedInSnapshot && shouldCount) {
            delta++
        }
    }
    return (base.count + delta).coerceAtLeast(0)
}

internal fun sortInboxEntriesChronologically(entries: List<InboxEntry>): List<InboxEntry> =
    entries.sortedWith(
        compareByDescending<InboxEntry> { it.publishedAt ?: it.createdAt }
            .thenByDescending { it.id }
    )

internal fun dismissSheetImmediatelyForMutation(host: MainViewModel, action: MainAction.Mutation) {
    val transform = resolveImmediateModalCloseTransform(action) ?: return
    host.updateActiveModal(transform)
}

private fun resolveImmediateModalCloseTransform(
    action: MainAction.Mutation
): ((ActiveModalSheet?) -> ActiveModalSheet?)? =
    resolveEntryModalCloseTransform(action)
        ?: resolveFeedModalCloseTransform(action)
        ?: resolveCatalogModalCloseTransform(action)
        ?: resolveBoardModalCloseTransform(action)

private fun resolveEntryModalCloseTransform(
    action: MainAction.Mutation
): ((ActiveModalSheet?) -> ActiveModalSheet?)? =
    resolveEntryTriageModalCloseTransform(action)
        ?: resolveEntryQueueOrMediaModalCloseTransform(action)

private fun resolveEntryTriageModalCloseTransform(
    action: MainAction.Mutation
): ((ActiveModalSheet?) -> ActiveModalSheet?)? =
    when (action) {
        is MainAction.ToggleArchive -> { modal ->
            modal.clearEntryContextIfMatching(action.entry.id)
        }
        is MainAction.DeleteEntry -> { modal ->
            modal.clearEntryContextIfMatching(action.entryId)
        }
        is MainAction.MarkFeedEntryFinished -> { modal ->
            modal.clearEntryContextIfMatching(action.entryId)
        }
        is MainAction.UnfinishFeedEntry -> { modal ->
            modal.clearEntryContextIfMatching(action.entryId)
        }
        is MainAction.ToggleWantToRead -> { modal ->
            modal.clearEntryContextIfMatching(action.entryId)
        }
        is MainAction.SplitEntryFromGroup -> { modal ->
            modal.clearEntryContextIfMatching(action.entryId)
        }
        is MainAction.LinkEntries -> { modal ->
            modal.clearLinkEntryIfMatching(action.entryId)
        }
        is MainAction.LinkRebroadcastEntries -> { modal ->
            modal.clearLinkEntryIfMatching(action.entryId)
        }
        else -> null
    }

private fun resolveEntryQueueOrMediaModalCloseTransform(
    action: MainAction.Mutation
): ((ActiveModalSheet?) -> ActiveModalSheet?)? =
    when (action) {
        is MainAction.ToggleQueueMembership -> { modal ->
            modal.clearEntryContextIfMatching(action.entryId)
        }
        is MainAction.AddToQueue -> { modal ->
            modal.clearEntryContextIfMatching(action.entryId)
        }
        is MainAction.RemoveFromQueue -> { modal ->
            modal.clearEntryContextIfMatching(action.entryId)
        }
        is MainAction.PlayAudioEntry -> { modal ->
            modal.clearEntryContextIfMatching(action.entryId)
        }
        is MainAction.QueueVideoOnSmartTube -> { modal ->
            action.entryId?.let { modal.clearEntryContextIfMatching(it) }
                ?: modal.clearEntryContext()
        }
        else -> null
    }

private fun resolveFeedModalCloseTransform(
    action: MainAction.Mutation
): ((ActiveModalSheet?) -> ActiveModalSheet?)? =
    when (action) {
        is MainAction.ArchiveFeedUnread -> { modal ->
            modal.clearFeedContextIfMatching(action.feedId)
        }
        is MainAction.ToggleFeedArchive -> { modal ->
            modal.clearFeedContextIfMatching(action.feedId)
        }
        is MainAction.DeleteFeed -> { modal ->
            modal.clearFeedContextIfMatching(action.feedId)
        }
        else -> null
    }

private fun resolveCatalogModalCloseTransform(
    action: MainAction.Mutation
): ((ActiveModalSheet?) -> ActiveModalSheet?)? =
    when (action) {
        is MainAction.ToggleCatalogStar -> { modal ->
            modal.clearCatalogContextIfMatching(action.entryId)
        }
        is MainAction.ToggleCatalogWant -> { modal ->
            modal.clearCatalogContextIfMatching(action.entryId)
        }
        is MainAction.AddCatalogEntryToList -> { modal ->
            modal.clearCatalogContextIfMatching(action.entryId)
        }
        is MainAction.MoveCatalogEntryToList -> { modal ->
            modal.clearCatalogContextIfMatching(action.entryId)
        }
        is MainAction.CreateCustomListWithEntry ->
            if (action.title.isNotBlank()) {
                { modal -> modal.clearCatalogContextIfMatching(action.entryId) }
            } else {
                null
            }
        is MainAction.RemoveWantEntry -> { modal ->
            modal.clearCatalogContextIfMatching(action.entryId)
        }
        is MainAction.CompleteWantEntry -> { modal ->
            modal.clearCatalogContextIfMatching(action.entryId)
        }
        is MainAction.ConfirmFinishDraw -> { modal ->
            modal.clearDrawNoteIfMatching(action.collectionId)
        }
        is MainAction.ConfirmAbandonDraw -> { modal ->
            modal.clearDrawNoteIfMatching(action.collectionId)
        }
        else -> null
    }

private fun resolveBoardModalCloseTransform(
    action: MainAction.Mutation
): ((ActiveModalSheet?) -> ActiveModalSheet?)? =
    when (action) {
        is MainAction.DismissBoardItem -> { modal ->
            modal.clearBoardContextIfMatching(action.boardId, action.externalId)
        }
        is MainAction.UndismissBoardItem -> { modal ->
            modal.clearBoardContextIfMatching(action.boardId, action.externalId)
        }
        is MainAction.ToggleBoardItemStar -> { modal ->
            modal.clearBoardContextIfMatching(action.boardId, action.externalId)
        }
        is MainAction.ToggleBoardItemQueue -> { modal ->
            modal.clearBoardContextIfMatching(action.boardId, action.externalId)
        }
        is MainAction.FinishBoardItem -> { modal ->
            modal.clearBoardContextIfMatching(action.boardId, action.externalId)
        }
        is MainAction.UnfinishBoardItem -> { modal ->
            modal.clearBoardContextIfMatching(action.boardId, action.externalId)
        }
        is MainAction.PromoteBoardItemToList -> { modal ->
            modal.clearBoardContextIfMatching(action.boardId, action.externalId)
        }
        else -> null
    }

internal fun closeActiveUiForRemovedEntryOnFrame1(
    host: MainViewModel,
    entryId: String,
    stopActivePlayer: Boolean,
    closeCatalogDetail: Boolean = false,
) {
    val stoppingPlayer =
        stopActivePlayer && host.playerController.state.value.currentEntryId == entryId
    if (stoppingPlayer) {
        host.playerController.stopAndClear()
        host.navController.closeFullscreenPlayer()
    }
    val wasOpenReader = host.navController.current().selectedReaderEntryId == entryId
    host.readerFeature.clearIfEntryMatches(entryId)
    host.navController.closeReaderIfMatches(entryId)
    if (closeCatalogDetail) {
        host.navController.pruneMissing(missingCatalogDetailIds = setOf(entryId))
    }
    if (wasOpenReader) {
        syncReaderFeatureWithBackStackForHost(host)
    }
    host.updateActiveModal { modal ->
        modal.clearForRemovedEntries(setOf(entryId), clearingActivePlayer = stoppingPlayer)
    }
}

internal fun resolveDismissSnackbarLabel(
    entry: InboxEntry,
    targetDismiss: Boolean,
    wasFinished: Boolean,
): String =
    when {
        !entry.inFeedInbox && targetDismiss -> "Dismissed from Queue"
        !entry.inFeedInbox -> "Restored to Queue"
        targetDismiss && wasFinished -> "Dismissed · Removed from Diary"
        targetDismiss -> "Dismissed"
        else -> "Marked new"
    }

internal fun prepareOptimisticToggleArchiveOp(
    host: MainViewModel,
    coordinator: OptimisticStampTracker<OptimisticEntryTriagePatch>,
    entry: InboxEntry,
): suspend () -> Unit {
    val currentPatch = host.currentTransientState().optimisticArchives[entry.id]
    val persistedBase =
        if (currentPatch != null) {
            currentPatch.persistedBefore ?: host.peekCachedEntry(entry.id) ?: entry
        } else {
            host.repository.domainStreams.recentEntries.record(listOf(entry))
            entry
        }
    val effectiveEntry = currentPatch?.applyTo(persistedBase) ?: persistedBase
    val targetDismiss = !effectiveEntry.isDismissed
    val targetPatch =
        buildOptimisticTriagePatch(
            entry = persistedBase,
            status = if (targetDismiss) ItemStatus.ARCHIVED else ItemStatus.UNREAD,
            isFinished = false,
            isDeleted = false,
            previousPatch = currentPatch,
        )
    val opId = coordinator.begin(entry.id)
    closeActiveUiForRemovedEntryOnFrame1(host, entry.id, stopActivePlayer = targetDismiss)
    val label =
        resolveDismissSnackbarLabel(effectiveEntry, targetDismiss, effectiveEntry.isFinished)
    val initialUndoKind =
        UndoActionKind.RestoreEntryArchive(
            itemId = entry.id,
            previousStatus = effectiveEntry.status,
            previousReadAt = effectiveEntry.readAt,
            wasFinished = effectiveEntry.isFinished,
            previousProgress = effectiveEntry.readProgress,
        )
    host.updateTransient { current ->
        current.copy(
            optimisticArchives = current.optimisticArchives + (entry.id to targetPatch),
            statusBanner = null,
            messageSequence = current.messageSequence + 1,
            undoEvent =
                UndoActionEvent(
                    message =
                        "$label · ${stripInlineMathDelimiters(entry.title).take(SNACKBAR_TITLE_LIMIT)}",
                    kind = initialUndoKind,
                ),
        )
    }
    return {
        executeOptimisticToggleArchive(
            host = host,
            coordinator = coordinator,
            opId = opId,
            entry = entry,
            targetDismiss = targetDismiss,
            targetPatch = targetPatch,
            initialUndoKind = initialUndoKind,
        )
    }
}

private suspend fun executeOptimisticToggleArchive(
    host: MainViewModel,
    coordinator: OptimisticStampTracker<OptimisticEntryTriagePatch>,
    opId: Long,
    entry: InboxEntry,
    targetDismiss: Boolean,
    targetPatch: OptimisticEntryTriagePatch,
    initialUndoKind: UndoActionKind.RestoreEntryArchive,
) {
    runLockedOptimisticEntryOp(coordinator, entry.id, opId, targetPatch) {
        val dao = host.repository.domainStreams.dao
        val stampBefore = dao.getRepositoryStamp()
        var forceClear = false
        var requiredStamp = ArchiveRevisionStamp.ZERO
        runSuspendCatching {
            val snapshot =
                host.repository.inbox.setArchiveStateWithSnapshot(
                    itemId = entry.id,
                    archived = targetDismiss,
                )
            if (snapshot == null) {
                forceClear = !coordinator.hasPendingRequiredStamp(entry.id)
                clearStaleArchiveUndo(host, initialUndoKind)
            } else {
                requiredStamp = computeRequiredArchiveStamp(stampBefore, dao.getRepositoryStamp())
                patchEntryCachesAfterCommit(host, entry.id, targetPatch::applyTo)
                onToggleArchiveCommitted(
                    host = host,
                    coordinator = coordinator,
                    opId = opId,
                    entry = entry,
                    targetDismiss = targetDismiss,
                    targetPatch = targetPatch,
                    initialUndoKind = initialUndoKind,
                    snapshot = snapshot,
                )
            }
        }
            .onFailure { err ->
                forceClear = true
                clearStaleArchiveUndo(host, initialUndoKind)
                host.showStatusMessage("Could not update entry (${err.message ?: "error"})")
            }
        forceClear to requiredStamp
    }
}

private suspend fun onToggleArchiveCommitted(
    host: MainViewModel,
    coordinator: OptimisticStampTracker<OptimisticEntryTriagePatch>,
    opId: Long,
    entry: InboxEntry,
    targetDismiss: Boolean,
    targetPatch: OptimisticEntryTriagePatch,
    initialUndoKind: UndoActionKind.RestoreEntryArchive,
    snapshot: ArchiveStateSnapshot,
) {
    val relatedIds = collectRelatedArchiveIds(host, entry.id, targetDismiss)
    patchRelatedArchiveCaches(host, relatedIds, targetDismiss)
    if (targetDismiss && coordinator.isCurrentTarget(entry.id, opId)) {
        host.cleanupRemovedEntries(
            removedIds = relatedIds + entry.id,
            evictFromAudioQueue = true,
            evictFromRecentCache = false,
            closeUiForIds = relatedIds,
        )
    }
    if (coordinator.isCurrentTarget(entry.id, opId)) {
        reconcileArchiveUndoSnapshot(host, entry, targetDismiss, initialUndoKind, snapshot)
    }
}

private suspend fun collectRelatedArchiveIds(
    host: MainViewModel,
    entryId: String,
    targetDismiss: Boolean,
): Set<String> {
    val simulcastSiblings = host.repository.simulcast.getLiveLinkedSiblingIds(entryId).toSet()
    val rebroadcastRelated =
        if (targetDismiss) {
            host.repository.rebroadcast.getSatisfiedRebroadcastIds(entryId)
        } else {
            host.repository.rebroadcast.getSatisfyingRebroadcastIds(entryId)
        }
    return simulcastSiblings + rebroadcastRelated
}

private fun patchRelatedArchiveCaches(
    host: MainViewModel,
    relatedIds: Set<String>,
    targetDismiss: Boolean,
) {
    if (relatedIds.isEmpty()) return
    if (targetDismiss) {
        patchEntryCachesForIds(host, relatedIds) { sib ->
            if (sib.isNew) sib.copy(status = ItemStatus.ARCHIVED) else sib
        }
    } else {
        patchEntryCachesForIds(host, relatedIds) { sib ->
            if (sib.isDismissed) sib.copy(status = ItemStatus.UNREAD, readAt = null) else sib
        }
    }
}

private fun clearStaleArchiveUndo(
    host: MainViewModel,
    initialUndoKind: UndoActionKind.RestoreEntryArchive,
) {
    host.clearUndoEventIfMatching { it == initialUndoKind }
}

private fun reconcileArchiveUndoSnapshot(
    host: MainViewModel,
    entry: InboxEntry,
    targetDismiss: Boolean,
    initialUndoKind: UndoActionKind.RestoreEntryArchive,
    snapshot: ArchiveStateSnapshot,
) {
    val authoritativeKind =
        UndoActionKind.RestoreEntryArchive(
            itemId = entry.id,
            previousStatus = snapshot.previousStatus,
            previousReadAt = snapshot.previousReadAt,
            wasFinished = snapshot.wasFinished,
            previousProgress = snapshot.previousProgress,
        )
    if (authoritativeKind == initialUndoKind) return
    val updatedLabel = resolveDismissSnackbarLabel(entry, targetDismiss, snapshot.wasFinished)
    host.updateTransient { current ->
        if (current.undoEvent?.kind == initialUndoKind) {
            current.copy(
                undoEvent =
                    UndoActionEvent(
                        message =
                            "$updatedLabel · ${stripInlineMathDelimiters(entry.title).take(SNACKBAR_TITLE_LIMIT)}",
                        kind = authoritativeKind,
                    )
            )
        } else {
            current
        }
    }
}

internal fun prepareOptimisticArchiveUndoOp(
    host: MainViewModel,
    coordinator: OptimisticStampTracker<OptimisticEntryTriagePatch>,
): (suspend () -> Unit)? {
    var claimed: UndoActionKind.RestoreEntryArchive? = null
    host.updateTransient { current ->
        val pending = current.undoEvent?.kind as? UndoActionKind.RestoreEntryArchive
        if (pending != null) {
            claimed = pending
            current.copy(undoEvent = null)
        } else {
            claimed = null
            current
        }
    }
    val pending = claimed ?: return null
    val startedSeq = host.currentTransientState().messageSequence
    val cachedEntry = host.peekCachedEntry(pending.itemId)
    val previousPatch = host.currentTransientState().optimisticArchives[pending.itemId]
    val restorePatch =
        buildOptimisticTriagePatch(
            entry = cachedEntry,
            status = pending.previousStatus,
            isFinished = pending.wasFinished,
            isDeleted = false,
            previousPatch = previousPatch,
        )
    val opId = coordinator.begin(pending.itemId)
    host.updateTransient { current ->
        current.copy(
            optimisticArchives = current.optimisticArchives + (pending.itemId to restorePatch)
        )
    }
    return {
        executeOptimisticArchiveUndo(host, coordinator, opId, startedSeq, pending, restorePatch)
    }
}

private suspend fun executeOptimisticArchiveUndo(
    host: MainViewModel,
    coordinator: OptimisticStampTracker<OptimisticEntryTriagePatch>,
    opId: Long,
    startedSeq: Long,
    pending: UndoActionKind.RestoreEntryArchive,
    restorePatch: OptimisticEntryTriagePatch,
) {
    runLockedOptimisticEntryOp(coordinator, pending.itemId, opId, restorePatch) {
        val dao = host.repository.domainStreams.dao
        val stampBefore = dao.getRepositoryStamp()
        var forceClear = false
        var requiredStamp = ArchiveRevisionStamp.ZERO
        runSuspendCatching {
            val updated =
                host.repository.inbox.restoreStatus(
                    itemId = pending.itemId,
                    status = pending.previousStatus,
                    readAt = pending.previousReadAt,
                    wasFinished = pending.wasFinished,
                    previousProgress = pending.previousProgress,
                )
            if (!updated) {
                forceClear = !coordinator.hasPendingRequiredStamp(pending.itemId)
            } else {
                requiredStamp = computeRequiredArchiveStamp(stampBefore, dao.getRepositoryStamp())
                patchRestoredSingleEntryCaches(host, pending)
                if (coordinator.isCurrentTarget(pending.itemId, opId)) {
                    host.showCompletionStatusIfNoNewerUndo("Restored entry", startedSeq)
                }
            }
        }
            .onFailure { err ->
                forceClear = true
                host.showStatusMessage("Could not undo (${err.message ?: "error"})")
            }
        forceClear to requiredStamp
    }
}

private suspend fun patchRestoredSingleEntryCaches(
    host: MainViewModel,
    pending: UndoActionKind.RestoreEntryArchive,
) {
    patchEntryCachesAfterCommit(host, pending.itemId) { cached ->
        cached.copy(
            status = pending.previousStatus,
            readAt = pending.previousReadAt,
            isFinished = pending.wasFinished,
            readProgress = pending.previousProgress,
        )
    }
    if (!pending.wasFinished && pending.previousStatus == ItemStatus.UNREAD) {
        val relatedIds = collectRelatedArchiveIds(host, pending.itemId, targetDismiss = false)
        patchRelatedArchiveCaches(host, relatedIds, targetDismiss = false)
    }
}

internal fun prepareOptimisticBatchArchiveUndoOp(host: MainViewModel): (suspend () -> Unit)? {
    var claimed: UndoActionKind.RestoreBatchArchive? = null
    var startedSeq = 0L
    host.updateTransient { current ->
        val pending = current.undoEvent?.kind as? UndoActionKind.RestoreBatchArchive
        if (pending != null) {
            val nextSeq = current.messageSequence + 1
            claimed = pending
            startedSeq = nextSeq
            current.copy(
                undoEvent = null,
                statusBanner = STATUS_RESTORING,
                messageSequence = nextSeq,
            )
        } else {
            claimed = null
            current
        }
    }
    val pending = claimed ?: return null
    return {
        runSuspendCatching {
            val restoredCount =
                host.repository.inbox.restoreArchiveSnapshots(pending.batchSnapshots)
            if (restoredCount > 0) {
                patchRestoredBatchCaches(host, pending.batchSnapshots)
            }
            val msg =
                if (restoredCount > 0) {
                    "Restored ${formatIntegerCount(restoredCount)} ${entryCountNoun(restoredCount)}"
                } else {
                    "No dismissed entries to restore"
                }
            host.showCompletionStatusIfNoNewerUndo(msg, startedSeq)
        }
            .onFailure { err ->
                host.showStatusMessage("Could not undo (${err.message ?: "error"})")
            }
    }
}

private suspend fun patchRestoredBatchCaches(
    host: MainViewModel,
    snapshots: List<ArchiveStateSnapshot>,
) {
    val byId = snapshots.associateBy { it.itemId }
    val siblingIds =
        host.repository.simulcast.getDirectLiveLinkedSiblingIdsForEntries(byId.keys).toSet() +
            host.repository.rebroadcast.getSatisfyingRebroadcastIdsForEntries(byId.keys)
    for ((id, snap) in byId) {
        patchEntryCachesAfterCommit(host, id) { cached ->
            if (cached.isDismissed) {
                cached.copy(status = ItemStatus.UNREAD, readAt = snap.previousReadAt)
            } else {
                cached
            }
        }
    }
    if (siblingIds.isNotEmpty()) {
        patchEntryCachesForIds(host, siblingIds) { sib ->
            if (sib.isDismissed) sib.copy(status = ItemStatus.UNREAD, readAt = null) else sib
        }
    }
}

internal fun prepareOptimisticDeleteEntryOp(
    host: MainViewModel,
    coordinator: OptimisticStampTracker<OptimisticEntryTriagePatch>,
    entryId: String,
): suspend () -> Unit {
    val cachedEntry = host.peekCachedEntry(entryId)
    val previousPatch = host.currentTransientState().optimisticArchives[entryId]
    val deletePatch =
        buildOptimisticTriagePatch(
            entry = cachedEntry,
            status = ItemStatus.ARCHIVED,
            isFinished = false,
            isDeleted = true,
            previousPatch = previousPatch,
        )
    val opId = coordinator.begin(entryId)
    closeActiveUiForRemovedEntryOnFrame1(
        host = host,
        entryId = entryId,
        stopActivePlayer = true,
        closeCatalogDetail = true,
    )
    host.updateTransient { current ->
        current.copy(
            optimisticArchives = current.optimisticArchives + (entryId to deletePatch),
            undoEvent = current.undoEvent?.takeUnless { it.itemId == entryId },
        )
    }
    val startedSeq = host.currentTransientState().messageSequence
    return {
        executeOptimisticDeleteEntry(host, coordinator, opId, startedSeq, entryId, deletePatch)
    }
}

private suspend fun executeOptimisticDeleteEntry(
    host: MainViewModel,
    coordinator: OptimisticStampTracker<OptimisticEntryTriagePatch>,
    opId: Long,
    startedSeq: Long,
    entryId: String,
    deletePatch: OptimisticEntryTriagePatch,
) {
    runLockedOptimisticEntryOp(coordinator, entryId, opId, deletePatch) {
        val dao = host.repository.domainStreams.dao
        val stampBefore = dao.getRepositoryStamp()
        var forceClear = false
        var requiredStamp = ArchiveRevisionStamp.ZERO
        host.repository.inbox
            .deleteItem(entryId)
            .onSuccess { title ->
                requiredStamp = computeRequiredArchiveStamp(stampBefore, dao.getRepositoryStamp())
                host.cleanupRemovedEntries(
                    removedIds = setOf(entryId),
                    evictFromRecentCache = true,
                    closeCatalogDetail = true,
                )
                if (coordinator.isCurrentTarget(entryId, opId)) {
                    val cleanTitle = stripInlineMathDelimiters(title).take(SNACKBAR_TITLE_LIMIT)
                    host.showCompletionStatusIfNoNewerUndo("Deleted \"$cleanTitle\"", startedSeq)
                }
            }
            .onFailure { error ->
                forceClear = true
                host.showStatusMessage("Delete failed (${error.message ?: "error"})")
            }
        forceClear to requiredStamp
    }
}

internal fun prepareOptimisticFinishOp(
    host: MainViewModel,
    coordinator: OptimisticStampTracker<OptimisticEntryTriagePatch>,
    entryId: String,
    executePersisted: suspend (isStillCurrent: () -> Boolean, startedSeq: Long) -> Boolean,
): suspend () -> Unit {
    val cachedEntry = host.peekCachedEntry(entryId)
    val previousPatch = host.currentTransientState().optimisticArchives[entryId]
    val finishPatch =
        buildOptimisticTriagePatch(
            entry = cachedEntry,
            status = ItemStatus.ARCHIVED,
            isFinished = true,
            isDeleted = false,
            previousPatch = previousPatch,
        )
    val opId = coordinator.begin(entryId)
    closeActiveUiForRemovedEntryOnFrame1(host, entryId, stopActivePlayer = true)
    host.updateTransient { current ->
        current.copy(
            optimisticArchives = current.optimisticArchives + (entryId to finishPatch),
            undoEvent = current.undoEvent?.takeUnless { it.itemId == entryId },
        )
    }
    val startedSeq = host.currentTransientState().messageSequence
    return {
        executeOptimisticFinishOrUnfinish(
            host = host,
            coordinator = coordinator,
            opId = opId,
            startedSeq = startedSeq,
            entryId = entryId,
            patch = finishPatch,
            errorPrefix = "Could not mark finished",
            executePersisted = executePersisted,
        )
    }
}

internal fun prepareOptimisticUnfinishOp(
    host: MainViewModel,
    coordinator: OptimisticStampTracker<OptimisticEntryTriagePatch>,
    entryId: String,
    executePersisted: suspend (isStillCurrent: () -> Boolean, startedSeq: Long) -> Boolean,
): suspend () -> Unit {
    val cachedEntry = host.peekCachedEntry(entryId)
    val previousPatch = host.currentTransientState().optimisticArchives[entryId]
    val baseMetadataJson =
        previousPatch?.metadataJsonOverride
            ?: cachedEntry?.metadataJson
            ?: previousPatch?.persistedBefore?.metadataJson
    val unfinishMetadataJson =
        extractEpubPosition(baseMetadataJson)?.let {
            buildOptimisticEpubMetadataJson(
                baseMetadataJson = baseMetadataJson,
                position = EpubReadingPosition(0u, 0.0, null, null),
            )
        }
    val unfinishPatch =
        buildOptimisticTriagePatch(
            entry = cachedEntry,
            status = ItemStatus.UNREAD,
            isFinished = false,
            isDeleted = false,
            previousPatch = previousPatch,
            readProgressOverride = 0.0,
            metadataJsonOverride = unfinishMetadataJson,
        )
    val opId = coordinator.begin(entryId)
    host.updateTransient { current ->
        current.copy(
            optimisticArchives = current.optimisticArchives + (entryId to unfinishPatch),
            undoEvent = current.undoEvent?.takeUnless { it.itemId == entryId },
        )
    }
    val startedSeq = host.currentTransientState().messageSequence
    return {
        executeOptimisticFinishOrUnfinish(
            host = host,
            coordinator = coordinator,
            opId = opId,
            startedSeq = startedSeq,
            entryId = entryId,
            patch = unfinishPatch,
            errorPrefix = "Could not undo finished",
            executePersisted = executePersisted,
        )
    }
}

private fun buildOptimisticEpubMetadataJson(
    baseMetadataJson: String?,
    position: EpubReadingPosition,
): String? {
    val existingHlc = extractEpubPosition(baseMetadataJson)?.updatedHlc
    val optimisticHlc = HlcClock(DEFAULT_LOCAL_HLC_NODE, existingHlc).tick().encode()
    return writeEpubPositionIntoMetadata(
        metadataJson = baseMetadataJson,
        position = position,
        hlc = optimisticHlc,
    ) ?: baseMetadataJson
}

private fun buildOptimisticEpubProgressPatch(
    action: MainAction.UpdateEpubProgress,
    cachedEntry: InboxEntry?,
    previousPatch: OptimisticEntryTriagePatch?,
): OptimisticEntryTriagePatch {
    val targetProgress =
        if (action.markFinished) {
            FULL_READ_PROGRESS
        } else {
            clampNonFinishEpubProgress(action.overallProgress)
        }
    val nextStatus =
        if (action.markFinished) {
            ItemStatus.ARCHIVED
        } else {
            previousPatch?.status ?: cachedEntry?.status ?: ItemStatus.UNREAD
        }
    val nextFinished =
        if (action.markFinished) {
            true
        } else {
            previousPatch?.isFinished ?: cachedEntry?.isFinished ?: false
        }
    val baseMetadataJson =
        previousPatch?.metadataJsonOverride
            ?: cachedEntry?.metadataJson
            ?: previousPatch?.persistedBefore?.metadataJson
    val optimisticMetadataJson =
        buildOptimisticEpubMetadataJson(baseMetadataJson, action.epubPosition)
    return buildOptimisticTriagePatch(
        entry = cachedEntry,
        status = nextStatus,
        isFinished = nextFinished,
        isDeleted = false,
        previousPatch = previousPatch,
        readProgressOverride = targetProgress,
        metadataJsonOverride = optimisticMetadataJson,
    )
}

internal fun prepareOptimisticEpubProgressOp(
    host: MainViewModel,
    coordinator: OptimisticStampTracker<OptimisticEntryTriagePatch>,
    action: MainAction.UpdateEpubProgress,
): (suspend () -> Unit)? {
    val previousPatch = host.currentTransientState().optimisticArchives[action.entryId]
    if (previousPatch?.isDeleted == true) return NOOP_SUSPEND_OP
    val cachedEntry = host.peekCachedEntry(action.entryId)
    val missingBaseForNonFinish =
        !action.markFinished && cachedEntry == null && previousPatch == null
    if (missingBaseForNonFinish) return null
    val patch = buildOptimisticEpubProgressPatch(action, cachedEntry, previousPatch)
    val opId = coordinator.begin(action.entryId)
    host.updateTransient { current ->
        current.copy(optimisticArchives = current.optimisticArchives + (action.entryId to patch))
    }
    return { executeOptimisticEpubProgress(host, coordinator, opId, action, patch) }
}

private suspend fun executeOptimisticEpubProgress(
    host: MainViewModel,
    coordinator: OptimisticStampTracker<OptimisticEntryTriagePatch>,
    opId: Long,
    action: MainAction.UpdateEpubProgress,
    patch: OptimisticEntryTriagePatch,
) {
    runLockedOptimisticEntryOp(coordinator, action.entryId, opId, patch) {
        val dao = host.repository.domainStreams.dao
        val stampBefore = dao.getRepositoryStamp()
        var forceClear = false
        var requiredStamp = ArchiveRevisionStamp.ZERO
        runSuspendCatching { host.inboxReaderDelegate.executeUpdateEpubProgress(action) }
            .onSuccess {
                requiredStamp = computeRequiredArchiveStamp(stampBefore, dao.getRepositoryStamp())
                forceClear = requiredStamp == ArchiveRevisionStamp.ZERO
                val freshMeta = dao.getEntryById(action.entryId)?.metadataJson
                patchEntryCachesAfterCommit(host, action.entryId) { cached ->
                    val patched = patch.applyTo(cached)
                    if (freshMeta != null) patched.copy(metadataJson = freshMeta) else patched
                }
            }
            .onFailure { forceClear = true }
        forceClear to requiredStamp
    }
}

private suspend fun executeOptimisticFinishOrUnfinish(
    host: MainViewModel,
    coordinator: OptimisticStampTracker<OptimisticEntryTriagePatch>,
    opId: Long,
    startedSeq: Long,
    entryId: String,
    patch: OptimisticEntryTriagePatch,
    errorPrefix: String,
    executePersisted: suspend (isStillCurrent: () -> Boolean, startedSeq: Long) -> Boolean,
) {
    runLockedOptimisticEntryOp(coordinator, entryId, opId, patch) {
        val dao = host.repository.domainStreams.dao
        val stampBefore = dao.getRepositoryStamp()
        var forceClear = false
        var requiredStamp = ArchiveRevisionStamp.ZERO
        runSuspendCatching {
            executePersisted({ coordinator.isCurrentTarget(entryId, opId) }, startedSeq)
        }
            .onSuccess { updated ->
                if (!updated) {
                    forceClear = !coordinator.hasPendingRequiredStamp(entryId)
                } else {
                    requiredStamp =
                        computeRequiredArchiveStamp(stampBefore, dao.getRepositoryStamp())
                    val freshMeta = dao.getEntryById(entryId)?.metadataJson
                    patchEntryCachesAfterCommit(host, entryId) { cached ->
                        val patched = patch.applyTo(cached)
                        if (freshMeta != null) patched.copy(metadataJson = freshMeta) else patched
                    }
                }
            }
            .onFailure { err ->
                forceClear = true
                host.showStatusMessage("$errorPrefix (${err.message ?: "error"})")
            }
        forceClear to requiredStamp
    }
}

private suspend fun runLockedOptimisticEntryOp(
    coordinator: OptimisticStampTracker<OptimisticEntryTriagePatch>,
    entryId: String,
    opId: Long,
    expectedPatch: OptimisticEntryTriagePatch,
    body: suspend () -> Pair<Boolean, ArchiveRevisionStamp>,
) {
    var finished = false
    try {
        coordinator.withEntryLock(entryId) {
            var forceClear = true
            var requiredStamp = ArchiveRevisionStamp.ZERO
            try {
                val (fc, stamp) = body()
                forceClear = fc
                requiredStamp = stamp
            } finally {
                finished = true
                coordinator.finish(
                    entryId = entryId,
                    opId = opId,
                    expectedValue = expectedPatch,
                    forceClear = forceClear,
                    requiredStamp = requiredStamp,
                )
            }
        }
    } finally {
        if (!finished) {
            coordinator.finish(
                entryId = entryId,
                opId = opId,
                expectedValue = expectedPatch,
                forceClear = true,
                requiredStamp = ArchiveRevisionStamp.ZERO,
            )
        }
    }
}

internal fun prepareOptimisticMutationForHost(
    host: MainViewModel,
    action: MainAction.Mutation,
): (suspend () -> Unit)? =
    prepareOptimisticEntryMutationForHost(host, action)
        ?: prepareOptimisticBatchOrBoardMutationForHost(host, action)

private fun prepareOptimisticEntryMutationForHost(
    host: MainViewModel,
    action: MainAction.Mutation,
): (suspend () -> Unit)? =
    when (action) {
        is MainAction.ToggleStar ->
            host.resolveCurrentFavoriteState(action.entryId)?.let { currentFav ->
                host.inboxReaderDelegate.prepareOptimisticToggleStar(action.entryId, currentFav)
            }
        is MainAction.ToggleArchive ->
            host.inboxReaderDelegate.prepareOptimisticToggleArchive(action.entry)
        is MainAction.DeleteEntry ->
            host.inboxReaderDelegate.prepareOptimisticDeleteEntry(action.entryId)
        is MainAction.MarkFeedEntryFinished ->
            prepareOptimisticFinishForHost(host, action.entryId, action.rankImmediately)
        is MainAction.UnfinishFeedEntry ->
            host.inboxReaderDelegate.prepareOptimisticUnfinishFeed(action.entryId) {
                isStillCurrent,
                startedSeq ->
                host.catalogActionsDelegate.executeUnfinishFeedEntry(
                    entryId = action.entryId,
                    isStillCurrent = isStillCurrent,
                    startedSeq = startedSeq,
                )
            }
        is MainAction.UpdateEpubProgress ->
            host.inboxReaderDelegate.prepareOptimisticEpubProgress(action)
        is MainAction.CompleteWantEntry ->
            prepareOptimisticCompleteWantForHost(host, action.entryId, action.rankImmediately)
        else -> null
    }

private fun prepareOptimisticFinishForHost(
    host: MainViewModel,
    entryId: String,
    rankImmediately: Boolean,
): suspend () -> Unit =
    host.inboxReaderDelegate.prepareOptimisticMarkFeedFinished(entryId) { isStillCurrent, startedSeq
        ->
        host.catalogActionsDelegate.executeMarkFeedEntryFinished(
            entryId = entryId,
            rankImmediately = rankImmediately,
            alreadyClosedPrimaryOnFrame1 = true,
            isStillCurrent = isStillCurrent,
            startedSeq = startedSeq,
        )
    }

private fun prepareOptimisticCompleteWantForHost(
    host: MainViewModel,
    entryId: String,
    rankImmediately: Boolean,
): suspend () -> Unit =
    host.peekCachedEntry(entryId)?.let {
        host.inboxReaderDelegate.prepareOptimisticMarkFeedFinished(entryId) {
            isStillCurrent,
            startedSeq ->
            host.catalogActionsDelegate.executeCompleteWantEntry(
                entryId = entryId,
                rankImmediately = rankImmediately,
                alreadyClosedPrimaryOnFrame1 = true,
                isStillCurrent = isStillCurrent,
                startedSeq = startedSeq,
            )
        }
    }
        ?: {
            val startedSeq = host.currentTransientState().messageSequence
            host.inboxReaderDelegate.withArchiveEntryLock(entryId) {
                val finishedLive =
                    host.catalogActionsDelegate.executeCompleteWantEntry(
                        entryId = entryId,
                        rankImmediately = rankImmediately,
                        alreadyClosedPrimaryOnFrame1 = false,
                        isStillCurrent = { true },
                        startedSeq = startedSeq,
                    )
                if (finishedLive) {
                    patchEntryCachesAfterCommit(host, entryId) { cached ->
                        cached.copy(status = ItemStatus.ARCHIVED, isFinished = true)
                    }
                }
            }
        }

private fun prepareOptimisticBatchOrBoardMutationForHost(
    host: MainViewModel,
    action: MainAction.Mutation,
): (suspend () -> Unit)? =
    when (action) {
        is MainAction.ArchiveVisibleEntries ->
            prepareBatchDismissOp(host) { seq ->
                host.inboxReaderDelegate.performArchiveVisibleEntries(action, seq)
            }
        is MainAction.ArchiveFeedUnread ->
            prepareBatchDismissOp(host) { seq ->
                host.syncFeedDelegate.performArchiveFeedUnread(action, seq)
            }
        is MainAction.DismissBoardItem -> host.boardsFeature.prepareOptimisticDismiss(action)
        is MainAction.UndismissBoardItem -> host.boardsFeature.prepareOptimisticUndismiss(action)
        is MainAction.UndoLastArchive -> prepareOptimisticUndoForHost(host)
        else -> null
    }

private fun prepareBatchDismissOp(
    host: MainViewModel,
    execute: suspend (Long) -> Unit,
): suspend () -> Unit {
    val seq = host.showStatusMessageReturningSeq(STATUS_DISMISSING)
    return { execute(seq) }
}

private fun prepareOptimisticUndoForHost(host: MainViewModel): (suspend () -> Unit)? =
    host.inboxReaderDelegate.prepareOptimisticStarUndo()
        ?: host.inboxReaderDelegate.prepareOptimisticArchiveUndo()
        ?: prepareOptimisticBatchArchiveUndoOp(host)
        ?: prepareOptimisticBoardUndoForHost(host)

private fun prepareOptimisticBoardUndoForHost(host: MainViewModel): (suspend () -> Unit)? {
    var claimed: UndoActionKind.RestoreBoardDismiss? = null
    host.updateTransient { current ->
        val pending = current.undoEvent?.kind as? UndoActionKind.RestoreBoardDismiss
        if (pending != null) {
            claimed = pending
            current.copy(undoEvent = null)
        } else {
            claimed = null
            current
        }
    }
    return claimed?.let(host.boardsFeature::prepareOptimisticUndoDismiss)
}

internal fun patchEntryCachesAfterCommit(
    host: MainViewModel,
    entryId: String,
    transform: (InboxEntry) -> InboxEntry,
) {
    host.repository.domainStreams.recentEntries.patchIfPresent(entryId, transform)
    host.searchFeature.patchWorkspaceSearchEntry(entryId, transform)
    host.inboxController.patchRetainedEntry(entryId, transform)
}

internal fun patchEntryCachesForIds(
    host: MainViewModel,
    entryIds: Set<String>,
    transform: (InboxEntry) -> InboxEntry,
) {
    if (entryIds.isEmpty()) return
    for (id in entryIds) {
        host.repository.domainStreams.recentEntries.patchIfPresent(id, transform)
    }
    host.searchFeature.patchWorkspaceSearchEntries(entryIds, transform)
    host.inboxController.patchRetainedEntries(entryIds, transform)
}
