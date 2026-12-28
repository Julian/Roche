package com.grayvines.roche.ui.shell

import com.grayvines.roche.core.KeyedMutexMap
import com.grayvines.roche.core.extractCleanDomain
import com.grayvines.roche.core.isLikelyFeedUrl
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.ArchiveRevisionStamp
import com.grayvines.roche.data.ArchiveStateSnapshot
import com.grayvines.roche.data.BATCH_DISMISS_NEW_ITEMS_ARRIVED_MESSAGE
import com.grayvines.roche.data.BatchDismissOutcome
import com.grayvines.roche.data.SaveUrlResult
import com.grayvines.roche.data.computeRequiredArchiveStamp
import com.grayvines.roche.data.feeds.normalizeUserSubmittedUrl
import com.grayvines.roche.data.settings.clampPlaybackSpeed
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.boards.BoardsFeatureModel
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.queue.QueueFeatureModel
import com.grayvines.roche.ui.reader.ReaderFeatureModel
import com.grayvines.roche.ui.reader.isPdfLikeEntry
import com.grayvines.roche.ui.search.SearchFeatureModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

internal class MainInboxReaderDelegate(
    private val host: MainViewModel,
    private val queueFeature: QueueFeatureModel,
    private val readerFeature: ReaderFeatureModel,
    private val searchFeature: SearchFeatureModel,
    private val boardsFeature: BoardsFeatureModel,
) {
    private val starCoordinator = OptimisticStarCoordinator(host)
    private val archiveCoordinator = OptimisticArchiveCoordinator(host)

    internal val archiveSettlementTick: StateFlow<Long>
        get() = archiveCoordinator.finishTick

    internal val starSettlementTick: StateFlow<Long>
        get() = starCoordinator.finishTick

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
        val opId = starCoordinator.begin(pending.entryId, targetFavorite = true)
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
            else -> executeCoreEntryMutation(action)
        }
    }

    private suspend fun executeCoreEntryMutation(action: MainAction.EntryMutation) {
        when (action) {
            MainAction.UndoLastArchive -> performUndoArchive()
            is MainAction.ToggleStar -> performToggleStar(action.entryId)
            is MainAction.ToggleOfflineCache -> performToggleOffline(action.entryId)
            is MainAction.CacheEntryOffline -> performCacheOffline(action.entryId)
            is MainAction.FetchFullArticle ->
                readerFeature.fetchFullArticle(action.entryId, host::showStatusMessage)
            MainAction.EvictPlayedOfflineEntries -> queueFeature.evictPlayedOffline()
            is MainAction.ToggleTagOnEntry ->
                host.repository.inbox.toggleTagOnItem(
                    itemId = action.entryId,
                    tagName = action.tagName,
                )
            is MainAction.UpdateReadProgress -> updateReadProgress(action.entryId, action.progress)
            is MainAction.SaveUrlOrFeed ->
                performSaveUrl(
                    url = action.url,
                    titleOverride = action.titleOverride,
                    tagCsv = action.tagCsv,
                    explicitMode = action.mode,
                    feedType = action.feedType,
                    showInInbox = action.showInInbox,
                )
            is MainAction.ToggleArchive,
            is MainAction.DeleteEntry,
            is MainAction.ArchiveVisibleEntries,
            is MainAction.LinkEntries,
            is MainAction.LinkRebroadcastEntries,
            is MainAction.UnlinkEntryPair,
            is MainAction.SplitEntryFromGroup,
            is MainAction.UnlinkRebroadcastEntry,
            is MainAction.DismissRebroadcastCue -> Unit
        }
    }

    private suspend fun updateReadProgress(entryId: String, progress: Double) {
        val activePlayer = host.playerController.state.value
        val isAudioActive = activePlayer.currentEntryId == entryId && activePlayer.hasActiveEpisode
        readerFeature.updateReadProgress(entryId, progress, isAudioActive)
    }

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
                ?: starCoordinator.begin(entryId, targetFavorite = true).also {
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
            starCoordinator.withEntryLock(entryId) { latestTarget ->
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
                        expectedFavorite = expectedFavorite,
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
                    expectedFavorite = expectedFavorite,
                    forceClear = true,
                    requiredStamp = ArchiveRevisionStamp.ZERO,
                )
            }
        }
    }

    internal fun reconcileOptimisticStars() {
        starCoordinator.reconcile()
    }

    private suspend fun performToggleOffline(entryId: String) {
        val prevEntry = host.repository.inbox.loadInboxEntry(entryId)
        val wasCached = prevEntry?.isCachedOffline == true
        val cached = host.repository.inbox.toggleOfflineCache(entryId)
        host.refreshOfflineSizes()
        if (cached && readerFeature.state.value.selectedReaderEntryId == entryId) {
            host.repository.inbox.hydrateItemContentIfNeeded(entryId)?.let { content ->
                readerFeature.applyReaderContentIfActive(entryId, content)
            }
        }
        val entry = host.repository.inbox.loadInboxEntry(entryId) ?: prevEntry
        val isAudio = entry?.isPlayableAudio == true
        if (wasCached && !cached) {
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
            return
        }
        val msg =
            when {
                cached && isAudio -> "Downloaded audio for offline playback"
                cached -> "Cached local copy"
                isAudio -> "Failed to download audio for offline playback"
                else -> "Failed to cache offline copy"
            }
        host.showStatusMessage(msg)
    }

    private suspend fun performCacheOffline(entryId: String) {
        val prevEntry = host.repository.inbox.loadInboxEntry(entryId)
        val cached = host.repository.inbox.cacheEntryOffline(entryId)
        host.refreshOfflineSizes()
        if (cached && readerFeature.state.value.selectedReaderEntryId == entryId) {
            host.repository.inbox.hydrateItemContentIfNeeded(entryId)?.let { content ->
                readerFeature.applyReaderContentIfActive(entryId, content)
            }
        }
        val entry = host.repository.inbox.loadInboxEntry(entryId) ?: prevEntry
        val isAudio = entry?.isPlayableAudio == true
        val isPdf = entry != null && isPdfLikeEntry(entry)
        val msg =
            when {
                cached && isAudio -> "Downloaded audio for offline playback"
                cached && isPdf -> "Downloaded PDF for offline reading"
                cached -> "Cached local copy"
                isAudio -> "Failed to download audio for offline playback"
                isPdf -> "Failed to download PDF"
                else -> "Failed to cache offline copy"
            }
        host.showStatusMessage(msg)
    }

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

    private suspend fun performSaveUrl(
        url: String,
        titleOverride: String?,
        tagCsv: String,
        explicitMode: AddSheetMode?,
        feedType: FeedType? = null,
        showInInbox: Boolean? = null,
    ) {
        val rawTrimmed = url.trim()
        if (rawTrimmed.isEmpty()) return
        val resolvedMode =
            explicitMode
                ?: if (isLikelyFeedUrl(normalizeUserSubmittedUrl(rawTrimmed))) {
                    AddSheetMode.SUBSCRIBE_FEED
                } else {
                    AddSheetMode.WANT_TO_READ
                }
        val cleanUrl =
            normalizeUserSubmittedUrl(
                rawInput = rawTrimmed,
                rewriteYoutubeFeedUrls = resolvedMode == AddSheetMode.SUBSCRIBE_FEED,
            )
        if (cleanUrl.isBlank()) return
        searchFeature.closeSearch()
        host.navController.closeSearch()
        readerFeature.closeReader()
        host.navController.closeReader()
        host.updateTransient {
            it.copy(
                activeModal = it.activeModal.clearAddSheet(),
                undoEvent = null,
            )
        }
        if (resolvedMode == AddSheetMode.SUBSCRIBE_FEED) {
            performSubscribeFeedAction(cleanUrl, titleOverride, feedType, showInInbox)
        } else {
            val created =
                host.repository.feeds.addUrlToWantToRead(
                    inputUrl = cleanUrl,
                    titleOverride = titleOverride,
                    tagCsv = tagCsv,
                )
            val queueLabel = created.queueTitle ?: "Want to Read"
            val cleanTitle = stripInlineMathDelimiters(created.title).take(SNACKBAR_TITLE_LIMIT)
            host.showStatusMessage("Added to $queueLabel · \"$cleanTitle\"")
        }
    }

    private suspend fun performSubscribeFeedAction(
        url: String,
        titleOverride: String?,
        feedType: FeedType? = null,
        showInInbox: Boolean? = null,
    ) {
        val hostLabel = extractCleanDomain(url).ifBlank { url }.take(SNACKBAR_TITLE_LIMIT)
        val kindLabel =
            when (feedType) {
                FeedType.PODCAST -> "podcast"
                FeedType.YOUTUBE -> "YouTube"
                else -> "RSS"
            }
        host.showStatusMessage("Finding $kindLabel feed for $hostLabel…")
        if (host.repository.feeds.hasBackgroundScope) {
            host.repository.feeds.subscribeFeedInBackground(
                inputUrl = url,
                titleOverride = titleOverride,
                feedType = feedType,
                showInInbox = showInInbox,
                onComplete = ::handleSubscribeFeedResult,
            )
        } else {
            val result =
                host.repository.feeds.discoverAndSubscribeFeed(
                    inputUrl = url,
                    titleOverride = titleOverride,
                    feedType = feedType,
                    showInInbox = showInInbox,
                )
            handleSubscribeFeedResult(result)
        }
    }

    private fun handleSubscribeFeedResult(result: Result<SaveUrlResult>) {
        result
            .onSuccess { saved ->
                val cleanTitle = stripInlineMathDelimiters(saved.title).take(SNACKBAR_TITLE_LIMIT)
                host.showStatusMessage("Subscribed \"$cleanTitle\"")
            }
            .onFailure { err ->
                host.showStatusMessage(err.message ?: "Could not subscribe to feed")
            }
    }

    private suspend fun performSetFeedAutoDownload(feedId: String, enabled: Boolean) {
        host.repository.feeds.setFeedAutoDownload(feedId = feedId, enabled = enabled)
        val msg =
            if (enabled) {
                "Auto-downloading new episodes for this podcast"
            } else {
                "Disabled auto-download for this podcast"
            }
        host.showStatusMessage(msg)
    }

    private suspend fun performSetFeedPlaybackSpeed(feedId: String, speed: Float?) {
        val clamped = speed?.let(::clampPlaybackSpeed)
        host.repository.feeds.setFeedPlaybackSpeed(feedId = feedId, speed = clamped)
        val currentEntryId = host.playerController.state.value.currentEntryId
        val activeEntry = currentEntryId?.let { id -> host.repository.inbox.loadInboxEntry(id) }
        if (activeEntry?.feedId == feedId && clamped != null) {
            host.playerController.setPlaybackSpeed(clamped)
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

internal class OptimisticStarCoordinator(private val host: MainViewModel) {
    private val stateLock = Any()
    private var nextOpId = 0L
    private val inFlightCounts = HashMap<String, Int>()
    private val latestTargets = HashMap<String, Boolean>()
    private val latestOpIds = HashMap<String, Long>()
    private val requiredStamps = HashMap<String, ArchiveRevisionStamp>()
    private val entryLocks = KeyedMutexMap<String>()
    private val _finishTick = MutableStateFlow(0L)
    val finishTick: StateFlow<Long> = _finishTick

    fun begin(entryId: String, targetFavorite: Boolean): Long =
        synchronized(stateLock) {
            nextOpId += 1L
            val id = nextOpId
            inFlightCounts[entryId] = (inFlightCounts[entryId] ?: 0) + 1
            latestTargets[entryId] = targetFavorite
            latestOpIds[entryId] = id
            requiredStamps.remove(entryId)
            id
        }

    suspend fun <T> withEntryLock(entryId: String, block: suspend (Boolean?) -> T): T =
        entryLocks.withKeyLock(entryId) {
            val latest = synchronized(stateLock) { latestTargets[entryId] }
            block(latest)
        }

    fun isCurrentTarget(entryId: String, opId: Long): Boolean =
        synchronized(stateLock) { latestOpIds[entryId] == opId }

    fun finish(
        entryId: String,
        opId: Long,
        expectedFavorite: Boolean,
        forceClear: Boolean = false,
        requiredStamp: ArchiveRevisionStamp = ArchiveRevisionStamp.ZERO,
    ) {
        val (remaining, wasLatestOp) =
            synchronized(stateLock) {
                recordFinishStateLocked(entryId, opId, forceClear, requiredStamp)
            }
        if (remaining == 0) {
            if (forceClear && wasLatestOp) {
                clearFavoriteIfIdle(entryId, expectedFavorite)
            } else {
                _finishTick.update { it + 1L }
                reconcile()
            }
        }
    }

    private fun recordFinishStateLocked(
        entryId: String,
        opId: Long,
        forceClear: Boolean,
        requiredStamp: ArchiveRevisionStamp,
    ): Pair<Int, Boolean> {
        val wasLatestOp = latestOpIds[entryId] == opId
        val next = ((inFlightCounts[entryId] ?: 1) - 1).coerceAtLeast(0)
        if (!forceClear && !requiredStamp.isZero) {
            val prev = requiredStamps[entryId]
            requiredStamps[entryId] = prev?.maxWith(requiredStamp) ?: requiredStamp
        }
        if (next == 0) {
            inFlightCounts.remove(entryId)
            latestTargets.remove(entryId)
            latestOpIds.remove(entryId)
            if (forceClear && wasLatestOp) {
                requiredStamps.remove(entryId)
            } else if (entryId !in requiredStamps) {
                requiredStamps[entryId] = ArchiveRevisionStamp.ZERO
            }
        } else {
            inFlightCounts[entryId] = next
        }
        return next to wasLatestOp
    }

    fun reconcile() {
        val removedStamps = HashMap<String, ArchiveRevisionStamp>()
        host.updateTransient { current ->
            removedStamps.clear()
            val currentOpt = current.optimisticFavorites
            if (currentOpt.isEmpty()) {
                current
            } else {
                collectSettledStamps(currentOpt.keys, removedStamps)
                if (removedStamps.isEmpty()) {
                    current
                } else {
                    current.copy(optimisticFavorites = currentOpt - removedStamps.keys)
                }
            }
        }
        if (removedStamps.isNotEmpty()) {
            synchronized(stateLock) {
                for ((id, stamp) in removedStamps) {
                    requiredStamps.remove(id, stamp)
                }
            }
        }
    }

    private fun collectSettledStamps(
        keys: Set<String>,
        out: MutableMap<String, ArchiveRevisionStamp>,
    ) {
        val streams = host.repository.domainStreams
        synchronized(stateLock) {
            for (id in keys) {
                val required = requiredStamps[id]
                val settled =
                    inFlightCounts[id] ?: 0 == 0 &&
                        required != null &&
                        streams.areActiveArchiveSlicesHydratedAt(required)
                if (settled) {
                    out[id] = checkNotNull(required)
                }
            }
        }
    }

    private fun clearFavoriteIfIdle(entryId: String, expectedFavorite: Boolean) {
        host.updateTransient { current ->
            val canClear =
                synchronized(stateLock) {
                    inFlightCounts[entryId] ?: 0 == 0 &&
                        requiredStamps[entryId] == null &&
                        current.optimisticFavorites[entryId] == expectedFavorite
                }
            if (canClear) {
                current.copy(optimisticFavorites = current.optimisticFavorites - entryId)
            } else {
                current
            }
        }
    }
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
    val restored = host.repository.inbox.cacheEntryOffline(entryId)
    host.refreshOfflineSizes()
    val msg = if (restored) "Restored local offline copy" else "Could not restore copy"
    host.showStatusMessage(msg)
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
