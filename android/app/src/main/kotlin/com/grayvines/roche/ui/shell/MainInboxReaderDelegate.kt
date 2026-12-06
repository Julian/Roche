package com.grayvines.roche.ui.shell

import com.grayvines.roche.core.extractCleanDomain
import com.grayvines.roche.core.isLikelyFeedUrl
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.RocheRepository
import com.grayvines.roche.data.SaveUrlResult
import com.grayvines.roche.data.feeds.normalizeUserSubmittedUrl
import com.grayvines.roche.data.settings.clampPlaybackSpeed
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.ui.boards.BoardsFeatureModel
import com.grayvines.roche.ui.queue.QueueFeatureModel
import com.grayvines.roche.ui.reader.ReaderFeatureModel
import com.grayvines.roche.ui.reader.isPdfLikeEntry
import com.grayvines.roche.ui.search.SearchFeatureModel
import kotlinx.coroutines.flow.first

@Suppress("TooManyFunctions")
internal class MainInboxReaderDelegate(
    private val host: InboxReaderHost,
    private val queueFeature: QueueFeatureModel,
    private val readerFeature: ReaderFeatureModel,
    private val searchFeature: SearchFeatureModel,
    private val boardsFeature: BoardsFeatureModel,
) {
    internal val inFlightStarCounts = mutableMapOf<String, Int>()

    internal suspend fun execute(action: MainAction.InboxReaderMutation) {
        when (action) {
            is MainAction.EntryMutation -> executeEntryMutation(action)
            is MainAction.PlaybackMutation -> executePlaybackMutation(action)
            is MainAction.QueueFeedAudioMutation -> executeQueueFeedAudioMutation(action)
        }
    }

    private suspend fun executeEntryMutation(action: MainAction.EntryMutation) {
        when (action) {
            is MainAction.ToggleArchive -> performToggleArchive(action.entry)
            MainAction.UndoLastArchive -> performUndoArchive()
            MainAction.ArchiveVisibleEntries -> performArchiveVisibleEntries()
            is MainAction.ToggleStar -> performToggleStar(action.entryId)
            is MainAction.ToggleReadState -> performToggleReadState(action.entryId)
            is MainAction.ToggleOfflineCache -> performToggleOffline(action.entryId)
            is MainAction.CacheEntryOffline -> performCacheOffline(action.entryId)
            MainAction.EvictPlayedOfflineEntries -> queueFeature.evictPlayedOffline()
            is MainAction.ToggleTagOnEntry ->
                host.repository.toggleTagOnItem(itemId = action.entryId, tagName = action.tagName)
            is MainAction.UpdateReadProgress ->
                performUpdateReadProgress(action.entryId, action.progress)
            is MainAction.SaveUrlOrFeed ->
                performSaveUrl(
                    url = action.url,
                    titleOverride = action.titleOverride,
                    tagCsv = action.tagCsv,
                    explicitMode = action.mode,
                    feedType = action.feedType,
                )
            is MainAction.DeleteEntry -> performDeleteEntry(action.entryId)
        }
    }

    private suspend fun executePlaybackMutation(action: MainAction.PlaybackMutation) {
        when (action) {
            is MainAction.PlayAudioEntry ->
                performPlayAudioEntry(action.entryId, action.openFullscreen)
            MainAction.TogglePlayPause -> performTogglePlayPause()
            is MainAction.SeekPlayerToFraction ->
                host.playerController.seekToFraction(action.fraction)
            is MainAction.SeekPlayerToMs -> host.playerController.seekToMs(action.positionMs)
            is MainAction.SkipPlayerBySeconds ->
                host.playerController.skipBySeconds(action.deltaSeconds)
            MainAction.SkipToNextQueuedAudio -> performSkipToNextQueuedAudio()
            MainAction.DismissMiniPlayer -> performDismissMiniPlayer()
            is MainAction.SetPlaybackSpeed ->
                host.playbackOrchestrator.performSetPlaybackSpeed(
                    playerController = host.playerController,
                    speed = action.speed,
                    applyToCurrentPodcast = action.applyToCurrentPodcast,
                )
            is MainAction.SetRememberPodcastSpeed ->
                performSetRememberPodcastSpeed(action.feedId, action.enabled)
            is MainAction.SetSkipSilence -> performSetSkipSilence(action.enabled)
            is MainAction.SetSmartRewind -> performSetSmartRewind(action.enabled)
            is MainAction.SetSleepTimerMinutes -> performSetSleepTimerMinutes(action.minutes)
        }
    }

    private suspend fun performTogglePlayPause() {
        val smartRewind = host.settingsRepository.settings.first().smartRewindEnabled
        host.playerController.togglePlayPause(smartRewindEnabled = smartRewind)
    }

    private fun performDismissMiniPlayer() {
        host.playerController.flushCurrentProgressIfNeeded()
        host.playerController.stopAndClear()
        host.navController.closeFullscreenPlayer()
        host.updateTransient { it.copy(activeModal = it.activeModal.clearIfPlayerSheet()) }
    }

    private suspend fun performSetSkipSilence(enabled: Boolean) {
        host.settingsRepository.update { it.copy(skipSilenceEnabled = enabled) }
        host.playbackOrchestrator.syncPlayerFromLatestSettings(
            playerController = host.playerController,
            fallbackSkipSilence = enabled,
        )
    }

    private suspend fun performSetSmartRewind(enabled: Boolean) {
        host.settingsRepository.update { it.copy(smartRewindEnabled = enabled) }
        host.playbackOrchestrator.syncPlayerFromLatestSettings(
            playerController = host.playerController,
            fallbackSmartRewind = enabled,
        )
    }

    private suspend fun executeQueueFeedAudioMutation(action: MainAction.QueueFeedAudioMutation) {
        when (action) {
            is MainAction.SetFeedAutoDownload ->
                performSetFeedAutoDownload(action.feedId, action.enabled)
            is MainAction.SetFeedPlaybackSpeed ->
                performSetFeedPlaybackSpeed(action.feedId, action.speed)
            is MainAction.ToggleQueueMembership -> queueFeature.toggleMembership(action.entryId)
            is MainAction.AddToQueue -> queueFeature.addToQueue(action.entryId, action.playNext)
            is MainAction.RemoveFromQueue ->
                queueFeature.removeFromQueue(action.entryId, showBanner = true)
            is MainAction.MoveQueueItemUp -> queueFeature.moveUp(action.entryId)
            is MainAction.MoveQueueItemToTop -> queueFeature.moveToTop(action.entryId)
            is MainAction.ReorderQueue -> queueFeature.reorder(action.orderedEntryIds)
        }
    }

    internal suspend fun performPlayAudioEntry(
        entryId: String,
        openFullscreen: Boolean = true,
    ) {
        val played =
            host.playbackOrchestrator.playAudioEntry(
                playerController = host.playerController,
                entryId = entryId,
                toggleIfCurrent = !openFullscreen,
            )
        if (played) {
            if (openFullscreen) {
                readerFeature.closeReaderKeepingNotesFor(entryId)
                boardsFeature.cancelBoardReaderLoad()
                boardsFeature.clearBoardReaderState()
                host.navController.openFullscreenPlayer(entryId, closeReader = true)
                host.updateTransient { current -> current.copy(activeModal = null) }
            } else {
                host.updateTransient { current ->
                    current.copy(activeModal = current.activeModal.clearEntryContext())
                }
            }
        }
    }

    private suspend fun performSkipToNextQueuedAudio() {
        val wasIdle = !host.playerController.state.value.hasActiveEpisode
        val started = host.playbackOrchestrator.performSkipToNextQueuedAudio(host.playerController)
        if (started && wasIdle) {
            host.playerController.state.value.currentEntryId?.let { activeId ->
                host.navController.openFullscreenPlayer(activeId)
            }
            host.updateTransient { it.copy(activeModal = it.activeModal.clearIfPlayerSheet()) }
        }
    }

    internal suspend fun performToggleStar(
        entryId: String,
        targetFavorite: Boolean? = null,
        bannerAlreadyShown: Boolean = false,
    ) {
        var failed = false
        try {
            runSuspendCatching {
                host.repository.toggleStar(itemId = entryId, targetFavorite = targetFavorite)
            }
                .onSuccess { starred ->
                    if (!bannerAlreadyShown) {
                        host.showStatusMessage(if (starred) "Starred" else "Removed star")
                    }
                }
                .onFailure { err ->
                    failed = true
                    host.showStatusMessage("Could not update star (${err.message ?: "error"})")
                }
        } finally {
            if (bannerAlreadyShown) {
                clearSettledOptimisticStar(entryId, forceClear = failed)
            }
        }
    }

    private fun clearSettledOptimisticStar(entryId: String, forceClear: Boolean = false) {
        val remaining =
            synchronized(inFlightStarCounts) {
                val next = ((inFlightStarCounts[entryId] ?: 1) - 1).coerceAtLeast(0)
                if (next == 0) {
                    inFlightStarCounts.remove(entryId)
                } else {
                    inFlightStarCounts[entryId] = next
                }
                next
            }
        if (remaining == 0) {
            val persistedFav =
                host.repository.latestSnapshot
                    ?.entries
                    ?.firstOrNull { it.id == entryId }
                    ?.isFavorite
            val settled =
                persistedFav != null &&
                    host.currentTransientState().optimisticFavorites[entryId] == persistedFav
            if (forceClear || settled) {
                host.updateTransient { current ->
                    current.copy(optimisticFavorites = current.optimisticFavorites - entryId)
                }
            }
        }
    }

    internal fun reconcileOptimisticStars(persistedById: Map<String, Boolean>) {
        val currentOpt = host.currentTransientState().optimisticFavorites
        if (currentOpt.isEmpty()) return
        val settledIds =
            synchronized(inFlightStarCounts) {
                currentOpt.keys.filter { id ->
                    inFlightStarCounts[id] ?: 0 == 0 && persistedById[id] == currentOpt[id]
                }
            }
        if (settledIds.isNotEmpty()) {
            host.updateTransient { current ->
                current.copy(optimisticFavorites = current.optimisticFavorites - settledIds.toSet())
            }
        }
    }

    private suspend fun performToggleReadState(entryId: String) {
        val isRead = host.repository.toggleReadState(entryId)
        host.updateTransient {
            it.copy(
                activeModal = it.activeModal.clearEntryContext(),
                undoEvent = null,
                statusBanner = if (isRead) "Marked as read" else "Marked as unread",
                messageSequence = it.messageSequence + 1,
            )
        }
    }

    private suspend fun performToggleOffline(entryId: String) {
        val prevEntry = host.latestEntries().firstOrNull { it.id == entryId }
        val wasCached = prevEntry?.isCachedOffline == true
        val cached = host.repository.toggleOfflineCache(entryId)
        host.refreshOfflineSizes()
        if (cached && readerFeature.state.value.selectedReaderEntryId == entryId) {
            host.repository.hydrateItemContentIfNeeded(entryId)?.let { content ->
                readerFeature.applyReaderContentIfActive(entryId, content)
            }
        }
        val entry = host.latestEntries().firstOrNull { it.id == entryId } ?: prevEntry
        val isAudio = entry?.isPlayableAudio == true
        if (wasCached && !cached) {
            val evictedLabel = if (isAudio) "Removed audio download" else "Removed offline copy"
            val titlePart = entry?.title?.take(SNACKBAR_TITLE_LIMIT)?.let { " · $it" }.orEmpty()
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
        val prevEntry = host.latestEntries().firstOrNull { it.id == entryId }
        val cached = host.repository.cacheEntryOffline(entryId)
        host.refreshOfflineSizes()
        if (cached && readerFeature.state.value.selectedReaderEntryId == entryId) {
            host.repository.hydrateItemContentIfNeeded(entryId)?.let { content ->
                readerFeature.applyReaderContentIfActive(entryId, content)
            }
        }
        val entry = host.latestEntries().firstOrNull { it.id == entryId } ?: prevEntry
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
            host.repository.setArchiveStateWithSnapshot(
                itemId = entry.id,
                archived = targetDismiss,
            )
        if (targetDismiss) {
            host.cleanupRemovedEntries(setOf(entry.id))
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
                        message = "$label · ${entry.title.take(SNACKBAR_TITLE_LIMIT)}",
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
        runSuspendCatching { executeUndoKind(event.kind) }
            .onFailure { err ->
                host.showStatusMessage("Could not undo (${err.message ?: "error"})")
            }
    }

    private suspend fun executeUndoKind(kind: UndoActionKind) {
        when (kind) {
            is UndoActionKind.RestoreEntryArchive -> {
                host.repository.restoreStatus(
                    itemId = kind.itemId,
                    status = kind.previousStatus,
                    readAt = kind.previousReadAt,
                    wasFinished = kind.wasFinished,
                    previousProgress = kind.previousProgress,
                )
                host.showStatusMessage("Restored entry")
            }
            is UndoActionKind.RestoreBatchArchive -> {
                host.repository.restoreArchiveSnapshots(kind.batchSnapshots)
                host.showStatusMessage("Restored ${kind.batchSnapshots.size} entries")
            }
            is UndoActionKind.RestoreCollectionEntry -> {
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
            is UndoActionKind.UndoMoveCollectionEntry -> {
                executeUndoMoveCollectionEntry(host, kind)
            }
            is UndoActionKind.RestoreQueueItem -> {
                queueFeature.restoreQueueItemAtIndex(kind.entryId, kind.previousIndex)
                host.showStatusMessage("Restored to Audio Up Next")
            }
            is UndoActionKind.RestoreOfflineCache -> {
                val restored = host.repository.cacheEntryOffline(kind.entryId)
                host.refreshOfflineSizes()
                val msg = if (restored) "Restored local offline copy" else "Could not restore copy"
                host.showStatusMessage(msg)
            }
            is UndoActionKind.RestoreBoardDismiss -> {
                host.repository.undismissBoardItem(
                    boardId = kind.boardId,
                    externalId = kind.externalId,
                    itemUrl = kind.itemUrl,
                )
                boardsFeature.restoreDismissedBoardItem(kind.boardId, kind.externalId)
                host.showStatusMessage("Restored story")
            }
        }
    }

    private suspend fun performArchiveVisibleEntries() {
        val local = host.currentTransientState()
        val nav = host.navController.current()
        val selectedTag = nav.selectedTag
        val selectedFeedId = nav.selectedFeedId
        val searchQuery = searchFeature.state.value.searchQuery
        val entries = applyOptimisticFavorites(host.latestEntries(), local.optimisticFavorites)
        val visible =
            RocheRepository.filterEntries(
                entries = entries,
                filter = local.activeFilter,
                searchQuery = searchQuery,
                selectedTag = selectedTag,
                selectedFeedId = selectedFeedId,
            )
        val newIds = visible.filter { it.isNew }.map { it.id }
        if (newIds.isEmpty()) return
        val snapshots =
            host.repository.archiveBatchWithSnapshots(
                entryIds = newIds,
                feedId = selectedFeedId,
                allUnread =
                    selectedFeedId == null &&
                        selectedTag == null &&
                        searchQuery.isBlank() &&
                        local.activeFilter == InboxFilter.UNREAD,
            )
        if (snapshots.isEmpty()) return
        val dismissedIds = snapshots.map { it.itemId }.toSet()
        host.cleanupRemovedEntries(dismissedIds)
        val dismissedCount = snapshots.size
        val noun = entryCountNoun(dismissedCount)
        host.showUndoAction(
            UndoActionEvent(
                message = "Dismissed $dismissedCount $noun",
                kind = UndoActionKind.RestoreBatchArchive(snapshots),
            )
        )
    }

    private suspend fun performUpdateReadProgress(entryId: String, progress: Double) {
        val activePlayer = host.playerController.state.value
        val isAudioActiveForEntry =
            activePlayer.currentEntryId == entryId && activePlayer.hasActiveEpisode
        if (!isAudioActiveForEntry) {
            host.repository.updateReadProgress(
                itemId = entryId,
                progress = progress,
                fromAudioPlayback = false,
            )
        }
    }

    private suspend fun performSaveUrl(
        url: String,
        titleOverride: String?,
        tagCsv: String,
        explicitMode: AddSheetMode?,
        feedType: FeedType? = null,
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
            performSubscribeFeedAction(cleanUrl, titleOverride, feedType)
        } else {
            val created =
                host.repository.addUrlToWantToRead(
                    inputUrl = cleanUrl,
                    titleOverride = titleOverride,
                    tagCsv = tagCsv,
                )
            val queueLabel = created.queueTitle ?: "Want to Read"
            host.showStatusMessage(
                "Added to $queueLabel · \"${created.title.take(SNACKBAR_TITLE_LIMIT)}\""
            )
        }
    }

    private suspend fun performSubscribeFeedAction(
        url: String,
        titleOverride: String?,
        feedType: FeedType? = null,
    ) {
        val hostLabel = extractCleanDomain(url).ifBlank { url }.take(SNACKBAR_TITLE_LIMIT)
        val kindLabel =
            when (feedType) {
                FeedType.PODCAST -> "podcast"
                FeedType.YOUTUBE -> "YouTube"
                else -> "RSS"
            }
        host.showStatusMessage("Finding $kindLabel feed for $hostLabel…")
        if (host.repository.hasBackgroundScope) {
            host.repository.subscribeFeedInBackground(
                inputUrl = url,
                titleOverride = titleOverride,
                feedType = feedType,
                onComplete = ::handleSubscribeFeedResult,
            )
        } else {
            val result =
                host.repository.discoverAndSubscribeFeed(
                    inputUrl = url,
                    titleOverride = titleOverride,
                    feedType = feedType,
                )
            handleSubscribeFeedResult(result)
        }
    }

    private fun handleSubscribeFeedResult(result: Result<SaveUrlResult>) {
        result
            .onSuccess { saved ->
                host.showStatusMessage("Subscribed \"${saved.title.take(SNACKBAR_TITLE_LIMIT)}\"")
            }
            .onFailure { err ->
                host.showStatusMessage(err.message ?: "Could not subscribe to feed")
            }
    }

    private suspend fun performDeleteEntry(entryId: String) {
        host.repository
            .deleteItem(entryId)
            .onSuccess { title ->
                host.cleanupRemovedEntries(setOf(entryId))
                host.showStatusMessage("Deleted \"${title.take(SNACKBAR_TITLE_LIMIT)}\"")
            }
            .onFailure { error ->
                host.showStatusMessage("Delete failed (${error.message ?: "error"})")
            }
    }

    private fun performSetSleepTimerMinutes(minutes: Int?) {
        host.playerController.setSleepTimerMinutes(minutes)
        val msg = if (minutes == null) "Sleep timer off" else "Sleep timer set for ${minutes}m"
        host.showStatusMessage(msg)
    }

    private suspend fun performSetRememberPodcastSpeed(feedId: String, enabled: Boolean) {
        val currentSpeed = host.playerController.state.value.playbackSpeed
        host.repository.setFeedPlaybackSpeed(
            feedId = feedId,
            speed = if (enabled) currentSpeed else null,
        )
    }

    private suspend fun performSetFeedAutoDownload(feedId: String, enabled: Boolean) {
        host.repository.setFeedAutoDownload(feedId = feedId, enabled = enabled)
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
        host.repository.setFeedPlaybackSpeed(feedId = feedId, speed = clamped)
        val currentEntryId = host.playerController.state.value.currentEntryId
        val activeEntry = currentEntryId?.let { id ->
            host.latestEntries().firstOrNull { it.id == id }
        }
        if (activeEntry?.feedId == feedId && clamped != null) {
            host.playerController.setPlaybackSpeed(clamped)
        }
    }
}

internal suspend fun executeUndoMoveCollectionEntry(
    host: InboxReaderHost,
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
