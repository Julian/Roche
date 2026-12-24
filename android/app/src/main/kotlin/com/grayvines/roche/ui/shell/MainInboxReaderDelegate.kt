package com.grayvines.roche.ui.shell

import com.grayvines.roche.core.extractCleanDomain
import com.grayvines.roche.core.isLikelyFeedUrl
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.ArchiveStateSnapshot
import com.grayvines.roche.data.BATCH_DISMISS_NEW_ITEMS_ARRIVED_MESSAGE
import com.grayvines.roche.data.BatchDismissOutcome
import com.grayvines.roche.data.SaveUrlResult
import com.grayvines.roche.data.feeds.normalizeUserSubmittedUrl
import com.grayvines.roche.data.settings.clampPlaybackSpeed
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.ui.boards.BoardsFeatureModel
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.queue.QueueFeatureModel
import com.grayvines.roche.ui.reader.ReaderFeatureModel
import com.grayvines.roche.ui.reader.isPdfLikeEntry
import com.grayvines.roche.ui.search.SearchFeatureModel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class MainInboxReaderDelegate(
    private val host: MainViewModel,
    private val queueFeature: QueueFeatureModel,
    private val readerFeature: ReaderFeatureModel,
    private val searchFeature: SearchFeatureModel,
    private val boardsFeature: BoardsFeatureModel,
) {
    private val starCoordinator = OptimisticStarCoordinator(host)

    internal fun prepareOptimisticToggleStar(
        entryId: String,
        currentFavorite: Boolean,
    ): suspend () -> Unit {
        val targetFav = !currentFavorite
        starCoordinator.begin(entryId, targetFav)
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
            )
        }
    }

    internal fun prepareOptimisticStarUndo(): (suspend () -> Unit)? {
        val pending =
            host.currentTransientState().undoEvent?.kind as? UndoActionKind.RestoreEntryStar
                ?: return null
        starCoordinator.begin(pending.entryId, targetFavorite = true)
        var claimed = false
        host.updateTransient { current ->
            if (current.undoEvent?.kind == pending) {
                claimed = true
                current.copy(
                    undoEvent = null,
                    optimisticFavorites = current.optimisticFavorites + (pending.entryId to true),
                )
            } else {
                current
            }
        }
        if (!claimed) {
            starCoordinator.finish(pending.entryId)
            return null
        }
        return {
            performRestoreEntryStar(
                entryId = pending.entryId,
                alreadyBegun = true,
                reportFailureBanner = true,
            )
        }
    }

    internal suspend fun executeEntryMutation(action: MainAction.EntryMutation) {
        when (action) {
            is MainAction.LinkEntries -> performLinkEntries(action.entryId, action.targetEntryId)
            is MainAction.UnlinkEntryPair ->
                performUnlinkEntryPair(action.entryId, action.targetEntryId)
            is MainAction.SplitEntryFromGroup -> performSplitEntryFromGroup(action.entryId)
            is MainAction.ArchiveVisibleEntries -> performArchiveVisibleEntries(action)
            else -> executeCoreEntryMutation(action)
        }
    }

    private suspend fun executeCoreEntryMutation(action: MainAction.EntryMutation) {
        when (action) {
            is MainAction.ToggleArchive -> performToggleArchive(action.entry)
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
            is MainAction.DeleteEntry -> performDeleteEntry(action.entryId)
            is MainAction.ArchiveVisibleEntries,
            is MainAction.LinkEntries,
            is MainAction.UnlinkEntryPair,
            is MainAction.SplitEntryFromGroup -> Unit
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
    ) {
        var failed = false
        try {
            runSuspendCatching {
                starCoordinator.withEntryLock(entryId) { latestTarget ->
                    val desired =
                        if (bannerAlreadyShown) latestTarget ?: targetFavorite else targetFavorite
                    host.repository.inbox.toggleStar(itemId = entryId, targetFavorite = desired)
                }
            }
                .onSuccess { starred ->
                    if (!bannerAlreadyShown) {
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
                }
                .onFailure { err ->
                    failed = true
                    host.showStatusMessage("Could not update star (${err.message ?: "error"})")
                }
        } finally {
            if (bannerAlreadyShown) {
                starCoordinator.finish(entryId, forceClear = failed)
            }
        }
    }

    internal suspend fun performRestoreEntryStar(
        entryId: String,
        alreadyBegun: Boolean = false,
        reportFailureBanner: Boolean = false,
    ) {
        if (!alreadyBegun) {
            starCoordinator.begin(entryId, targetFavorite = true)
            host.updateTransient { current ->
                current.copy(optimisticFavorites = current.optimisticFavorites + (entryId to true))
            }
        }
        var failed = false
        try {
            runSuspendCatching {
                starCoordinator.withEntryLock(entryId) { latestTarget ->
                    host.repository.inbox.toggleStar(
                        itemId = entryId,
                        targetFavorite = latestTarget ?: true,
                    )
                }
            }
                .onSuccess { host.showStatusMessage("Restored to Starred") }
                .onFailure { err ->
                    failed = true
                    if (reportFailureBanner) {
                        host.showStatusMessage("Could not undo (${err.message ?: "error"})")
                    } else {
                        throw err
                    }
                }
        } finally {
            starCoordinator.finish(entryId, forceClear = failed)
        }
    }

    internal fun reconcileOptimisticStars(persistedById: Map<String, Boolean>) {
        starCoordinator.reconcile(persistedById)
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

    private suspend fun performToggleArchive(entry: InboxEntry) {
        val targetDismiss = !entry.isDismissed
        val snapshot =
            host.repository.inbox.setArchiveStateWithSnapshot(
                itemId = entry.id,
                archived = targetDismiss,
            )
        if (targetDismiss) {
            val removedIds = buildSet {
                add(entry.id)
                addAll(host.repository.simulcast.getLiveLinkedSiblingIds(entry.id))
            }
            host.cleanupRemovedEntries(removedIds)
        }
        val previousStatus = snapshot?.previousStatus ?: entry.status
        val previousReadAt = snapshot?.previousReadAt ?: entry.readAt
        val wasFinished = snapshot?.wasFinished ?: entry.isFinished
        val previousProgress = snapshot?.previousProgress ?: entry.readProgress
        val label = resolveDismissSnackbarLabel(entry, targetDismiss, wasFinished)
        readerFeature.clearIfEntryMatches(entry.id)
        host.navController.closeReaderIfMatches(entry.id)
        host.updateTransient { current ->
            current.copy(
                activeModal = current.activeModal.clearEntryContext(),
                statusBanner = null,
                messageSequence = current.messageSequence + 1,
                undoEvent =
                    UndoActionEvent(
                        message =
                            "$label · ${stripInlineMathDelimiters(entry.title).take(SNACKBAR_TITLE_LIMIT)}",
                        kind =
                            UndoActionKind.RestoreEntryArchive(
                                itemId = entry.id,
                                previousStatus = previousStatus,
                                previousReadAt = previousReadAt,
                                wasFinished = wasFinished,
                                previousProgress = previousProgress,
                            ),
                    ),
            )
        }
    }

    private fun resolveDismissSnackbarLabel(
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

    private suspend fun performArchiveVisibleEntries(action: MainAction.ArchiveVisibleEntries) {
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

    private suspend fun performDeleteEntry(entryId: String) {
        host.repository.inbox
            .deleteItem(entryId)
            .onSuccess { title ->
                host.cleanupRemovedEntries(setOf(entryId))
                val cleanTitle = stripInlineMathDelimiters(title).take(SNACKBAR_TITLE_LIMIT)
                host.showStatusMessage("Deleted \"$cleanTitle\"")
            }
            .onFailure { error ->
                host.showStatusMessage("Delete failed (${error.message ?: "error"})")
            }
    }

    private suspend fun performLinkEntries(entryId: String, targetEntryId: String) {
        runSuspendCatching { host.repository.simulcast.linkEntries(entryId, targetEntryId) }
            .onSuccess {
                host.updateTransient { it.copy(activeModal = it.activeModal.clearLinkEntry()) }
                host.showStatusMessage("Linked counterparts")
            }
            .onFailure { error ->
                host.showStatusMessage("Could not link (${error.message ?: "error"})")
            }
    }

    private suspend fun performUnlinkEntryPair(entryId: String, targetEntryId: String) {
        runSuspendCatching { host.repository.simulcast.unlinkEntryPair(entryId, targetEntryId) }
            .onSuccess { host.showStatusMessage("Unlinked pair") }
            .onFailure { error ->
                host.showStatusMessage("Could not unlink (${error.message ?: "error"})")
            }
    }

    private suspend fun performSplitEntryFromGroup(entryId: String) {
        runSuspendCatching { host.repository.simulcast.splitEntryFromGroup(entryId) }
            .onSuccess { count ->
                host.updateTransient { it.copy(activeModal = it.activeModal.clearEntryContext()) }
                if (count > 0) {
                    host.showStatusMessage("Split from linked group")
                }
            }
            .onFailure { error ->
                host.showStatusMessage("Could not split (${error.message ?: "error"})")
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

internal suspend fun finishArchiveVisibleEntries(
    host: MainViewModel,
    snapshots: List<ArchiveStateSnapshot>,
    olderThanDays: Int?,
) {
    val dismissedItemIds = snapshots.mapTo(LinkedHashSet()) { it.itemId }
    val linkedSiblingIds =
        host.repository.simulcast.getDirectLiveLinkedSiblingIdsForEntries(dismissedItemIds)
    host.cleanupRemovedEntries(
        removedIds = dismissedItemIds + linkedSiblingIds,
        evictFromAudioQueue = false,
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
    private val inFlightCounts = mutableMapOf<String, Int>()
    private val latestTargets = mutableMapOf<String, Boolean>()
    private val entryMutexes = mutableMapOf<String, Mutex>()

    fun begin(entryId: String, targetFavorite: Boolean) {
        synchronized(inFlightCounts) {
            inFlightCounts[entryId] = (inFlightCounts[entryId] ?: 0) + 1
            latestTargets[entryId] = targetFavorite
        }
    }

    suspend fun <T> withEntryLock(entryId: String, block: suspend (Boolean?) -> T): T {
        val mutex = synchronized(entryMutexes) { entryMutexes.getOrPut(entryId) { Mutex() } }
        return mutex.withLock {
            val latest = synchronized(inFlightCounts) { latestTargets[entryId] }
            block(latest)
        }
    }

    fun finish(entryId: String, forceClear: Boolean = false) {
        val remaining =
            synchronized(inFlightCounts) {
                val next = ((inFlightCounts[entryId] ?: 1) - 1).coerceAtLeast(0)
                if (next == 0) {
                    inFlightCounts.remove(entryId)
                    latestTargets.remove(entryId)
                } else {
                    inFlightCounts[entryId] = next
                }
                next
            }
        if (remaining == 0) {
            val persistedFav = host.peekCachedEntry(entryId)?.isFavorite
            val settled =
                persistedFav != null &&
                    host.currentTransientState().optimisticFavorites[entryId] == persistedFav &&
                    host.repository.domainStreams.isStarSettledInActiveSlices(entryId, persistedFav)
            if (forceClear || settled) {
                host.updateTransient { current ->
                    current.copy(optimisticFavorites = current.optimisticFavorites - entryId)
                }
            }
        }
    }

    fun reconcile(persistedById: Map<String, Boolean>) {
        val currentOpt = host.currentTransientState().optimisticFavorites
        if (currentOpt.isEmpty()) return
        val settledIds =
            synchronized(inFlightCounts) {
                currentOpt.keys.filter { id ->
                    inFlightCounts[id] ?: 0 == 0 && persistedById[id] == currentOpt[id]
                }
            }
        if (settledIds.isNotEmpty()) {
            host.updateTransient { current ->
                current.copy(optimisticFavorites = current.optimisticFavorites - settledIds.toSet())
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
            restoreBoardDismiss(host, boardsFeature, kind)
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

private suspend fun restoreBoardDismiss(
    host: MainViewModel,
    boardsFeature: BoardsFeatureModel,
    kind: UndoActionKind.RestoreBoardDismiss,
) {
    host.repository.boards.undismissBoardItem(
        boardId = kind.boardId,
        externalId = kind.externalId,
        itemUrl = kind.itemUrl,
    )
    boardsFeature.restoreDismissedBoardItem(kind.boardId, kind.externalId)
    host.showStatusMessage("Restored story")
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
