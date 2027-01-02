package com.grayvines.roche.ui.shell

import com.grayvines.roche.core.WANT_TO_READ_TITLE
import com.grayvines.roche.core.isLocalDocumentUrl
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.ArchiveRevisionStamp
import com.grayvines.roche.data.ArchiveStateSnapshot
import com.grayvines.roche.data.BATCH_DISMISS_NEW_ITEMS_ARRIVED_MESSAGE
import com.grayvines.roche.data.BatchDismissOutcome
import com.grayvines.roche.data.SaveUrlResult
import com.grayvines.roche.data.computeRequiredArchiveStamp
import com.grayvines.roche.data.feeds.isLikelyAddFeedInput
import com.grayvines.roche.data.feeds.normalizeUserSubmittedUrl
import com.grayvines.roche.data.formatFeedSubscribeSuccessMessage
import com.grayvines.roche.data.settings.clampPlaybackSpeed
import com.grayvines.roche.media.OfflineCacheResult
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.boards.BoardsFeatureModel
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.queue.QueueFeatureModel
import com.grayvines.roche.ui.reader.ReaderFeatureModel
import com.grayvines.roche.ui.reader.isPdfLikeEntry
import com.grayvines.roche.ui.search.SearchFeatureModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.StateFlow

internal class MainInboxReaderDelegate(
    private val host: MainViewModel,
    private val queueFeature: QueueFeatureModel,
    private val readerFeature: ReaderFeatureModel,
    private val searchFeature: SearchFeatureModel,
    private val boardsFeature: BoardsFeatureModel,
) {
    private val starCoordinator =
        OptimisticStampTracker(
            host = host,
            readOverlayMap = { it.optimisticFavorites },
            updateOverlayMap = { current, next -> current.copy(optimisticFavorites = next) },
        )
    private val archiveCoordinator =
        OptimisticStampTracker(
            host = host,
            readOverlayMap = { it.optimisticArchives },
            updateOverlayMap = { current, next -> current.copy(optimisticArchives = next) },
        )
    private var addSheetSubmissionJob: Job? = null

    internal val archiveSettlementTick: StateFlow<Long>
        get() = archiveCoordinator.finishTick

    internal val starSettlementTick: StateFlow<Long>
        get() = starCoordinator.finishTick

    internal fun cancelAddSheetSubmission() {
        addSheetSubmissionJob?.cancel()
        addSheetSubmissionJob = null
    }

    internal fun prepareOptimisticToggleArchive(entry: InboxEntry): suspend () -> Unit =
        prepareOptimisticToggleArchiveOp(host, archiveCoordinator, entry)

    internal fun prepareOptimisticArchiveUndo(): (suspend () -> Unit)? =
        prepareOptimisticArchiveUndoOp(host, archiveCoordinator)

    internal fun prepareOptimisticDeleteEntry(entryId: String): suspend () -> Unit =
        prepareOptimisticDeleteEntryOp(host, archiveCoordinator, entryId)

    internal fun prepareOptimisticMarkFeedFinished(
        entryId: String,
        executePersisted: suspend (isStillCurrent: () -> Boolean, startedSeq: Long) -> Boolean,
    ): suspend () -> Unit =
        prepareOptimisticFinishOp(host, archiveCoordinator, entryId, executePersisted)

    internal fun prepareOptimisticUnfinishFeed(
        entryId: String,
        executePersisted: suspend (isStillCurrent: () -> Boolean, startedSeq: Long) -> Boolean,
    ): suspend () -> Unit =
        prepareOptimisticUnfinishOp(host, archiveCoordinator, entryId, executePersisted)

    internal fun prepareOptimisticEpubProgress(
        action: MainAction.UpdateEpubProgress
    ): (suspend () -> Unit)? = prepareOptimisticEpubProgressOp(host, archiveCoordinator, action)

    internal suspend fun <T> withArchiveEntryLock(entryId: String, block: suspend () -> T): T =
        archiveCoordinator.withEntryLock(entryId, block)

    internal suspend fun awaitPendingArchiveWrites() {
        archiveCoordinator.awaitInFlightSettled()
    }

    internal fun reconcileOptimisticArchives() {
        archiveCoordinator.reconcile()
    }

    internal fun prepareOptimisticToggleStar(
        entryId: String,
        currentFavorite: Boolean,
    ): suspend () -> Unit {
        val targetFav = !currentFavorite
        val opId = starCoordinator.begin(entryId, targetFav)
        host.updateTransient { current ->
            val undo =
                if (!targetFav) {
                    UndoActionEvent(
                        message = "Removed from Starred",
                        kind = UndoActionKind.RestoreEntryStar(entryId),
                    )
                } else {
                    null
                }
            current.copy(
                optimisticFavorites = current.optimisticFavorites + (entryId to targetFav),
                undoEvent = undo,
                statusBanner = if (targetFav) "Added to Starred" else null,
                messageSequence = current.messageSequence + 1,
            )
        }
        return {
            performToggleStar(
                entryId = entryId,
                targetFavorite = targetFav,
                bannerAlreadyShown = true,
                opId = opId,
            )
        }
    }

    internal fun prepareOptimisticStarUndo(): (suspend () -> Unit)? {
        var claimed: UndoActionKind.RestoreEntryStar? = null
        host.updateTransient { current ->
            val pending = current.undoEvent?.kind as? UndoActionKind.RestoreEntryStar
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
        val opId = starCoordinator.begin(pending.entryId, target = true)
        host.updateTransient { current ->
            current.copy(
                optimisticFavorites = current.optimisticFavorites + (pending.entryId to true)
            )
        }
        return {
            performRestoreEntryStar(
                entryId = pending.entryId,
                opId = opId,
                startedSeq = startedSeq,
                reportFailureBanner = true,
            )
        }
    }

    internal suspend fun executeEntryMutation(action: MainAction.EntryMutation) {
        when (action) {
            is MainAction.LinkEntries ->
                performLinkEntries(host, action.entryId, action.targetEntryId)
            is MainAction.LinkRebroadcastEntries ->
                performLinkRebroadcastEntries(
                    host,
                    action.entryId,
                    action.targetEntryId,
                    action.hasUpdates,
                )
            is MainAction.UnlinkEntryPair ->
                performUnlinkEntryPair(host, action.entryId, action.targetEntryId)
            is MainAction.SplitEntryFromGroup -> performSplitEntryFromGroup(host, action.entryId)
            is MainAction.UnlinkRebroadcastEntry ->
                performUnlinkRebroadcastEntry(host, action.entryId)
            is MainAction.DismissRebroadcastCue ->
                performDismissRebroadcastCue(host, action.entryId)
            is MainAction.ArchiveVisibleEntries -> performArchiveVisibleEntries(action)
            is MainAction.QueueReaderLink -> performQueueReaderLink(host, action)
            is MainAction.AttachReaderLinkProvenance ->
                performAttachReaderLinkProvenance(host, action)
            else -> executeCoreEntryMutation(action)
        }
    }

    private suspend fun executeCoreEntryMutation(action: MainAction.EntryMutation) {
        when (action) {
            MainAction.UndoLastArchive -> performUndoArchive()
            is MainAction.ToggleStar -> performToggleStar(action.entryId)
            is MainAction.ToggleOfflineCache -> performToggleOffline(action.entryId)
            is MainAction.CacheEntryOffline -> performCacheOffline(action.entryId)
            is MainAction.CancelOfflineDownload -> performCancelOfflineDownload(action.entryId)
            is MainAction.FetchFullArticle ->
                readerFeature.fetchFullArticle(action.entryId, host::showStatusMessage)
            MainAction.EvictPlayedOfflineEntries -> queueFeature.evictPlayedOffline()
            is MainAction.ToggleTagOnEntry ->
                host.repository.inbox.toggleTagOnItem(
                    itemId = action.entryId,
                    tagName = action.tagName,
                )
            is MainAction.UpdateReadProgress -> updateReadProgress(action.entryId, action.progress)
            is MainAction.UpdateEpubProgress -> executeUpdateEpubProgress(action)
            is MainAction.SaveUrlOrFeed -> performSaveUrl(action)
            is MainAction.ToggleArchive,
            is MainAction.DeleteEntry,
            is MainAction.ArchiveVisibleEntries,
            is MainAction.LinkEntries,
            is MainAction.LinkRebroadcastEntries,
            is MainAction.UnlinkEntryPair,
            is MainAction.SplitEntryFromGroup,
            is MainAction.UnlinkRebroadcastEntry,
            is MainAction.DismissRebroadcastCue,
            is MainAction.QueueReaderLink,
            is MainAction.AttachReaderLinkProvenance -> Unit
        }
    }

    private suspend fun updateReadProgress(entryId: String, progress: Double) {
        val activePlayer = host.playerController.state.value
        val isAudioActive = activePlayer.currentEntryId == entryId && activePlayer.hasActiveEpisode
        readerFeature.updateReadProgress(entryId, progress, isAudioActive)
    }

    internal suspend fun executeUpdateEpubProgress(action: MainAction.UpdateEpubProgress) =
        executeUpdateEpubProgressForHost(host, readerFeature, action)

    internal suspend fun executeQueueFeedAudioMutation(action: MainAction.QueueFeedAudioMutation) =
        dispatchQueueFeedAudioMutation(
            action = action,
            queueFeature = queueFeature,
            onSetFeedAutoDownload = ::performSetFeedAutoDownload,
            onSetFeedPlaybackSpeed = ::performSetFeedPlaybackSpeed,
        )

    internal suspend fun performToggleStar(
        entryId: String,
        targetFavorite: Boolean? = null,
        bannerAlreadyShown: Boolean = false,
        opId: Long? = null,
    ) {
        if (bannerAlreadyShown && opId != null) {
            runOptimisticStarOp(entryId, opId, targetFavorite ?: true) { latestTarget ->
                val desired = latestTarget ?: targetFavorite
                val starred =
                    host.repository.inbox.toggleStar(itemId = entryId, targetFavorite = desired)
                patchEntryCachesAfterCommit(host, entryId) { it.copy(isFavorite = starred) }
                true
            }
            return
        }
        runSuspendCatching {
            starCoordinator.withEntryLock(entryId) {
                val starred =
                    host.repository.inbox.toggleStar(
                        itemId = entryId,
                        targetFavorite = targetFavorite,
                    )
                patchEntryCachesAfterCommit(host, entryId) { it.copy(isFavorite = starred) }
                starred
            }
        }
            .onSuccess { starred ->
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
    }

    internal suspend fun performRestoreEntryStar(
        entryId: String,
        opId: Long? = null,
        startedSeq: Long = host.currentTransientState().messageSequence,
        reportFailureBanner: Boolean = false,
    ) {
        val activeOpId =
            opId
                ?: starCoordinator.begin(entryId, target = true).also {
                    host.updateTransient { current ->
                        current.copy(
                            optimisticFavorites = current.optimisticFavorites + (entryId to true)
                        )
                    }
                }
        var failure: Throwable? = null
        runOptimisticStarOp(entryId, activeOpId, expectedFavorite = true) { latestTarget ->
            val result = runSuspendCatching {
                val starred =
                    host.repository.inbox.toggleStar(
                        itemId = entryId,
                        targetFavorite = latestTarget ?: true,
                    )
                patchEntryCachesAfterCommit(host, entryId) { it.copy(isFavorite = starred) }
                if (starCoordinator.isCurrentTarget(entryId, activeOpId)) {
                    host.showCompletionStatusIfNoNewerUndo("Restored to Starred", startedSeq)
                }
            }
            result.onFailure { err ->
                failure = err
                if (reportFailureBanner) {
                    host.showStatusMessage("Could not undo (${err.message ?: "error"})")
                }
            }
            result.isSuccess
        }
        if (!reportFailureBanner) {
            failure?.let { throw it }
        }
    }

    private suspend fun runOptimisticStarOp(
        entryId: String,
        opId: Long,
        expectedFavorite: Boolean,
        body: suspend (Boolean?) -> Boolean,
    ) {
        var finished = false
        try {
            starCoordinator.withEntryLockWithTarget(entryId) { latestTarget ->
                var forceClear = true
                var requiredStamp = ArchiveRevisionStamp.ZERO
                try {
                    val dao = host.repository.domainStreams.dao
                    val stampBefore = dao.getRepositoryStamp()
                    runSuspendCatching { body(latestTarget) }
                        .onSuccess { ok ->
                            forceClear = !ok
                            if (ok) {
                                requiredStamp =
                                    computeRequiredArchiveStamp(
                                        stampBefore,
                                        dao.getRepositoryStamp(),
                                    )
                            }
                        }
                        .onFailure { err ->
                            forceClear = true
                            host.showStatusMessage(
                                "Could not update star (${err.message ?: "error"})"
                            )
                        }
                } finally {
                    finished = true
                    starCoordinator.finish(
                        entryId = entryId,
                        opId = opId,
                        expectedValue = expectedFavorite,
                        forceClear = forceClear,
                        requiredStamp = requiredStamp,
                    )
                }
            }
        } finally {
            if (!finished) {
                starCoordinator.finish(
                    entryId = entryId,
                    opId = opId,
                    expectedValue = expectedFavorite,
                    forceClear = true,
                    requiredStamp = ArchiveRevisionStamp.ZERO,
                )
            }
        }
    }

    internal fun reconcileOptimisticStars() {
        starCoordinator.reconcile()
    }

    private suspend fun performCancelOfflineDownload(entryId: String) {
        val cancelled = host.repository.inbox.cancelOfflineDownload(entryId)
        if (cancelled) {
            host.refreshOfflineSizes()
            host.showUndoAction(
                UndoActionEvent(
                    message = "Cancelled download",
                    kind = UndoActionKind.RestoreOfflineCache(entryId),
                )
            )
        }
    }

    private suspend fun performToggleOffline(entryId: String) {
        val prevEntry = host.repository.inbox.loadInboxEntry(entryId)
        val wasCached = prevEntry?.isCachedOffline == true
        val outcome = host.repository.inbox.toggleOfflineCacheDetailed(entryId)
        val entry = finalizeOfflineCacheMutation(entryId, outcome.isCached, prevEntry)
        if (wasCached && !outcome.isCached) {
            showRemovedOfflineUndo(entryId, entry)
            return
        }
        if (outcome.isCached || !outcome.wasCancelled) {
            host.showStatusMessage(buildOfflineOutcomeMessage(entry = entry, outcome = outcome))
        }
    }

    private suspend fun performCacheOffline(entryId: String) {
        val prevEntry = host.repository.inbox.loadInboxEntry(entryId)
        val outcome = host.repository.inbox.cacheEntryOfflineDetailed(entryId)
        val entry = finalizeOfflineCacheMutation(entryId, outcome.isCached, prevEntry)
        if (outcome.isCached || !outcome.wasCancelled) {
            host.showStatusMessage(buildOfflineOutcomeMessage(entry = entry, outcome = outcome))
        }
    }

    private suspend fun finalizeOfflineCacheMutation(
        entryId: String,
        cached: Boolean,
        fallbackEntry: InboxEntry?,
    ): InboxEntry? {
        host.refreshOfflineSizes()
        if (cached && readerFeature.state.value.selectedReaderEntryId == entryId) {
            host.repository.inbox.hydrateItemContentIfNeeded(entryId)?.let { content ->
                readerFeature.applyReaderContentIfActive(entryId, content)
            }
        }
        val refreshed = host.repository.inbox.loadInboxEntry(entryId)
        host.playbackOrchestrator.syncActiveSourceIfChanged(
            playerController = host.playerController,
            entryId = entryId,
            preloadedEntry = refreshed,
        )
        return refreshed ?: fallbackEntry
    }

    private fun showRemovedOfflineUndo(entryId: String, entry: InboxEntry?) {
        val isAudio = entry?.isPlayableAudio == true
        val evictedLabel = if (isAudio) "Removed audio download" else "Removed offline copy"
        val titlePart =
            entry
                ?.title
                ?.let(::stripInlineMathDelimiters)
                ?.take(SNACKBAR_TITLE_LIMIT)
                ?.let { " · $it" }
                .orEmpty()
        host.showUndoAction(
            UndoActionEvent(
                message = "$evictedLabel$titlePart",
                kind = UndoActionKind.RestoreOfflineCache(entryId),
            )
        )
    }

    private fun buildOfflineOutcomeMessage(
        entry: InboxEntry?,
        outcome: OfflineCacheResult,
    ): String {
        val isAudio = entry?.isPlayableAudio == true
        val isPdf = entry != null && isPdfLikeEntry(entry)
        val isEpub = entry?.contentType == ContentType.EPUB
        return when {
            outcome.isCached && isAudio -> "Downloaded audio for offline playback"
            outcome.isCached && isPdf -> "Downloaded PDF for offline reading"
            outcome.isCached && isEpub -> "Downloaded EPUB for offline reading"
            outcome.isCached -> "Cached local copy"
            isAudio ->
                formatDownloadFailureMessage("Failed to download episode", outcome.failureReason)
            isPdf -> formatDownloadFailureMessage("Failed to download PDF", outcome.failureReason)
            isEpub -> formatDownloadFailureMessage("Failed to download EPUB", outcome.failureReason)
            else ->
                formatDownloadFailureMessage("Failed to cache offline copy", outcome.failureReason)
        }
    }

    private fun formatDownloadFailureMessage(prefix: String, reason: String?): String =
        reason?.trim()?.takeIf { it.isNotEmpty() }?.let { "$prefix ($it)" } ?: prefix

    private suspend fun performUndoArchive() {
        var pending: UndoActionEvent? = null
        host.updateTransient { current ->
            pending = current.undoEvent
            if (current.undoEvent != null) current.copy(undoEvent = null) else current
        }
        val event = pending ?: return
        runSuspendCatching {
            executeUndoKind(
                host = host,
                queueFeature = queueFeature,
                boardsFeature = boardsFeature,
                kind = event.kind,
                onRestoreEntryStar = { entryId -> performRestoreEntryStar(entryId) },
            )
        }
            .onFailure { err ->
                host.showStatusMessage("Could not undo (${err.message ?: "error"})")
            }
    }

    internal suspend fun performArchiveVisibleEntries(
        action: MainAction.ArchiveVisibleEntries,
        startedSeq: Long = host.currentTransientState().messageSequence,
    ) {
        runSuspendCatching {
            archiveCoordinator.awaitInFlightSettled()
            val local = host.currentTransientState()
            val nav = host.navController.current()
            val selectedFeedId = nav.selectedFeedId
            val searchState = searchFeature.state.value
            val activeSearchQuery = if (searchState.isSearchOpen) searchState.searchQuery else ""
            val newIds =
                host.repository.inbox.findMatchingUnreadIds(
                    filter = local.effectiveInboxFilter(selectedFeedId),
                    formatFilter = local.effectiveInboxFormatFilter(selectedFeedId),
                    selectedFeedId = selectedFeedId,
                    selectedTag = nav.selectedTag,
                    searchQuery = activeSearchQuery,
                    optimisticFavorites = local.optimisticFavorites,
                    olderThanDays = action.olderThanDays,
                    cutoffIso = action.cutoffIso,
                )
            val outcome =
                when {
                    newIds.isEmpty() -> BatchDismissOutcome()
                    action.expectedMaxCount != null && newIds.size > action.expectedMaxCount ->
                        BatchDismissOutcome(abortedNewItemsArrived = true)
                    else ->
                        host.repository.inbox.archiveBatchWithOutcome(
                            entryIds = newIds,
                            expectedMaxCount = action.expectedMaxCount,
                        )
                }
            if (outcome.abortedNewItemsArrived) {
                host.showStatusMessage(BATCH_DISMISS_NEW_ITEMS_ARRIVED_MESSAGE)
            } else if (outcome.snapshots.isNotEmpty()) {
                finishArchiveVisibleEntries(host, outcome.snapshots, action.olderThanDays)
            } else {
                host.clearStatusBannerIfMatching(STATUS_DISMISSING, startedSeq)
            }
        }
            .onFailure { err ->
                host.showStatusMessage("Could not dismiss (${err.message ?: "error"})")
            }
    }

    private suspend fun performSaveUrl(action: MainAction.SaveUrlOrFeed) {
        val rawTrimmed = action.url.trim()
        if (rawTrimmed.isEmpty()) return
        val activeModal = host.currentTransientState().activeModal.addUrlOrFeed
        if (activeModal?.isSubmitting == true) return
        val modalInstanceId = activeModal?.instanceId
        val currentJob = currentCoroutineContext()[Job]
        if (modalInstanceId != null) {
            addSheetSubmissionJob = currentJob
            updateAddSheetSubmissionState(
                host = host,
                expectedInstanceId = modalInstanceId,
                isSubmitting = true,
                errorMessage = null,
            )
        }
        try {
            executeAddSheetSaveUrl(
                host = host,
                searchFeature = searchFeature,
                readerFeature = readerFeature,
                action = action,
                rawTrimmed = rawTrimmed,
                modalInstanceId = modalInstanceId,
            )
        } finally {
            if (addSheetSubmissionJob === currentJob) {
                addSheetSubmissionJob = null
            }
        }
    }

    private suspend fun performSetFeedAutoDownload(feedId: String, enabled: Boolean) {
        host.repository.feeds
            .setFeedAutoDownload(feedId = feedId, enabled = enabled)
            .onSuccess { updatedEnabled ->
                val msg =
                    if (updatedEnabled) {
                        "Auto-downloading new episodes for this podcast"
                    } else {
                        "Disabled auto-download for this podcast"
                    }
                host.showFeedStatusFeedback(feedId = feedId, message = msg)
            }
            .onFailure { error ->
                host.showFeedStatusFeedback(
                    feedId = feedId,
                    message = "Feed update failed (${formatErrorDetail(error, "error")})",
                    isError = true,
                )
            }
    }

    private suspend fun performSetFeedPlaybackSpeed(feedId: String, speed: Float?) {
        val clamped = speed?.let(::clampPlaybackSpeed)
        host.repository.feeds
            .setFeedPlaybackSpeed(feedId = feedId, speed = clamped)
            .onSuccess { updated ->
                host.syncActiveFeedPlayback(feedId = feedId, settings = updated)
            }
            .onFailure { error ->
                host.showFeedStatusFeedback(
                    feedId = feedId,
                    message = "Feed update failed (${formatErrorDetail(error, "error")})",
                    isError = true,
                )
            }
    }
}

internal suspend fun executeUpdateEpubProgressForHost(
    host: MainViewModel,
    readerFeature: ReaderFeatureModel,
    action: MainAction.UpdateEpubProgress,
) {
    val activePlayer = host.playerController.state.value
    val isAudioActive =
        activePlayer.currentEntryId == action.entryId && activePlayer.hasActiveEpisode
    readerFeature.updateEpubProgress(
        entryId = action.entryId,
        overallProgress = action.overallProgress,
        epubPosition = action.epubPosition,
        markFinished = action.markFinished,
        isAudioActiveForEntry = isAudioActive,
    )
}

internal suspend fun executeAddSheetSaveUrl(
    host: MainViewModel,
    searchFeature: SearchFeatureModel,
    readerFeature: ReaderFeatureModel,
    action: MainAction.SaveUrlOrFeed,
    rawTrimmed: String,
    modalInstanceId: Long?,
) {
    val resolvedMode =
        action.mode
            ?: if (isLikelyAddFeedInput(rawTrimmed)) {
                AddSheetMode.SUBSCRIBE_FEED
            } else {
                AddSheetMode.WANT_TO_READ
            }
    if (resolvedMode == AddSheetMode.SUBSCRIBE_FEED) {
        val result =
            host.repository.feeds.discoverAndSubscribeFeed(
                inputUrl = rawTrimmed,
                titleOverride = action.titleOverride,
                feedType = action.feedType,
                showInInbox = action.showInInbox,
                hintedFeedType = action.hintedFeedType,
            )
        handleAddSheetSubscribeFeedResult(host, modalInstanceId, result)
    } else {
        executeAddSheetQueueSave(
            host = host,
            searchFeature = searchFeature,
            readerFeature = readerFeature,
            expectedInstanceId = modalInstanceId,
            rawUrl = rawTrimmed,
            titleOverride = action.titleOverride,
            tagCsv = action.tagCsv,
        )
    }
}

private suspend fun executeAddSheetQueueSave(
    host: MainViewModel,
    searchFeature: SearchFeatureModel,
    readerFeature: ReaderFeatureModel,
    expectedInstanceId: Long?,
    rawUrl: String,
    titleOverride: String?,
    tagCsv: String,
) {
    runSuspendCatching {
        val cleanUrl = normalizeUserSubmittedUrl(rawInput = rawUrl, rewriteYoutubeFeedUrls = false)
        require(
            cleanUrl.isNotBlank() && (isLocalDocumentUrl(cleanUrl) || isSyncableItemUrl(cleanUrl))
        ) {
            "Enter a valid http:// or https:// URL"
        }
        host.repository.feeds.addUrlToWantToRead(
            inputUrl = cleanUrl,
            titleOverride = titleOverride,
            tagCsv = tagCsv,
        )
    }
        .onSuccess { created ->
            if (isAddSheetStillCurrent(host, expectedInstanceId)) {
                searchFeature.closeSearch()
                host.navController.closeSearch()
                readerFeature.closeReader()
                host.navController.closeAllReaders()
                clearMatchingAddSheet(host, expectedInstanceId)
                val queueLabel = created.queueTitle ?: WANT_TO_READ_TITLE
                val cleanTitle = stripInlineMathDelimiters(created.title).take(SNACKBAR_TITLE_LIMIT)
                host.showStatusMessage("Added to $queueLabel · \"$cleanTitle\"")
            }
        }
        .onFailure { err ->
            reportAddSheetFailure(host, expectedInstanceId, err.message ?: "Could not save URL")
        }
}

private fun handleAddSheetSubscribeFeedResult(
    host: MainViewModel,
    expectedInstanceId: Long?,
    result: Result<SaveUrlResult>,
) {
    result
        .onSuccess { saved ->
            if (isAddSheetStillCurrent(host, expectedInstanceId)) {
                val stack = host.navController.current()
                val insideReader =
                    stack.selectedReaderEntryId != null || stack.selectedBoardReader != null
                val targetFeedId = saved.feedId?.takeIf { it.isNotBlank() }
                clearMatchingAddSheet(host, expectedInstanceId)
                if (!insideReader && targetFeedId != null) {
                    host.dispatch(MainAction.FilterByFeed(targetFeedId))
                }
                host.showStatusMessage(
                    formatFeedSubscribeSuccessMessage(
                        title = saved.title,
                        outcome = saved.subscribeOutcome,
                        maxTitleLength = SNACKBAR_TITLE_LIMIT,
                    )
                )
            }
        }
        .onFailure { err ->
            reportAddSheetFailure(
                host = host,
                expectedInstanceId = expectedInstanceId,
                message = err.message ?: "Could not subscribe to feed",
            )
        }
}

private fun isAddSheetStillCurrent(host: MainViewModel, expectedInstanceId: Long?): Boolean =
    expectedInstanceId == null ||
        host.currentTransientState().activeModal.addUrlOrFeed?.instanceId == expectedInstanceId

private fun clearMatchingAddSheet(host: MainViewModel, expectedInstanceId: Long?) {
    host.updateTransient { current ->
        val addModal = current.activeModal.addUrlOrFeed
        val nextModal =
            if (
                addModal != null &&
                    (expectedInstanceId == null || addModal.instanceId == expectedInstanceId)
            ) {
                null
            } else {
                current.activeModal
            }
        current.copy(activeModal = nextModal, undoEvent = null)
    }
}

internal fun updateAddSheetSubmissionState(
    host: MainViewModel,
    expectedInstanceId: Long?,
    isSubmitting: Boolean,
    errorMessage: String?,
) {
    if (expectedInstanceId == null) return
    host.updateActiveModal { modal ->
        val addModal = modal as? ActiveModalSheet.AddUrlOrFeed
        if (addModal != null && addModal.instanceId == expectedInstanceId) {
            addModal.copy(isSubmitting = isSubmitting, errorMessage = errorMessage)
        } else {
            modal
        }
    }
}

private fun reportAddSheetFailure(
    host: MainViewModel,
    expectedInstanceId: Long?,
    message: String,
) {
    if (expectedInstanceId == null) {
        host.showStatusMessage(message)
        return
    }
    host.updateActiveModal { modal ->
        val addModal = modal as? ActiveModalSheet.AddUrlOrFeed
        if (addModal != null && addModal.instanceId == expectedInstanceId) {
            addModal.copy(isSubmitting = false, errorMessage = message)
        } else {
            modal
        }
    }
}

internal suspend fun performLinkEntries(
    host: MainViewModel,
    entryId: String,
    targetEntryId: String,
) {
    runSuspendCatching { host.repository.simulcast.linkEntries(entryId, targetEntryId) }
        .onSuccess { host.showStatusMessage("Linked counterparts") }
        .onFailure { error ->
            host.showStatusMessage("Could not link (${error.message ?: "error"})")
        }
}

internal suspend fun performLinkRebroadcastEntries(
    host: MainViewModel,
    entryId: String,
    targetEntryId: String,
    hasUpdates: Boolean,
) {
    runSuspendCatching {
        host.repository.rebroadcast.linkEntriesManual(entryId, targetEntryId, hasUpdates)
    }
        .onSuccess { host.showStatusMessage("Linked rebroadcast edition") }
        .onFailure { error ->
            host.showStatusMessage("Could not link rebroadcast (${error.message ?: "error"})")
        }
}

internal suspend fun performUnlinkEntryPair(
    host: MainViewModel,
    entryId: String,
    targetEntryId: String,
) {
    runSuspendCatching { host.repository.simulcast.unlinkEntryPair(entryId, targetEntryId) }
        .onSuccess { host.showStatusMessage("Unlinked pair") }
        .onFailure { error ->
            host.showStatusMessage("Could not unlink (${error.message ?: "error"})")
        }
}

internal suspend fun performSplitEntryFromGroup(host: MainViewModel, entryId: String) {
    runSuspendCatching { host.repository.simulcast.splitEntryFromGroup(entryId) }
        .onSuccess { count ->
            if (count > 0) {
                host.showStatusMessage("Split from linked group")
            }
        }
        .onFailure { error ->
            host.showStatusMessage("Could not split (${error.message ?: "error"})")
        }
}

internal suspend fun performUnlinkRebroadcastEntry(host: MainViewModel, entryId: String) {
    runSuspendCatching { host.repository.rebroadcast.unlinkEntryFromChain(entryId) }
        .onSuccess { count ->
            if (count > 0) {
                host.showStatusMessage("Marked as not a rebroadcast")
            }
        }
        .onFailure { error ->
            host.showStatusMessage("Could not unlink rebroadcast (${error.message ?: "error"})")
        }
}

internal suspend fun performDismissRebroadcastCue(host: MainViewModel, entryId: String) {
    runSuspendCatching { host.repository.rebroadcast.dismissStandaloneCue(entryId) }
        .onSuccess { dismissed ->
            if (dismissed) {
                host.showStatusMessage("Dismissed rebroadcast label")
            }
        }
        .onFailure { error ->
            host.showStatusMessage(
                "Could not dismiss rebroadcast label (${error.message ?: "error"})"
            )
        }
}

internal suspend fun finishArchiveVisibleEntries(
    host: MainViewModel,
    snapshots: List<ArchiveStateSnapshot>,
    olderThanDays: Int?,
) {
    val dismissedItemIds = snapshots.mapTo(LinkedHashSet()) { it.itemId }
    val linkedSiblingIds =
        host.repository.simulcast.getDirectLiveLinkedSiblingIdsForEntries(dismissedItemIds) +
            host.repository.rebroadcast.getSatisfiedRebroadcastIdsForEntries(dismissedItemIds)
    val allDismissed = dismissedItemIds + linkedSiblingIds
    patchEntryCachesForIds(host, allDismissed) { entry ->
        if (entry.isNew) entry.copy(status = ItemStatus.ARCHIVED) else entry
    }
    host.cleanupRemovedEntries(
        removedIds = allDismissed,
        evictFromAudioQueue = false,
        evictFromRecentCache = false,
    )
    val dismissedCount = snapshots.size
    val noun = entryCountNoun(dismissedCount)
    val suffix = olderThanDays?.let { " older than $it days" }.orEmpty()
    host.showUndoAction(
        UndoActionEvent(
            message = "Dismissed ${formatIntegerCount(dismissedCount)} $noun$suffix",
            kind = UndoActionKind.RestoreBatchArchive(snapshots),
        )
    )
}

internal suspend fun executeUndoKind(
    host: MainViewModel,
    queueFeature: QueueFeatureModel,
    boardsFeature: BoardsFeatureModel,
    kind: UndoActionKind,
    onRestoreEntryStar: suspend (String) -> Unit,
) {
    when (kind) {
        is UndoActionKind.RestoreEntryArchive -> {
            host.repository.inbox.restoreStatus(
                itemId = kind.itemId,
                status = kind.previousStatus,
                readAt = kind.previousReadAt,
                wasFinished = kind.wasFinished,
                previousProgress = kind.previousProgress,
            )
            host.showStatusMessage("Restored entry")
        }
        is UndoActionKind.RestoreBatchArchive -> {
            val restoredCount = host.repository.inbox.restoreArchiveSnapshots(kind.batchSnapshots)
            val msg =
                if (restoredCount > 0) {
                    "Restored ${formatIntegerCount(restoredCount)} ${entryCountNoun(restoredCount)}"
                } else {
                    "No dismissed entries to restore"
                }
            host.showStatusMessage(msg)
        }
        is UndoActionKind.RestoreCollectionEntry -> {
            restoreCollectionEntry(host, kind)
        }
        is UndoActionKind.UndoMoveCollectionEntry -> {
            executeUndoMoveCollectionEntry(host, kind)
        }
        is UndoActionKind.RestoreQueueItem -> {
            queueFeature.restoreQueueItemAtIndex(kind.entryId, kind.previousIndex)
            host.showStatusMessage("Restored to Audio Up Next")
        }
        is UndoActionKind.RestoreAudioQueue -> {
            queueFeature.restoreAudioQueue(kind.previousEntryIds)
            host.showStatusMessage("Restored Audio Up Next")
        }
        is UndoActionKind.RestoreOfflineCache -> {
            restoreOfflineCache(host, kind.entryId)
        }
        is UndoActionKind.RestoreBoardDismiss -> {
            boardsFeature.prepareOptimisticUndoDismiss(kind).invoke()
        }
        is UndoActionKind.RestoreEntryStar -> {
            onRestoreEntryStar(kind.entryId)
        }
        is UndoActionKind.UndoQuickSkip -> {
            host.repository.catalog.deleteConsumptionLog(kind.logId)
            host.showStatusMessage("Undid skip")
        }
        is UndoActionKind.RestoreBottomNavTabs -> {
            host.settingsRepository.update { it.copy(bottomNavTabs = kind.previousTabs) }
            host.showStatusMessage("Restored navigation bar")
        }
        is UndoActionKind.UndoQueueInlineLink -> {
            executeUndoQueueInlineLink(host, kind)
        }
    }
}

internal suspend fun dispatchQueueFeedAudioMutation(
    action: MainAction.QueueFeedAudioMutation,
    queueFeature: QueueFeatureModel,
    onSetFeedAutoDownload: suspend (String, Boolean) -> Unit,
    onSetFeedPlaybackSpeed: suspend (String, Float?) -> Unit,
) {
    when (action) {
        is MainAction.SetFeedAutoDownload -> onSetFeedAutoDownload(action.feedId, action.enabled)
        is MainAction.SetFeedPlaybackSpeed -> onSetFeedPlaybackSpeed(action.feedId, action.speed)
        is MainAction.ToggleQueueMembership -> queueFeature.toggleMembership(action.entryId)
        is MainAction.AddToQueue -> queueFeature.addToQueue(action.entryId, action.playNext)
        is MainAction.RemoveFromQueue ->
            queueFeature.removeFromQueue(action.entryId, showBanner = true)
        is MainAction.MoveQueueItemToTop -> queueFeature.moveToTop(action.entryId)
        is MainAction.MoveQueueItemToEnd -> queueFeature.moveToEnd(action.entryId)
        is MainAction.ReorderQueue -> queueFeature.reorder(action.orderedEntryIds)
        MainAction.ClearAudioQueue -> queueFeature.clearQueue()
    }
}

private suspend fun restoreCollectionEntry(
    host: MainViewModel,
    kind: UndoActionKind.RestoreCollectionEntry,
) {
    val targetCols = kind.collectionIds.ifEmpty { listOf(kind.collectionId) }
    val restored =
        host.repository.catalog.addEntryToCollections(
            collectionIds = targetCols,
            entryId = kind.entryId,
            ignoreMissingCollections = true,
        )
    val msg =
        if (restored.isNotEmpty()) {
            "Restored to ${kind.label}"
        } else {
            "Could not restore to ${kind.label}"
        }
    host.showStatusMessage(msg)
}

private suspend fun restoreOfflineCache(host: MainViewModel, entryId: String) {
    val outcome = host.repository.inbox.cacheEntryOfflineDetailed(entryId)
    host.refreshOfflineSizes()
    if (outcome.isCached) {
        host.playbackOrchestrator.syncActiveSourceIfChanged(
            playerController = host.playerController,
            entryId = entryId,
        )
        host.showStatusMessage("Restored local offline copy")
    } else if (!outcome.wasCancelled) {
        val reasonSuffix =
            outcome.failureReason?.trim()?.takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty()
        host.showStatusMessage("Could not restore copy$reasonSuffix")
    }
}

internal suspend fun executeUndoMoveCollectionEntry(
    host: MainViewModel,
    kind: UndoActionKind.UndoMoveCollectionEntry,
) {
    val restored = runSuspendCatching {
        host.repository.catalog.undoMoveCollectionEntry(
            fromCollectionId = kind.fromCollectionId,
            toCollectionId = kind.toCollectionId,
            entryId = kind.entryId,
            removeFromTarget = kind.removeFromTargetOnUndo,
        )
    }
        .getOrDefault(false)
    val msg =
        if (restored) {
            "Moved back to ${kind.fromCollectionTitle}"
        } else {
            "Could not restore to ${kind.fromCollectionTitle}"
        }
    host.showStatusMessage(msg)
}
