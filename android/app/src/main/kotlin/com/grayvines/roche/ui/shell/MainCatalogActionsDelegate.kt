package com.grayvines.roche.ui.shell

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.parseCreatorsCsv
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.UpdateCatalogEntryInput
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.catalog.buildReleaseTypeMetadataJson
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.ui.catalog.shouldAutoEnrichCatalogEntry
import com.grayvines.roche.ui.catalog.shouldAutoEnrichForRanking
import com.grayvines.roche.ui.ranking.RankSessionFeatureModel
import com.grayvines.roche.ui.ranking.RankSessionMetadataEnricher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val DEFAULT_QUEUE_LABEL = "Queue"
private const val MAX_AUTO_ENRICH_SESSION_ATTEMPTS = 200

internal class MainCatalogActionsDelegate(
    private val host: MainViewModel,
    private val rankSessionFeature: RankSessionFeatureModel,
    private val catalogActionMutex: Mutex = Mutex(),
    private val autoEnrichAttemptedIds: LinkedHashSet<String> = LinkedHashSet(),
) {

    internal suspend fun execute(action: MainAction.CatalogMutation) {
        if (action is MainAction.RefreshCatalogEntryMetadata) {
            refreshCatalogMetadataWithHost(
                host = host,
                attemptedIds = autoEnrichAttemptedIds,
                entryId = action.entryId,
                forceRefresh = action.forceRefresh,
            )
            return
        }
        catalogActionMutex.withLock {
            if (!executeRankOrDraw(action) && !executeCatalogEntryAction(action)) {
                executeCatalogListOrWantAction(action)
            }
        }
    }

    internal suspend fun executeMarkFeedEntryFinished(
        entryId: String,
        rankImmediately: Boolean,
        alreadyClosedPrimaryOnFrame1: Boolean = false,
        isStillCurrent: () -> Boolean = { true },
        startedSeq: Long = host.currentTransientState().messageSequence,
    ): Boolean = catalogActionMutex.withLock {
        performMarkFeedEntryFinished(
            entryId = entryId,
            rankImmediately = rankImmediately,
            alreadyClosedPrimaryOnFrame1 = alreadyClosedPrimaryOnFrame1,
            isStillCurrent = isStillCurrent,
            startedSeq = startedSeq,
        )
    }

    internal suspend fun executeUnfinishFeedEntry(
        entryId: String,
        isStillCurrent: () -> Boolean = { true },
        startedSeq: Long = host.currentTransientState().messageSequence,
    ): Boolean = catalogActionMutex.withLock {
        performUnfinishFeedEntry(
            entryId = entryId,
            isStillCurrent = isStillCurrent,
            startedSeq = startedSeq,
        )
    }

    internal suspend fun executeCompleteWantEntry(
        entryId: String,
        rankImmediately: Boolean,
        alreadyClosedPrimaryOnFrame1: Boolean = false,
        isStillCurrent: () -> Boolean = { true },
        startedSeq: Long = host.currentTransientState().messageSequence,
    ): Boolean = catalogActionMutex.withLock {
        performCompleteWantEntry(
            entryId = entryId,
            rankImmediately = rankImmediately,
            alreadyClosedPrimaryOnFrame1 = alreadyClosedPrimaryOnFrame1,
            isStillCurrent = isStillCurrent,
            startedSeq = startedSeq,
        )
    }

    private suspend fun executeRankOrDraw(action: MainAction.CatalogMutation): Boolean {
        when (action) {
            is MainAction.SetCollectionGeneratorEnabled ->
                performToggleGenerator(action.collectionIdOrSlug, action.enabled)
            is MainAction.ConfirmFinishDraw -> performFinishDraw(action.collectionId, action.notes)
            is MainAction.ConfirmAbandonDraw ->
                performAbandonDraw(action.collectionId, action.notes)
            is MainAction.StartRankingSession ->
                rankSessionFeature.startSession(action.collectionIdOrSlug, action.focusEntryId)
            else -> return false
        }
        return true
    }

    private suspend fun executeCatalogEntryAction(action: MainAction.CatalogMutation): Boolean {
        when (action) {
            is MainAction.UpdateConsumptionLog -> performUpdateConsumptionLog(action)
            is MainAction.DeleteConsumptionLog -> performDeleteConsumptionLog(action.logId)
            is MainAction.ToggleCatalogStar -> performToggleCatalogStar(action.entryId)
            is MainAction.UpdateCatalogEntry ->
                performUpdateCatalogEntry(action.entryId, action.input)
            is MainAction.MarkFeedEntryFinished ->
                performMarkFeedEntryFinished(action.entryId, action.rankImmediately)
            is MainAction.UnfinishFeedEntry -> performUnfinishFeedEntry(action.entryId)
            is MainAction.SubmitQuickLog -> performSubmitQuickLog(action)
            else -> return false
        }
        return true
    }

    private suspend fun executeCatalogListOrWantAction(action: MainAction.CatalogMutation) {
        when (action) {
            is MainAction.ToggleCatalogWant -> performToggleCatalogWant(action.entryId)
            is MainAction.ToggleWantToRead -> performToggleWantToRead(action.entryId)
            is MainAction.SkipStartedEntry -> performSkipStartedEntry(action.entryId)
            is MainAction.AddCatalogEntryToList ->
                addCatalogEntryToList(host, action.collectionId, action.entryId)
            is MainAction.MoveCatalogEntryToList ->
                moveCatalogEntryToList(
                    host,
                    action.fromCollectionId,
                    action.toCollectionId,
                    action.entryId,
                )
            is MainAction.CreateCustomListWithEntry ->
                createCustomListWithEntry(
                    host,
                    action.title,
                    action.entryId,
                    action.moveFromCollectionId,
                )
            is MainAction.CreateCustomCatalogList -> performCreateCustomList(action.title)
            is MainAction.RenameCustomCatalogList ->
                performRenameCustomList(action.collectionId, action.title)
            is MainAction.DeleteCustomCatalogList -> performDeleteCustomList(action.collectionId)
            is MainAction.CompleteWantEntry ->
                performCompleteWantEntry(action.entryId, action.rankImmediately)
            is MainAction.RemoveWantEntry ->
                performRemoveWantEntry(action.collectionId, action.entryId)
            else -> Unit
        }
    }

    private suspend fun performToggleGenerator(
        collectionIdOrSlug: String,
        enabled: Boolean,
    ) {
        val meta =
            host.repository.catalog.resolveCollectionRankMeta(
                collectionIdOrSlug,
                includeMemberCount = false,
            )
        val title =
            meta?.title?.let(::stripInlineMathDelimiters)?.takeIf { it.isNotBlank() } ?: "List"
        runSuspendCatching {
            host.repository.catalog.setCollectionGeneratorEnabled(collectionIdOrSlug, enabled)
        }
            .onSuccess { drawn ->
                val message =
                    when {
                        !enabled -> "Paused draw for $title"
                        drawn != null ->
                            "$title draw active · ${stripInlineMathDelimiters(drawn.title)}"
                        else -> "$title pool complete"
                    }
                host.showStatusMessage(message)
            }
            .onFailure { err ->
                host.showStatusMessage("Draw error (${err.message ?: "error"})")
            }
    }

    private suspend fun performFinishDraw(
        collectionId: String,
        notes: String,
    ) {
        runSuspendCatching { host.repository.catalog.finishActiveDraw(collectionId, notes) }
            .onSuccess { step ->
                val openedInList =
                    rankSessionFeature.openSession(
                        collectionIdOrSlug = step.collectionId,
                        focusEntryId = step.entryId,
                    )
                val openedRank =
                    openedInList ||
                        host.repository.catalog.resolveEntrySystemListSlug(step.entryId)?.let { slug
                            ->
                            rankSessionFeature.openSession(slug, step.entryId)
                        } == true
                if (!openedRank) {
                    val nextPart =
                        step.nextDraw
                            ?.let { " · Next: ${stripInlineMathDelimiters(it.title)}" }
                            .orEmpty()
                    host.showStatusMessage("Logged to Diary$nextPart")
                }
            }
            .onFailure { err ->
                host.showStatusMessage("Could not finish draw (${err.message ?: "error"})")
            }
    }

    private suspend fun performAbandonDraw(
        collectionId: String,
        notes: String,
    ) {
        runSuspendCatching { host.repository.catalog.abandonActiveDraw(collectionId, notes) }
            .onSuccess { step ->
                val nextPart =
                    step.nextDraw
                        ?.let { " · Next: ${stripInlineMathDelimiters(it.title)}" }
                        .orEmpty()
                host.showStatusMessage("Skipped draw$nextPart")
            }
            .onFailure { err ->
                host.showStatusMessage("Could not skip draw (${err.message ?: "error"})")
            }
    }

    private suspend fun performUpdateConsumptionLog(action: MainAction.UpdateConsumptionLog) {
        runSuspendCatching {
            host.repository.catalog.updateConsumptionLog(
                logId = action.logId,
                status = action.status,
                notes = action.notes,
                clearNotes = action.clearNotes,
                tsIso = action.tsIso,
            )
        }
            .onSuccess { updated ->
                if (updated) host.showStatusMessage("Updated diary entry")
            }
            .onFailure { err ->
                host.showStatusMessage("Could not update diary (${err.message ?: "error"})")
            }
    }

    private suspend fun performDeleteConsumptionLog(logId: String) {
        runSuspendCatching { host.repository.catalog.deleteConsumptionLog(logId) }
            .onSuccess { deleted ->
                if (deleted) host.showStatusMessage("Deleted diary entry")
            }
            .onFailure { err ->
                host.showStatusMessage("Could not delete diary (${err.message ?: "error"})")
            }
    }

    private suspend fun performToggleCatalogStar(entryId: String) {
        toggleCatalogStarWithHost(host, entryId, ::performRemoveWantEntry)
    }

    private suspend fun performToggleCatalogWant(entryId: String) {
        val existingWantCols = host.repository.catalog.findWantCollectionsForEntry(entryId)
        if (existingWantCols.isNotEmpty()) {
            removeFromWantQueuesWithUndo(existingWantCols, entryId, label = DEFAULT_QUEUE_LABEL)
            return
        }
        runSuspendCatching { host.repository.catalog.wantExistingEntry(entryId) }
            .onSuccess { pair ->
                val title =
                    pair?.second?.let(::stripInlineMathDelimiters)?.takeIf { it.isNotBlank() }
                        ?: DEFAULT_QUEUE_LABEL
                host.showStatusMessage("Added to $title")
            }
            .onFailure { err ->
                host.showStatusMessage("Could not queue (${err.message ?: "error"})")
            }
    }

    private suspend fun performToggleWantToRead(entryId: String) {
        val existingWantCols = host.repository.catalog.findWantCollectionsForEntry(entryId)
        if (existingWantCols.isNotEmpty()) {
            removeFromWantQueuesWithUndo(existingWantCols, entryId, label = DEFAULT_QUEUE_LABEL)
            return
        }
        val entry = host.peekCachedEntry(entryId) ?: host.repository.inbox.loadInboxEntry(entryId)
        val isVideo = entry != null && isVideoEntryForQueue(entry)
        runSuspendCatching {
            if (isVideo) {
                val queued =
                    host.repository.catalog.wantExistingEntry(
                        entryId = entryId,
                        overrideKind = EntryKind.VIDEO,
                    )
                queued?.second ?: "Want: Videos"
            } else {
                host.repository.catalog.addCollectionEntry(WANT_TO_READ_COLLECTION_ID, entryId)
                DEFAULT_QUEUE_LABEL
            }
        }
            .onSuccess { queueLabel ->
                host.showStatusMessage("Added to ${stripInlineMathDelimiters(queueLabel)}")
            }
            .onFailure { err ->
                host.showStatusMessage(
                    "Could not add to $DEFAULT_QUEUE_LABEL (${err.message ?: "error"})"
                )
            }
    }

    private fun isVideoEntryForQueue(entry: InboxEntry): Boolean =
        entry.isVideo || extractYoutubeVideoId(entry.url) != null

    private suspend fun removeFromWantQueuesWithUndo(
        collectionIds: List<String>,
        entryId: String,
        label: String,
    ) {
        runSuspendCatching {
            host.repository.catalog.removeEntryFromCollections(collectionIds, entryId)
        }
            .onSuccess { removedCols ->
                if (removedCols.isNotEmpty()) {
                    host.showUndoAction(
                        UndoActionEvent(
                            message = "Removed from $label",
                            kind =
                                UndoActionKind.RestoreCollectionEntry(
                                    collectionId = removedCols.first(),
                                    entryId = entryId,
                                    label = label,
                                    collectionIds = removedCols,
                                ),
                        )
                    )
                }
            }
            .onFailure { err ->
                host.showStatusMessage("Could not remove from $label (${err.message ?: "error"})")
            }
    }

    private suspend fun performSkipStartedEntry(entryId: String) {
        runSuspendCatching {
            host.repository.catalog.logExistingEntryWithLogId(
                entryId,
                ConsumptionStatus.ABANDONED,
                null,
            )
        }
            .onSuccess { result ->
                val logId = result?.second?.takeIf { it.isNotBlank() }
                if (logId != null) {
                    host.showUndoAction(
                        UndoActionEvent(
                            message = "Marked skipped",
                            kind = UndoActionKind.UndoQuickSkip(logId),
                        )
                    )
                } else {
                    host.showStatusMessage("Marked skipped")
                }
            }
            .onFailure { err ->
                host.showStatusMessage("Could not skip item (${err.message ?: "error"})")
            }
    }

    private suspend fun performUpdateCatalogEntry(
        entryId: String,
        input: UpdateCatalogEntryInput,
    ) {
        runSuspendCatching { host.repository.catalog.updateEntry(entryId, input) }
            .onSuccess { updated ->
                host.updateTransient {
                    it.copy(activeModal = it.activeModal.clearEditCatalogEntryIfMatching(entryId))
                }
                val cleanTitle = stripInlineMathDelimiters(updated.title).take(SNACKBAR_TITLE_LIMIT)
                host.showStatusMessage("Updated \"$cleanTitle\"")
            }
            .onFailure { err ->
                host.showStatusMessage("Could not update entry (${err.message ?: "error"})")
            }
    }

    private suspend fun performMarkFeedEntryFinished(
        entryId: String,
        rankImmediately: Boolean,
        alreadyClosedPrimaryOnFrame1: Boolean = false,
        isStillCurrent: () -> Boolean = { true },
        startedSeq: Long = host.currentTransientState().messageSequence,
    ): Boolean =
        markFeedEntryFinishedWithHost(
            host = host,
            rankSessionFeature = rankSessionFeature,
            entryId = entryId,
            rankImmediately = rankImmediately,
            alreadyClosedPrimaryOnFrame1 = alreadyClosedPrimaryOnFrame1,
            isStillCurrent = isStillCurrent,
            startedSeq = startedSeq,
        )

    private suspend fun performUnfinishFeedEntry(
        entryId: String,
        isStillCurrent: () -> Boolean = { true },
        startedSeq: Long = host.currentTransientState().messageSequence,
    ): Boolean =
        unfinishFeedEntryWithHost(
            host = host,
            entryId = entryId,
            isStillCurrent = isStillCurrent,
            startedSeq = startedSeq,
        )

    private suspend fun performSubmitQuickLog(action: MainAction.SubmitQuickLog) {
        val cleanTitle = action.title.trim()
        if (cleanTitle.isEmpty()) {
            host.showStatusMessage("Enter a title")
            return
        }
        val openedModal = host.currentTransientState().activeModal
        val targetListId = action.targetCollectionId?.trim()?.takeIf { it.isNotEmpty() }
        runSuspendCatching { saveQuickLogEntry(action, cleanTitle, targetListId) }
            .onSuccess { entryId ->
                handleQuickLogSaved(action, cleanTitle, targetListId, entryId, openedModal)
            }
            .onFailure { err ->
                host.showStatusMessage("Could not save (${err.message ?: "error"})")
            }
    }

    private suspend fun saveQuickLogEntry(
        action: MainAction.SubmitQuickLog,
        cleanTitle: String,
        targetListId: String?,
    ): String {
        val input = buildQuickLogUpsertInput(action, cleanTitle)
        val savedId =
            when {
                action.addToListOnly -> host.repository.catalog.upsertEntry(input)
                action.addToWant -> host.repository.catalog.wantEntry(input)
                else -> host.repository.catalog.logEntry(input, action.status, action.notes)
            }
        if (targetListId != null) {
            host.repository.catalog.addCollectionEntry(targetListId, savedId)
        }
        return savedId
    }

    private suspend fun handleQuickLogSaved(
        action: MainAction.SubmitQuickLog,
        cleanTitle: String,
        targetListId: String?,
        entryId: String,
        openedModal: ActiveModalSheet?,
    ) {
        val listLabel =
            openedModal.quickLog?.targetCollectionTitle?.let(::stripInlineMathDelimiters)?.takeIf {
                it.isNotBlank()
            }
        host.updateTransient {
            it.copy(
                activeModal =
                    if (it.activeModal === openedModal) {
                        it.activeModal.clearQuickLog()
                    } else {
                        it.activeModal
                    },
                optimisticFavorites = it.optimisticFavorites - entryId,
            )
        }
        val displayTitle = stripInlineMathDelimiters(cleanTitle)
        if (!action.addToWant && !action.addToListOnly && action.rankAfterLog) {
            val rankTarget = targetListId ?: action.kind.systemListSlug
            if (!rankSessionFeature.openSession(rankTarget, entryId)) {
                host.showStatusMessage(
                    "Logged \"$displayTitle\" (rank #1 — log at least 2 items to compare)"
                )
            }
        } else {
            val verb =
                when {
                    action.addToListOnly -> "Added to ${listLabel ?: "list"}"
                    action.addToWant && listLabel != null -> "Added to Queue & $listLabel"
                    action.addToWant -> "Added to Queue"
                    action.status == ConsumptionStatus.STARTED -> "Started (In Progress)"
                    else -> "Logged to Diary"
                }
            host.showStatusMessage("$verb · $displayTitle")
        }
    }

    private suspend fun performCreateCustomList(rawTitle: String) {
        runSuspendCatching { host.repository.catalog.createCustomList(rawTitle) }
            .onSuccess { specId ->
                host.updateTransient { it.copy(selectedCatalogCollectionId = specId) }
                host.showStatusMessage(
                    "Created list \"${stripInlineMathDelimiters(rawTitle.trim())}\""
                )
            }
            .onFailure { err ->
                host.showStatusMessage("Could not create list (${err.message ?: "error"})")
            }
    }

    private suspend fun performRenameCustomList(collectionId: String, rawTitle: String) {
        runSuspendCatching { host.repository.catalog.renameCustomList(collectionId, rawTitle) }
            .onSuccess { cleanTitle ->
                host.showStatusMessage(
                    "Renamed list to \"${stripInlineMathDelimiters(cleanTitle)}\""
                )
            }
            .onFailure { err ->
                host.showStatusMessage("Could not rename list (${err.message ?: "error"})")
            }
    }

    private suspend fun performDeleteCustomList(collectionId: String) {
        runSuspendCatching { host.repository.catalog.deleteCustomList(collectionId) }
            .onSuccess { deletedTitle ->
                host.updateTransient { current ->
                    if (current.selectedCatalogCollectionId == collectionId) {
                        current.copy(selectedCatalogCollectionId = null)
                    } else {
                        current
                    }
                }
                host.showStatusMessage(
                    "Deleted list \"${stripInlineMathDelimiters(deletedTitle)}\""
                )
            }
            .onFailure { err ->
                host.showStatusMessage("Could not delete list (${err.message ?: "error"})")
            }
    }

    private suspend fun performCompleteWantEntry(
        entryId: String,
        rankImmediately: Boolean,
        alreadyClosedPrimaryOnFrame1: Boolean = false,
        isStillCurrent: () -> Boolean = { true },
        startedSeq: Long = host.currentTransientState().messageSequence,
    ): Boolean {
        val isLiveReaderItem = host.repository.inbox.isLiveReaderEntry(entryId)
        if (isLiveReaderItem) {
            return performMarkFeedEntryFinished(
                entryId = entryId,
                rankImmediately = rankImmediately,
                alreadyClosedPrimaryOnFrame1 = alreadyClosedPrimaryOnFrame1,
                isStillCurrent = isStillCurrent,
                startedSeq = startedSeq,
            )
        }
        runSuspendCatching {
            host.repository.catalog.logExistingEntry(entryId, ConsumptionStatus.CONSUMED, null)
        }
            .onSuccess { resolvedId ->
                if (isStillCurrent()) {
                    val targetId = resolvedId ?: entryId
                    val listSlug = host.repository.catalog.resolveEntrySystemListSlug(targetId)
                    if (rankImmediately && listSlug != null) {
                        val opened = rankSessionFeature.openSession(listSlug, targetId)
                        if (!opened) {
                            host.showCompletionStatusIfNoNewerUndo(
                                "Completed & logged to Diary (rank #1 — log at least 2 items to compare)",
                                startedSeq,
                            )
                        }
                    } else {
                        host.showCompletionStatusIfNoNewerUndo(
                            "Completed & logged to Diary",
                            startedSeq,
                        )
                    }
                }
            }
            .onFailure { err ->
                host.showStatusMessage("Could not complete item (${err.message ?: "error"})")
            }
        return false
    }

    private suspend fun performRemoveWantEntry(collectionId: String, entryId: String) {
        val meta =
            host.repository.catalog.resolveCollectionRankMeta(
                collectionId,
                includeMemberCount = false,
            )
        val label =
            when {
                collectionId == STARRED_COLLECTION_ID -> "Starred"
                meta?.scopeCollectionId != null -> DEFAULT_QUEUE_LABEL
                else ->
                    meta?.title?.let(::stripInlineMathDelimiters)?.takeIf { it.isNotBlank() }
                        ?: "list"
            }
        runSuspendCatching {
            host.repository.catalog.removeCollectionEntry(collectionId, entryId)
        }
            .onSuccess {
                host.updateTransient { cur ->
                    cur.copy(optimisticFavorites = cur.optimisticFavorites - entryId)
                }
                host.showUndoAction(
                    UndoActionEvent(
                        message = "Removed from $label",
                        kind = UndoActionKind.RestoreCollectionEntry(collectionId, entryId, label),
                    )
                )
            }
            .onFailure { err ->
                host.showStatusMessage("Could not remove (${err.message ?: "error"})")
            }
    }
}

internal suspend fun markFeedEntryFinishedWithHost(
    host: MainViewModel,
    rankSessionFeature: RankSessionFeatureModel,
    entryId: String,
    rankImmediately: Boolean,
    alreadyClosedPrimaryOnFrame1: Boolean,
    isStillCurrent: () -> Boolean,
    startedSeq: Long,
): Boolean {
    val resolvedId = host.repository.inbox.markFeedItemFinished(entryId)
    if (resolvedId == null) {
        if (isStillCurrent()) {
            host.showCompletionStatusIfNoNewerUndo("Entry not found", startedSeq)
        }
        return false
    }
    val siblingIds =
        host.repository.simulcast.getLiveLinkedSiblingIds(entryId).toSet() +
            host.repository.rebroadcast.getSatisfiedRebroadcastIds(entryId).toSet()
    if (siblingIds.isNotEmpty()) {
        patchEntryCachesForIds(host, siblingIds) { sib ->
            sib.copy(status = com.grayvines.roche.model.ItemStatus.ARCHIVED, isFinished = true)
        }
    }
    if (isStillCurrent()) {
        val removedIds = siblingIds + entryId
        val closeUiIds = if (alreadyClosedPrimaryOnFrame1) siblingIds else removedIds
        host.cleanupRemovedEntries(
            removedIds = removedIds,
            evictFromAudioQueue = true,
            evictFromRecentCache = false,
            closeUiForIds = closeUiIds,
        )
        if (rankImmediately) {
            val pair = host.repository.inbox.prepareFeedItemForRank(entryId)
            val slug = (pair?.second ?: EntryKind.ARTICLE).systemListSlug
            val opened = rankSessionFeature.openSession(slug, resolvedId)
            if (!opened) {
                host.showCompletionStatusIfNoNewerUndo(
                    "Logged to Diary (rank #1 — log at least 2 items to compare)",
                    startedSeq,
                )
            }
        } else {
            host.showCompletionStatusIfNoNewerUndo("Marked finished & logged to Diary", startedSeq)
        }
    }
    return true
}

internal suspend fun unfinishFeedEntryWithHost(
    host: MainViewModel,
    entryId: String,
    isStillCurrent: () -> Boolean,
    startedSeq: Long,
): Boolean {
    val result = runSuspendCatching { host.repository.inbox.unfinishFeedItem(entryId) }
    val failure = result.exceptionOrNull()
    if (failure != null) {
        if (isStillCurrent()) {
            val detail = failure.message?.takeIf { it.isNotBlank() } ?: "Could not undo finished"
            host.showCompletionStatusIfNoNewerUndo(detail, startedSeq)
        }
        return false
    }
    val updated = result.getOrDefault(false)
    if (updated) {
        val siblingIds =
            host.repository.simulcast.getLiveLinkedSiblingIds(entryId).toSet() +
                host.repository.rebroadcast.getSatisfyingRebroadcastIds(entryId).toSet()
        if (siblingIds.isNotEmpty()) {
            patchEntryCachesForIds(host, siblingIds) { sib ->
                sib.copy(
                    status = com.grayvines.roche.model.ItemStatus.UNREAD,
                    isFinished = false,
                    readProgress = 0.0,
                )
            }
        }
    }
    if (isStillCurrent()) {
        val msg = if (updated) "Undid Finished · Marked new" else "Entry not found"
        host.showCompletionStatusIfNoNewerUndo(msg, startedSeq)
    }
    return updated
}

internal fun buildQuickLogUpsertInput(
    action: MainAction.SubmitQuickLog,
    cleanTitle: String = action.title.trim(),
): UpsertCatalogEntryInput {
    val creators = parseCreatorsCsv(action.creatorsCsv)
    val metadataJson =
        if (action.kind == EntryKind.ALBUM) {
            buildReleaseTypeMetadataJson(action.releaseType)
        } else {
            "{}"
        }
    return UpsertCatalogEntryInput(
        id = action.existingEntryId?.trim()?.takeIf { it.isNotEmpty() },
        kind = action.kind,
        title = cleanTitle,
        creators = creators,
        releaseYear = action.releaseYear,
        thumbnailUrl = action.thumbnailUrl?.trim()?.takeIf { it.isNotEmpty() },
        metadataJson = metadataJson,
        identifiers = action.identifiers,
    )
}

internal suspend fun refreshCatalogMetadataWithHost(
    host: MainViewModel,
    attemptedIds: LinkedHashSet<String>,
    entryId: String,
    forceRefresh: Boolean,
) {
    val cleanId = entryId.trim()
    if (cleanId.isEmpty() || cleanId in host.currentTransientState().enrichingCatalogEntryIds) {
        return
    }
    if (!forceRefresh && !claimAutoEnrichAttemptWithHost(host, attemptedIds, cleanId)) {
        return
    }
    host.updateTransient {
        it.copy(
            enrichingCatalogEntryIds = it.enrichingCatalogEntryIds + cleanId,
            manualRefreshingCatalogEntryIds =
                if (forceRefresh) {
                    it.manualRefreshingCatalogEntryIds + cleanId
                } else {
                    it.manualRefreshingCatalogEntryIds
                },
        )
    }
    var completedNormally = false
    try {
        val result =
            host.repository.feeds.enrichCatalogEntryDetailed(
                entryId = cleanId,
                forceRefresh = forceRefresh,
            )
        completedNormally = true
        val shouldReleaseAutoAttempt =
            !forceRefresh && (result.isFailure || result.getOrNull()?.shouldRetryAutoEnrich == true)
        if (shouldReleaseAutoAttempt) {
            releaseAutoEnrichAttempt(attemptedIds, cleanId)
        }
        if (forceRefresh) {
            reportManualRefreshOutcome(host, result.map { it.enriched })
        }
    } finally {
        if (!forceRefresh && !completedNormally) {
            releaseAutoEnrichAttempt(attemptedIds, cleanId)
        }
        host.updateTransient {
            it.copy(
                enrichingCatalogEntryIds = it.enrichingCatalogEntryIds - cleanId,
                manualRefreshingCatalogEntryIds = it.manualRefreshingCatalogEntryIds - cleanId,
            )
        }
    }
}

private suspend fun claimAutoEnrichAttemptWithHost(
    host: MainViewModel,
    attemptedIds: LinkedHashSet<String>,
    cleanId: String,
): Boolean {
    if (synchronized(attemptedIds) { cleanId in attemptedIds }) return false
    val currentSettings = host.settingsRepository.settings.first()
    val canReachServer =
        currentSettings.bearerToken.isNotBlank() &&
            host.repository.sync.canAttemptServerAutoRequest(currentSettings)
    val local = host.repository.catalog.loadCatalogEntry(cleanId) ?: return false
    val eligible = shouldAutoEnrichCatalogEntry(local, hasBearerToken = canReachServer)
    return eligible && recordAutoEnrichAttempt(attemptedIds, cleanId)
}

internal fun releaseAutoEnrichAttempt(
    attemptedIds: LinkedHashSet<String>,
    cleanId: String,
) {
    synchronized(attemptedIds) {
        if (cleanId in attemptedIds) {
            attemptedIds.remove(cleanId)
        }
    }
}

internal fun recordAutoEnrichAttempt(
    attemptedIds: LinkedHashSet<String>,
    cleanId: String,
): Boolean =
    synchronized(attemptedIds) {
        if (!attemptedIds.add(cleanId)) {
            false
        } else {
            while (attemptedIds.size > MAX_AUTO_ENRICH_SESSION_ATTEMPTS) {
                val oldest = attemptedIds.iterator().next()
                attemptedIds.remove(oldest)
            }
            true
        }
    }

internal fun createRankSessionMetadataEnricher(
    host: MainViewModel,
    attemptedIds: LinkedHashSet<String>,
): RankSessionMetadataEnricher =
    object : RankSessionMetadataEnricher {
        override suspend fun claimNeedyEntryIds(entryIds: List<String>): List<String> {
            val cleanIds = entryIds.map(String::trim).filter(String::isNotEmpty).distinct()
            if (cleanIds.isEmpty()) return emptyList()
            val currentSettings = host.settingsRepository.settings.first()
            val canReachServer =
                currentSettings.bearerToken.isNotBlank() &&
                    host.repository.sync.canAttemptServerAutoRequest(currentSettings)
            val activeEnriching = host.currentTransientState().enrichingCatalogEntryIds
            val claimed = ArrayList<String>(cleanIds.size)
            for (cleanId in cleanIds) {
                val alreadyActive =
                    cleanId in activeEnriching ||
                        synchronized(attemptedIds) { cleanId in attemptedIds }
                val local =
                    if (!alreadyActive) host.repository.catalog.loadCatalogEntry(cleanId) else null
                if (
                    local != null &&
                        shouldAutoEnrichForRanking(local, hasBearerToken = canReachServer) &&
                        recordAutoEnrichAttempt(attemptedIds, cleanId)
                ) {
                    claimed.add(cleanId)
                }
            }
            return claimed
        }

        override suspend fun enrichClaimedEntries(entryIds: List<String>) {
            if (entryIds.isEmpty()) return
            val idSet = entryIds.toSet()
            host.updateTransient {
                it.copy(enrichingCatalogEntryIds = it.enrichingCatalogEntryIds + idSet)
            }
            var completedNormally = false
            try {
                val result = host.repository.feeds.enrichCatalogEntriesBatch(entryIds)
                completedNormally = true
                if (result.isFailure) {
                    for (id in entryIds) {
                        releaseAutoEnrichAttempt(attemptedIds, id)
                    }
                } else {
                    val outcomes = result.getOrDefault(emptyMap())
                    for (id in entryIds) {
                        if (outcomes[id]?.shouldRetryAutoEnrich == true) {
                            releaseAutoEnrichAttempt(attemptedIds, id)
                        }
                    }
                }
            } finally {
                if (!completedNormally) {
                    for (id in entryIds) {
                        releaseAutoEnrichAttempt(attemptedIds, id)
                    }
                }
                host.updateTransient {
                    it.copy(enrichingCatalogEntryIds = it.enrichingCatalogEntryIds - idSet)
                }
            }
        }
    }

private fun reportManualRefreshOutcome(host: MainViewModel, result: Result<Boolean>) {
    result
        .onSuccess { enriched ->
            val msg = if (enriched) "Refreshed metadata" else "No additional metadata found"
            host.showStatusMessage(msg)
        }
        .onFailure { err ->
            host.showStatusMessage("Refresh failed (${err.message ?: "error"})")
        }
}

internal suspend fun toggleCatalogStarWithHost(
    host: MainViewModel,
    entryId: String,
    removeFromCollection: suspend (collectionId: String, entryId: String) -> Unit,
) {
    if (host.repository.inbox.isLiveReaderEntry(entryId)) {
        runSuspendCatching { host.repository.inbox.toggleStar(itemId = entryId) }
            .onSuccess { starred ->
                host.updateTransient { cur ->
                    cur.copy(optimisticFavorites = cur.optimisticFavorites - entryId)
                }
                if (starred) {
                    host.showStatusMessage("Added to Starred")
                } else {
                    host.showUndoAction(
                        UndoActionEvent(
                            message = "Removed from Starred",
                            kind = UndoActionKind.RestoreEntryStar(entryId),
                        )
                    )
                }
            }
            .onFailure { err ->
                host.showStatusMessage("Could not update star (${err.message ?: "error"})")
            }
        return
    }
    if (host.repository.catalog.isEntryStarred(entryId)) {
        removeFromCollection(STARRED_COLLECTION_ID, entryId)
        return
    }
    runSuspendCatching {
        host.repository.catalog.addCollectionEntry(STARRED_COLLECTION_ID, entryId)
    }
        .onSuccess {
            host.updateTransient { cur ->
                cur.copy(optimisticFavorites = cur.optimisticFavorites - entryId)
            }
            host.showStatusMessage("Added to Starred")
        }
        .onFailure { err ->
            host.showStatusMessage("Could not star (${err.message ?: "error"})")
        }
}

internal suspend fun addCatalogEntryToList(
    host: MainViewModel,
    collectionId: String,
    entryId: String,
) {
    val meta =
        host.repository.catalog.resolveCollectionRankMeta(
            collectionId,
            includeMemberCount = false,
        )
    val title = meta?.title?.let(::stripInlineMathDelimiters)?.takeIf { it.isNotBlank() } ?: "list"
    runSuspendCatching { host.repository.catalog.addCollectionEntry(collectionId, entryId) }
        .onSuccess { host.showStatusMessage("Added to $title") }
        .onFailure { err ->
            host.showStatusMessage("Could not add to list (${err.message ?: "error"})")
        }
}

internal suspend fun moveCatalogEntryToList(
    host: MainViewModel,
    fromCollectionId: String,
    toCollectionId: String,
    entryId: String,
) {
    runSuspendCatching {
        host.repository.catalog.moveCollectionEntry(fromCollectionId, toCollectionId, entryId)
    }
        .onSuccess { moved ->
            val cleanToTitle = stripInlineMathDelimiters(moved.toCollectionTitle)
            val cleanFromTitle = stripInlineMathDelimiters(moved.fromCollectionTitle)
            when {
                moved.removedFromSource ->
                    host.showUndoAction(
                        UndoActionEvent(
                            message = "Moved to $cleanToTitle",
                            kind =
                                UndoActionKind.UndoMoveCollectionEntry(
                                    fromCollectionId = moved.fromCollectionId,
                                    fromCollectionTitle = cleanFromTitle,
                                    toCollectionId = moved.toCollectionId,
                                    entryId = moved.entryId,
                                    removeFromTargetOnUndo = !moved.alreadyInTarget,
                                ),
                        )
                    )
                moved.alreadyInTarget -> host.showStatusMessage("Already in $cleanToTitle")
                else -> host.showStatusMessage("Added to $cleanToTitle")
            }
        }
        .onFailure { err ->
            host.showStatusMessage("Could not move entry (${err.message ?: "error"})")
        }
}

internal suspend fun createCustomListWithEntry(
    host: MainViewModel,
    rawTitle: String,
    entryId: String,
    moveFromCollectionId: String?,
) {
    val cleanTitle = rawTitle.trim()
    if (cleanTitle.isEmpty()) {
        host.showStatusMessage("Enter a list title")
        return
    }
    val targetId = runSuspendCatching {
        host.repository.catalog.createCustomList(cleanTitle)
    }
        .getOrElse { err ->
            host.showStatusMessage("Could not create list (${err.message ?: "error"})")
            return
        }
    if (moveFromCollectionId != null) {
        moveCatalogEntryToList(host, moveFromCollectionId, targetId, entryId)
    } else {
        addCatalogEntryToList(host, targetId, entryId)
    }
}
