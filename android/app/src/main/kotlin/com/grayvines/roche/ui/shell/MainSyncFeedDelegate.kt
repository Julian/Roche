package com.grayvines.roche.ui.shell

import com.grayvines.roche.core.normalizeTagName
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.ArchiveStateSnapshot
import com.grayvines.roche.data.BATCH_DISMISS_NEW_ITEMS_ARRIVED_MESSAGE
import com.grayvines.roche.data.FeedPausedException
import com.grayvines.roche.data.FeedRefreshSkippedException
import com.grayvines.roche.data.PAUSED_FEED_REFRESH_MESSAGE
import com.grayvines.roche.data.SyncFallbackOutcome
import com.grayvines.roche.data.feeds.DEFAULT_YT_BACKFILL_MAX_PAGES
import com.grayvines.roche.data.feeds.YoutubeBackfillCursor
import com.grayvines.roche.data.feeds.YoutubeBackfillPartialFailureException
import com.grayvines.roche.data.feeds.YoutubeBackfillResult
import com.grayvines.roche.data.feeds.matchesFeed
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.ProblemDetailsException
import com.grayvines.roche.data.remote.RocheProblemTypes
import com.grayvines.roche.data.remote.formatProblemDetailsMessage
import com.grayvines.roche.data.settings.normalizeServerUrl
import com.grayvines.roche.data.sync.IncompleteSyncException
import com.grayvines.roche.data.sync.SyncDelta
import com.grayvines.roche.formatOpmlViewImportMessage
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.settings.AntennaPodImportCoordinator
import com.grayvines.roche.ui.settings.ConfigSaveFeedback
import com.grayvines.roche.ui.settings.SettingsFeatureModel
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first

private class TrackedForegroundSync(val job: Job) {
    @Volatile var cancelledByUser: Boolean = false
}

private class TrackedFeedRefresh(val token: Long, val job: Job?)

internal class AcquiredFeedRefresh(val token: Long, val previousJob: Job?)

internal class FeedRefreshTracker(private val host: MainViewModel) {
    private val lock = Any()
    private val activeByFeedId = HashMap<String, TrackedFeedRefresh>()
    private var nextToken = 0L

    internal fun acquire(
        feedId: String,
        supersedeExisting: Boolean,
        job: Job?,
    ): AcquiredFeedRefresh? {
        val acquired =
            synchronized(lock) {
                val existing = activeByFeedId[feedId]
                if (existing != null && !supersedeExisting) return null
                val token = ++nextToken
                activeByFeedId[feedId] = TrackedFeedRefresh(token = token, job = job)
                AcquiredFeedRefresh(token = token, previousJob = existing?.job)
            }
        syncRefreshingFlag(feedId)
        return acquired
    }

    internal fun isCurrent(feedId: String, token: Long): Boolean =
        synchronized(lock) { activeByFeedId[feedId]?.token == token }

    internal fun release(feedId: String, token: Long) {
        synchronized(lock) {
            if (activeByFeedId[feedId]?.token == token) {
                activeByFeedId.remove(feedId)
            }
        }
        syncRefreshingFlag(feedId)
    }

    internal fun cancel(feedId: String) {
        val active = synchronized(lock) { activeByFeedId.remove(feedId) }
        syncRefreshingFlag(feedId)
        active?.job?.cancel()
    }

    private fun syncRefreshingFlag(feedId: String) {
        host.updateTransient { current ->
            val isRefreshing = synchronized(lock) { feedId in activeByFeedId }
            val flagged = feedId in current.refreshingFeedIds
            when {
                isRefreshing && !flagged ->
                    current.copy(refreshingFeedIds = current.refreshingFeedIds + feedId)
                !isRefreshing && flagged ->
                    current.copy(refreshingFeedIds = current.refreshingFeedIds - feedId)
                else -> current
            }
        }
    }
}

internal class MainSyncFeedDelegate(
    private val host: MainViewModel,
    private val settingsFeature: SettingsFeatureModel,
    private val antennaPodImport: AntennaPodImportCoordinator,
) {
    private val backfillGenerations = ConcurrentHashMap<String, Long>()
    private val feedRefreshTracker = FeedRefreshTracker(host)
    private val foregroundSyncLock = Any()
    private var activeForegroundSync: TrackedForegroundSync? = null

    internal fun cancelForegroundSync() {
        val foregroundRun =
            synchronized(foregroundSyncLock) {
                activeForegroundSync?.also { run ->
                    if (run.job.isActive) {
                        run.cancelledByUser = true
                    }
                }
            }
        val cancelledActive = host.repository.sync.cancelActiveSync()
        foregroundRun?.job?.takeIf { it.isActive }?.cancel()
        if (foregroundRun == null && cancelledActive) {
            host.showStatusMessage(SYNC_STOPPED_MESSAGE)
        }
    }

    private fun currentBackfillGen(feedId: String): Long = backfillGenerations[feedId] ?: 0L

    private fun invalidateBackfillFeed(feedId: String) {
        backfillGenerations.compute(feedId) { _, prev -> (prev ?: 0L) + 1L }
    }

    internal suspend fun execute(action: MainAction.FeedSyncAction) {
        when (action) {
            is MainAction.FeedManagementAction -> executeFeedManagementAction(action)
            is MainAction.SimulcastFeedAction -> executeSimulcastFeedAction(host, action)
            is MainAction.SyncTriggerAction -> executeSyncTriggerAction(action)
        }
    }

    private suspend fun executeFeedManagementAction(action: MainAction.FeedManagementAction) {
        when (action) {
            is MainAction.ImportOpml -> performImportOpml(action.opmlXml)
            is MainAction.PreviewAntennaPodImport ->
                antennaPodImport.preview(action.backupFile, action.displayName)
            MainAction.ConfirmAntennaPodImport -> antennaPodImport.confirm()
            MainAction.DismissAntennaPodImport -> antennaPodImport.dismiss()
            is MainAction.RefreshFeed -> performRefreshFeed(action.feedId)
            is MainAction.BackfillYoutubeFeed ->
                performBackfillYoutubeFeed(action.feedId, silent = action.silent)
            is MainAction.RenameFeed -> performRenameFeed(host, action.feedId, action.newTitle)
            is MainAction.UpdateFeedUrl -> performUpdateFeedUrl(action.feedId, action.newUrl)
            is MainAction.FeedSettingsAction -> executeFeedSettingsAction(action)
            is MainAction.ApplyTagToFeed ->
                performApplyTagToFeed(host, action.feedId, action.tagName)
            is MainAction.ArchiveFeedUnread -> performArchiveFeedUnread(action)
            is MainAction.ToggleFeedArchive ->
                performToggleFeedArchive(host, action.feedId, feedRefreshTracker::cancel)
            is MainAction.DeleteFeed -> performDeleteFeed(action.feedId)
        }
    }

    private suspend fun executeFeedSettingsAction(action: MainAction.FeedSettingsAction) {
        when (action) {
            is MainAction.SetFeedType -> performSetFeedType(host, action.feedId, action.feedType)
            is MainAction.SetFeedIncludeShorts ->
                performSetFeedIncludeShorts(
                    host = host,
                    feedId = action.feedId,
                    includeShorts = action.includeShorts,
                    invalidateBackfill = ::invalidateBackfillFeed,
                )
            is MainAction.SetFeedFetchFullContent ->
                performSetFeedFetchFullContent(host, action.feedId, action.fetchFullContent)
            is MainAction.SetFeedShowInInbox ->
                performSetFeedShowInInbox(host, action.feedId, action.showInInbox)
            is MainAction.UpdatePodcastFeedSettings ->
                performUpdatePodcastSettings(
                    host = host,
                    feedId = action.feedId,
                    settings = action.settings,
                    statusMessage = action.statusMessage,
                )
        }
    }

    private suspend fun executeSyncTriggerAction(action: MainAction.SyncTriggerAction) {
        when (action) {
            MainAction.SyncNow ->
                performSync(
                    errorPolicy = SyncErrorPolicy.SHOW_BANNER,
                    requirePairedWhenServerConfigured = true,
                )
            MainAction.ManualRefresh -> performManualRefresh()
            MainAction.PollFeedsOnDeviceNow -> performPollFeedsOnDevice()
            is MainAction.SyncWithServerConfig -> performSyncWithServerConfig(action)
            MainAction.StartupSyncIfConfigured -> performStartupSync()
            MainAction.CancelSync -> cancelForegroundSync()
        }
    }

    internal suspend fun performImportOpml(opmlXml: String) {
        if (!host.tryAcquireSyncLock()) {
            host.showStatusMessage(
                "Another sync or import is already running — try again once sync finishes"
            )
            return
        }
        try {
            host.repository.feeds
                .importOpml(opmlXml)
                .onSuccess { importedCount ->
                    host.showStatusMessage(formatOpmlViewImportMessage(importedCount))
                }
                .onFailure { error ->
                    host.showStatusMessage(
                        "OPML import failed (${formatErrorDetail(error, "error")})"
                    )
                }
        } finally {
            host.updateTransient { it.copy(isSyncing = false) }
        }
    }

    private suspend fun performRefreshFeed(
        feedId: String,
        supersedeExisting: Boolean = false,
        onStarted: (() -> Unit)? = null,
        postUrlUpdate: Boolean = false,
    ) {
        val currentJob = coroutineContext[Job]
        val acquired = feedRefreshTracker.acquire(feedId, supersedeExisting, currentJob) ?: return
        try {
            if (acquired.previousJob != null && acquired.previousJob !== currentJob) {
                acquired.previousJob.cancel()
                acquired.previousJob.join()
            }
            val shouldRun =
                feedRefreshTracker.isCurrent(feedId, acquired.token) &&
                    (!postUrlUpdate || host.repository.feeds.isFeedActive(feedId))
            if (shouldRun) {
                onStarted?.invoke()
                executeTrackedFeedRefresh(feedId, acquired.token, postUrlUpdate)
            }
        } finally {
            feedRefreshTracker.release(feedId, acquired.token)
        }
    }

    private suspend fun executeTrackedFeedRefresh(
        feedId: String,
        token: Long,
        postUrlUpdate: Boolean,
    ) {
        host.repository.feeds
            .refreshFeed(feedId)
            .onSuccess { title ->
                if (feedRefreshTracker.isCurrent(feedId, token)) {
                    val cleanTitle = stripInlineMathDelimiters(title).take(SNACKBAR_TITLE_LIMIT)
                    val message =
                        if (postUrlUpdate) {
                            "$STATUS_UPDATED_FEED_URL · Refreshed \"$cleanTitle\""
                        } else {
                            "Refreshed \"$cleanTitle\""
                        }
                    host.showFeedStatusFeedback(feedId = feedId, message = message)
                }
            }
            .onFailure { error ->
                if (feedRefreshTracker.isCurrent(feedId, token)) {
                    reportFeedRefreshFailure(
                        host = host,
                        feedId = feedId,
                        error = error,
                        postUrlUpdate = postUrlUpdate,
                    )
                }
            }
    }

    private suspend fun performBackfillYoutubeFeed(feedId: String, silent: Boolean = false) {
        if (host.currentTransientState().backfillingFeedId != null) return
        val liveIdentity = host.repository.feeds.loadFeedBackfillIdentity(feedId) ?: return
        val current = host.currentTransientState()
        val rawCursor = current.feedBackfillCursors[feedId]
        val existingCursor = rawCursor?.takeIf { cursor ->
            cursor.matchesFeed(liveIdentity.first, liveIdentity.second)
        }
        if (!canStartYoutubeBackfill(current.backfillingFeedId, existingCursor, silent)) {
            if (!silent && existingCursor?.hasMore == false) {
                host.showFeedStatusFeedback(feedId, "All available videos loaded")
            }
            return
        }
        val startGeneration = currentBackfillGen(feedId)
        val isStillValid = { currentBackfillGen(feedId) == startGeneration }
        beginYoutubeBackfillState(host, feedId, rawCursor != null && existingCursor == null)
        runYoutubeBackfillRequest(
            feedId = feedId,
            existingCursor = existingCursor,
            liveIdentity = liveIdentity,
            silent = silent,
            isStillValid = isStillValid,
        )
    }

    private suspend fun runYoutubeBackfillRequest(
        feedId: String,
        existingCursor: YoutubeBackfillCursor?,
        liveIdentity: Pair<String, Boolean>,
        silent: Boolean,
        isStillValid: () -> Boolean,
    ) {
        val requestCursor = existingCursor?.takeIf {
            !it.continuation.isNullOrBlank() && !it.apiKey.isNullOrBlank()
        }
        try {
            runSuspendCatching {
                host.repository.feeds.backfillYoutubeFeed(
                    feedId = feedId,
                    cursor = requestCursor,
                    maxPages = DEFAULT_YT_BACKFILL_MAX_PAGES,
                    skipKnownPages = true,
                )
            }
                .onSuccess { outcome ->
                    applyBackfillSuccess(host, feedId, outcome, silent, isStillValid)
                }
                .onFailure { error ->
                    val failedBaseCursor =
                        (error as? YoutubeBackfillPartialFailureException)?.progressedCursor
                            ?: existingCursor
                    applyBackfillFailure(
                        host = host,
                        feedId = feedId,
                        existingCursor = failedBaseCursor,
                        detail = formatErrorDetail(error, FALLBACK_UNREACHABLE),
                        isStillValid = isStillValid,
                        feedUrl = liveIdentity.first,
                        includeShorts = liveIdentity.second,
                    )
                }
        } finally {
            if (host.currentTransientState().backfillingFeedId == feedId) {
                host.updateTransient { it.copy(backfillingFeedId = null) }
            }
        }
    }

    private suspend fun performUpdateFeedUrl(feedId: String, newUrl: String) {
        host.repository.feeds
            .updateFeedUrl(feedId = feedId, rawNewUrl = newUrl)
            .onSuccess { (_, changed) -> handleFeedUrlUpdateSuccess(feedId, changed) }
            .onFailure { error ->
                host.showFeedStatusFeedback(
                    feedId = feedId,
                    message = "Feed URL update failed (${formatErrorDetail(error, "invalid URL")})",
                    isError = true,
                    draftSettlement = FeedDraftField.URL to FeedDraftSettlementKind.FAILED,
                )
            }
    }

    private suspend fun handleFeedUrlUpdateSuccess(feedId: String, changed: Boolean) {
        if (!changed) {
            host.showFeedStatusFeedback(
                feedId = feedId,
                message = "Feed URL is unchanged",
                draftSettlement = FeedDraftField.URL to FeedDraftSettlementKind.UNCHANGED,
            )
            return
        }
        invalidateBackfillFeed(feedId)
        host.updateTransient { state ->
            state.copy(feedBackfillCursors = state.feedBackfillCursors - feedId)
        }
        if (!host.repository.feeds.isFeedActive(feedId)) {
            host.showFeedStatusFeedback(feedId = feedId, message = STATUS_UPDATED_FEED_URL)
            return
        }
        performRefreshFeed(
            feedId = feedId,
            supersedeExisting = true,
            onStarted = {
                host.showFeedStatusFeedback(
                    feedId = feedId,
                    message = "$STATUS_UPDATED_FEED_URL — refreshing…",
                )
            },
            postUrlUpdate = true,
        )
    }

    internal suspend fun performArchiveFeedUnread(
        action: MainAction.ArchiveFeedUnread,
        startedSeq: Long = host.currentTransientState().messageSequence,
    ) {
        runSuspendCatching {
            host.awaitPendingArchiveWrites()
            val outcome =
                host.repository.inbox.archiveBatchWithOutcome(
                    entryIds = emptyList(),
                    feedId = action.feedId,
                    allUnread = false,
                    olderThanDays = action.olderThanDays,
                    cutoffIso = action.cutoffIso,
                    expectedMaxCount = action.expectedMaxCount,
                )
            if (outcome.abortedNewItemsArrived) {
                host.clearStatusBannerIfMatching(STATUS_DISMISSING, startedSeq)
                host.showFeedStatusFeedback(
                    feedId = action.feedId,
                    message = BATCH_DISMISS_NEW_ITEMS_ARRIVED_MESSAGE,
                    isError = true,
                )
            } else if (outcome.snapshots.isNotEmpty()) {
                finishArchiveFeedUnread(outcome.snapshots, action.olderThanDays)
            } else {
                host.clearStatusBannerIfMatching(STATUS_DISMISSING, startedSeq)
            }
        }
            .onFailure { err ->
                host.clearStatusBannerIfMatching(STATUS_DISMISSING, startedSeq)
                host.showFeedStatusFeedback(
                    feedId = action.feedId,
                    message = "Could not dismiss (${formatErrorDetail(err, "error")})",
                    isError = true,
                )
            }
    }

    private suspend fun finishArchiveFeedUnread(
        snapshots: List<ArchiveStateSnapshot>,
        olderThanDays: Int?,
    ) {
        val dismissedItemIds = snapshots.mapTo(LinkedHashSet()) { it.itemId }
        val linkedSiblingIds =
            host.repository.simulcast.getDirectLiveLinkedSiblingIdsForEntries(dismissedItemIds) +
                host.repository.rebroadcast.getSatisfiedRebroadcastIdsForEntries(dismissedItemIds)
        val allDismissed = dismissedItemIds + linkedSiblingIds
        patchEntryCachesForIds(host, allDismissed) { entry ->
            if (entry.isNew) {
                entry.copy(status = com.grayvines.roche.model.ItemStatus.ARCHIVED)
            } else {
                entry
            }
        }
        host.cleanupRemovedEntries(
            removedIds = allDismissed,
            evictFromAudioQueue = false,
            evictFromRecentCache = false,
        )
        val count = snapshots.size
        val noun = entryCountNoun(count)
        val suffix = olderThanDays?.let { " older than $it days" }.orEmpty()
        host.showUndoAction(
            UndoActionEvent(
                message = "Dismissed ${formatIntegerCount(count)} $noun$suffix in feed",
                kind = UndoActionKind.RestoreBatchArchive(snapshots),
            )
        )
    }

    private suspend fun performDeleteFeed(feedId: String) {
        invalidateBackfillFeed(feedId)
        feedRefreshTracker.cancel(feedId)
        host.locallyDeletingFeedIds.add(feedId)
        try {
            val feedEntryIds = host.repository.inbox.loadLiveEntryIdsForFeed(feedId).toSet()
            host.repository.feeds
                .deleteFeed(feedId)
                .onSuccess { title ->
                    invalidateBackfillFeed(feedId)
                    feedRefreshTracker.cancel(feedId)
                    if (feedEntryIds.isNotEmpty()) {
                        host.cleanupRemovedEntries(
                            removedIds = feedEntryIds,
                            closeCatalogDetail = true,
                        )
                    }
                    host.navController.clearDeletedFeedScope(feedId)
                    host.updateTransient { current ->
                        applyDeletedFeedState(current = current, feedId = feedId, title = title)
                    }
                }
                .onFailure { error ->
                    host.showStatusMessage(
                        "Unsubscribe failed (${formatErrorDetail(error, "error")})"
                    )
                }
        } finally {
            host.locallyDeletingFeedIds.remove(feedId)
        }
    }

    private fun applyDeletedFeedState(
        current: TransientUiState,
        feedId: String,
        title: String,
    ): TransientUiState =
        current.copy(
            feedBackfillCursors = current.feedBackfillCursors - feedId,
            undoEvent = null,
            statusBanner = "Unsubscribed from \"${title.take(SNACKBAR_TITLE_LIMIT)}\"",
            messageSequence = current.messageSequence + 1,
        )

    private suspend fun performSyncWithServerConfig(action: MainAction.SyncWithServerConfig) {
        host.refreshLocalNetworkTier()
        settingsFeature.updateServerConfig(
            MainAction.UpdateServerConfig(
                serverUrl = action.serverUrl,
                bearerToken = action.bearerToken,
                feedback = ConfigSaveFeedback.SILENT,
            )
        )
        if (normalizeServerUrl(action.serverUrl).isBlank()) {
            host.showStatusMessage("Configure Server URL in Settings")
            return
        }
        performSync(
            errorPolicy = SyncErrorPolicy.SHOW_BANNER,
            requirePairedWhenServerConfigured = true,
        )
        host.refreshLocalNetworkTier()
    }

    private suspend fun performStartupSync() {
        host.refreshLocalNetworkTier()
        host.awaitInitialLoad()
        val currentSettings = host.settingsRepository.settings.first()
        val isConfigured =
            currentSettings.serverUrl.isNotBlank() && currentSettings.bearerToken.isNotBlank()
        if (isConfigured && host.repository.sync.currentNetworkTier() != NetworkTier.OFFLINE) {
            performSync(
                errorPolicy = SyncErrorPolicy.SILENT,
                requirePairedWhenServerConfigured = false,
            )
        }
        host.refreshLocalNetworkTier()
    }

    private suspend fun performPollFeedsOnDevice() {
        host.refreshLocalNetworkTier()
        if (!host.tryAcquireSyncLock()) return
        try {
            runTrackedForegroundSync {
                val pollResult = host.repository.sync.pollDueFeedsOnDeviceNow()
                host.refreshLocalNetworkTier()
                pollResult
                    .onSuccess { count ->
                        val msg =
                            if (count == 0) {
                                "All cooperative feeds are up to date"
                            } else {
                                val noun = if (count == 1) LABEL_FEED else LABEL_FEEDS
                                "Polled $count due $noun on-device"
                            }
                        host.showStatusMessage(msg)
                    }
                    .onFailure { error ->
                        host.showStatusMessage(
                            "On-device poll skipped (${formatErrorDetail(error, "offline")})"
                        )
                    }
            }
        } finally {
            host.refreshLocalNetworkTier()
            host.updateTransient { it.copy(isSyncing = false) }
        }
    }

    private suspend fun performManualRefresh() {
        if (host.isManualRefreshing()) return
        if (!host.tryAcquireSyncLock()) {
            val attachedRun = synchronized(foregroundSyncLock) { activeForegroundSync }
            host.setManualRefreshing(true)
            try {
                host.awaitSyncFinished()
                val cancelledByUser = attachedRun?.cancelledByUser == true
                if (!cancelledByUser) {
                    host.repository.sync.syncStatus.value.lastError
                        ?.takeIf { it.isNotBlank() }
                        ?.let { err -> host.showStatusMessage(err) }
                }
            } finally {
                host.setManualRefreshing(false)
            }
            return
        }
        host.setManualRefreshing(true)
        try {
            runTrackedForegroundSync {
                executeLockedSync(
                    errorPolicy = SyncErrorPolicy.SHOW_BANNER,
                    requirePairedWhenServerConfigured = false,
                )
            }
        } finally {
            host.setManualRefreshing(false)
            host.refreshLocalNetworkTier()
            host.updateTransient { it.copy(isSyncing = false) }
        }
    }

    private suspend fun performSync(
        errorPolicy: SyncErrorPolicy,
        requirePairedWhenServerConfigured: Boolean = true,
    ) {
        host.refreshLocalNetworkTier()
        if (!host.tryAcquireSyncLock()) return
        try {
            runTrackedForegroundSync {
                executeLockedSync(
                    errorPolicy = errorPolicy,
                    requirePairedWhenServerConfigured = requirePairedWhenServerConfigured,
                )
            }
        } finally {
            host.refreshLocalNetworkTier()
            host.updateTransient { it.copy(isSyncing = false) }
        }
    }

    private suspend fun runTrackedForegroundSync(block: suspend () -> Unit) {
        val currentJob = coroutineContext[Job]
        val run = currentJob?.let(::TrackedForegroundSync)
        if (run != null) {
            synchronized(foregroundSyncLock) { activeForegroundSync = run }
        }
        try {
            block()
        } catch (cancelled: CancellationException) {
            if (run?.cancelledByUser == true) {
                host.showStatusMessage(SYNC_STOPPED_MESSAGE)
            }
            throw cancelled
        } finally {
            if (run != null) {
                synchronized(foregroundSyncLock) {
                    if (activeForegroundSync === run) {
                        activeForegroundSync = null
                    }
                }
            }
        }
    }

    private suspend fun executeLockedSync(
        errorPolicy: SyncErrorPolicy,
        requirePairedWhenServerConfigured: Boolean,
    ) {
        host.refreshLocalNetworkTier()
        val syncResult =
            host.repository.sync.syncWithLocalFallback(
                requirePairedWhenServerConfigured = requirePairedWhenServerConfigured,
                forceServerAttempt = true,
            )
        host.refreshLocalNetworkTier()
        syncResult
            .onSuccess { outcome ->
                val hasActiveBoards = host.repository.boards.hasActiveBoards()
                val message =
                    formatSyncFallbackBanner(
                        outcome = outcome,
                        hasActiveBoards = hasActiveBoards,
                        errorPolicy = errorPolicy,
                    )
                if (message != null) {
                    host.showStatusMessage(message)
                }
            }
            .onFailure { error ->
                if (errorPolicy == SyncErrorPolicy.SHOW_BANNER) {
                    val detail = formatErrorDetail(error, FALLBACK_UNREACHABLE)
                    val banner =
                        if (
                            error is ProblemDetailsException &&
                                error.problemType == RocheProblemTypes.TOKEN_INVALID ||
                                error is IncompleteSyncException
                        ) {
                            detail
                        } else {
                            "Sync offline ($detail)"
                        }
                    host.showStatusMessage(banner)
                }
            }
    }
}

internal fun beginYoutubeBackfillState(
    host: MainViewModel,
    feedId: String,
    dropStaleCursor: Boolean,
) {
    host.updateTransient { state ->
        val cleanedCursors =
            if (dropStaleCursor) {
                state.feedBackfillCursors - feedId
            } else {
                state.feedBackfillCursors
            }
        state.copy(backfillingFeedId = feedId, feedBackfillCursors = cleanedCursors)
    }
}

internal fun reportFeedRefreshFailure(
    host: MainViewModel,
    feedId: String,
    error: Throwable,
    postUrlUpdate: Boolean,
) {
    if (error is FeedRefreshSkippedException) return
    if (error is FeedPausedException) {
        if (!postUrlUpdate) {
            host.showFeedStatusFeedback(
                feedId = feedId,
                message = PAUSED_FEED_REFRESH_MESSAGE,
                isError = true,
            )
        }
        return
    }
    val detail = formatErrorDetail(error, FALLBACK_UNREACHABLE)
    val message =
        if (postUrlUpdate) {
            "$STATUS_UPDATED_FEED_URL, but refresh failed ($detail)"
        } else {
            "Refresh failed ($detail)"
        }
    host.showFeedStatusFeedback(feedId = feedId, message = message, isError = true)
}

internal suspend fun performRenameFeed(host: MainViewModel, feedId: String, newTitle: String) {
    val outcome = host.repository.feeds.renameFeedWithOutcome(feedId = feedId, newTitle = newTitle)
    if (outcome == null) {
        host.showFeedStatusFeedback(
            feedId = feedId,
            message = "Feed rename failed",
            isError = true,
            draftSettlement = FeedDraftField.TITLE to FeedDraftSettlementKind.FAILED,
        )
        return
    }
    val (updatedTitle, changed) = outcome
    val cleanTitle = stripInlineMathDelimiters(updatedTitle).take(SNACKBAR_TITLE_LIMIT)
    if (changed) {
        host.showFeedStatusFeedback(feedId = feedId, message = "Renamed feed to \"$cleanTitle\"")
    } else {
        host.showFeedStatusFeedback(
            feedId = feedId,
            message = "Feed title is unchanged",
            draftSettlement = FeedDraftField.TITLE to FeedDraftSettlementKind.UNCHANGED,
        )
    }
}

internal suspend fun performApplyTagToFeed(host: MainViewModel, feedId: String, tagName: String) {
    val count = host.repository.feeds.applyTagToFeedItems(feedId = feedId, tagName = tagName)
    val cleanTag = normalizeTagName(tagName)
    if (cleanTag.isNotBlank()) {
        val msg =
            if (count > 0) {
                "Tagged $count ${entryCountNoun(count)} with #$cleanTag"
            } else {
                "All active feed entries already have #$cleanTag"
            }
        host.showFeedStatusFeedback(feedId = feedId, message = msg)
    }
}

internal fun formatToggleFeedArchiveMessage(
    title: String,
    isArchived: Boolean,
    isFinishedPodcast: Boolean,
): String {
    val clipped = title.take(SNACKBAR_TITLE_LIMIT)
    return when {
        isArchived -> "Paused feed \"$clipped\""
        isFinishedPodcast -> "Resumed \"$clipped\" (in Finished podcasts)"
        else -> "Resumed feed \"$clipped\""
    }
}

internal suspend fun performToggleFeedArchive(
    host: MainViewModel,
    feedId: String,
    onPaused: (String) -> Unit,
) {
    val wasFinishedPodcast =
        host.feedsState.value.feeds.firstOrNull { it.id == feedId }?.isFinishedPodcast == true
    host.repository.feeds
        .toggleFeedArchive(feedId)
        .onSuccess { (title, isArchived) ->
            if (isArchived) {
                onPaused(feedId)
            }
            host.showFeedStatusFeedback(
                feedId = feedId,
                message =
                    formatToggleFeedArchiveMessage(
                        title = title,
                        isArchived = isArchived,
                        isFinishedPodcast = wasFinishedPodcast,
                    ),
            )
        }
        .onFailure { error ->
            host.showFeedStatusFeedback(
                feedId = feedId,
                message = "Feed update failed (${formatErrorDetail(error, "error")})",
                isError = true,
            )
        }
}

internal suspend fun performSetFeedType(
    host: MainViewModel,
    feedId: String,
    feedType: FeedType,
) {
    host.repository.feeds
        .setFeedType(feedId = feedId, targetType = feedType)
        .onSuccess { updated ->
            val label = if (updated == FeedType.PODCAST) "Podcast" else "RSS / Newsletter"
            host.showFeedStatusFeedback(feedId = feedId, message = "Updated feed type to $label")
        }
        .onFailure { error ->
            host.showFeedStatusFeedback(
                feedId = feedId,
                message = "Feed type update failed (${formatErrorDetail(error, "error")})",
                isError = true,
            )
        }
}

internal suspend fun performSetFeedIncludeShorts(
    host: MainViewModel,
    feedId: String,
    includeShorts: Boolean,
    invalidateBackfill: (String) -> Unit,
) {
    host.repository.feeds
        .setFeedIncludeShorts(feedId = feedId, includeShorts = includeShorts)
        .onSuccess { enabled ->
            invalidateBackfill(feedId)
            host.updateTransient { state ->
                state.copy(feedBackfillCursors = state.feedBackfillCursors - feedId)
            }
            val msg = if (enabled) "Including YouTube Shorts" else "Hiding YouTube Shorts"
            host.showFeedStatusFeedback(feedId = feedId, message = msg)
        }
        .onFailure { error -> showFeedUpdateFailure(host, feedId, error) }
}

internal suspend fun performSetFeedFetchFullContent(
    host: MainViewModel,
    feedId: String,
    fetchFullContent: Boolean,
) {
    host.repository.feeds
        .setFeedFetchFullContent(feedId = feedId, fetchFullContent = fetchFullContent)
        .onSuccess { enabled ->
            val msg =
                if (enabled) {
                    "Always fetching full articles for this feed"
                } else {
                    "Using feed content for this feed"
                }
            host.showFeedStatusFeedback(feedId = feedId, message = msg)
        }
        .onFailure { error -> showFeedUpdateFailure(host, feedId, error) }
}

internal suspend fun performSetFeedShowInInbox(
    host: MainViewModel,
    feedId: String,
    showInInbox: Boolean,
) {
    host.repository.feeds
        .setFeedShowInInbox(feedId = feedId, showInInbox = showInInbox)
        .onSuccess { enabled ->
            val msg = if (enabled) "Showing feed in Inbox" else "Hidden from Inbox"
            host.showFeedStatusFeedback(feedId = feedId, message = msg)
        }
        .onFailure { error -> showFeedUpdateFailure(host, feedId, error) }
}

internal suspend fun performUpdatePodcastSettings(
    host: MainViewModel,
    feedId: String,
    settings: PodcastFeedSettings,
    statusMessage: String?,
) {
    host.repository.feeds
        .updatePodcastFeedSettings(feedId = feedId, settings = settings)
        .onSuccess { updated ->
            host.syncActiveFeedPlayback(feedId = feedId, settings = updated)
            if (!statusMessage.isNullOrBlank()) {
                host.showFeedStatusFeedback(feedId = feedId, message = statusMessage)
            }
        }
        .onFailure { error -> showFeedUpdateFailure(host, feedId, error) }
}

private fun showFeedUpdateFailure(host: MainViewModel, feedId: String, error: Throwable) {
    host.showFeedStatusFeedback(
        feedId = feedId,
        message = "Feed update failed (${formatErrorDetail(error, "error")})",
        isError = true,
    )
}

internal fun formatErrorDetail(error: Throwable, fallback: String): String =
    if (error is ProblemDetailsException) {
        formatProblemDetailsMessage(error)
    } else {
        error.message?.takeIf { it.isNotBlank() } ?: fallback
    }

internal const val SYNC_STOPPED_MESSAGE = "Sync stopped — synced items kept"
internal const val SYNC_UP_TO_DATE_MESSAGE = "Synced · Up to date"
private const val STATUS_UPDATED_FEED_URL = "Updated feed URL"
private const val FALLBACK_UNREACHABLE = "unreachable"
private const val LABEL_FEED = "feed"
private const val LABEL_FEEDS = "feeds"
private const val LABEL_ENTRY = "entry"
private const val LABEL_ENTRIES = "entries"
private const val LABEL_UPDATE = "update"
private const val LABEL_UPDATES = "updates"

internal fun formatYoutubeBackfillBanner(result: YoutubeBackfillResult): String {
    val added = result.inserted + result.linked
    return when {
        result.inserted > 0 -> formatLoadedOlderVideosBanner(added)
        result.linked > 0 -> formatLinkedExistingVideosBanner(result.linked)
        !result.cursor.hasMore -> "All available videos loaded"
        else -> "No new older videos found · Tap again to look further back"
    }
}

private fun formatLinkedExistingVideosBanner(linked: Int): String {
    val noun = if (linked == 1) "existing video" else "existing videos"
    return "Linked $linked $noun"
}

private fun formatLoadedOlderVideosBanner(inserted: Int): String {
    val noun = if (inserted == 1) "older video" else "older videos"
    return "Loaded $inserted $noun"
}

internal fun canStartYoutubeBackfill(
    backfillingFeedId: String?,
    existingCursor: YoutubeBackfillCursor?,
    silent: Boolean,
): Boolean {
    if (backfillingFeedId != null) return false
    if (existingCursor?.hasMore == false) return false
    return !silent || existingCursor?.lastFailed != true && existingCursor?.autoPaused != true
}

internal fun applyBackfillSuccess(
    host: MainViewModel,
    feedId: String,
    outcome: YoutubeBackfillResult,
    silent: Boolean,
    isStillValid: () -> Boolean = { true },
) {
    if (outcome.aborted) {
        host.updateTransient { state ->
            clearStaleBackfillingFeed(state, feedId)
                .copy(feedBackfillCursors = state.feedBackfillCursors - feedId)
        }
        return
    }
    val updatedCursor =
        outcome.cursor.copy(
            lastFailed = false,
            autoPaused = outcome.inserted + outcome.linked == 0 && outcome.cursor.hasMore,
        )
    val banner = if (silent) null else formatYoutubeBackfillBanner(outcome)
    host.updateTransient { state ->
        if (isStillValid()) {
            applyBackfillSuccessState(state, feedId, updatedCursor, banner)
        } else {
            clearStaleBackfillingFeed(state, feedId)
        }
    }
}

private fun applyBackfillSuccessState(
    state: TransientUiState,
    feedId: String,
    updatedCursor: YoutubeBackfillCursor,
    banner: String?,
): TransientUiState {
    val base =
        state.copy(
            backfillingFeedId = null,
            feedBackfillCursors = state.feedBackfillCursors + (feedId to updatedCursor),
        )
    return if (banner != null) {
        applyFeedStatusFeedbackToTransientState(
            current = base,
            feedId = feedId,
            message = banner,
            isError = false,
        )
    } else {
        base
    }
}

private fun clearStaleBackfillingFeed(state: TransientUiState, feedId: String): TransientUiState =
    state.copy(
        backfillingFeedId = if (state.backfillingFeedId == feedId) null else state.backfillingFeedId
    )

internal fun applyBackfillFailure(
    host: MainViewModel,
    feedId: String,
    existingCursor: YoutubeBackfillCursor?,
    detail: String,
    isStillValid: () -> Boolean = { true },
    feedUrl: String? = null,
    includeShorts: Boolean? = null,
) {
    val failedCursor =
        existingCursor?.copy(
            lastFailed = true,
            feedUrl = existingCursor.feedUrl ?: feedUrl,
            includeShorts = existingCursor.includeShorts ?: includeShorts,
        )
            ?: YoutubeBackfillCursor(
                continuation = null,
                apiKey = null,
                clientVersion = null,
                hasMore = true,
                lastFailed = true,
                feedUrl = feedUrl,
                includeShorts = includeShorts,
            )
    host.updateTransient { state ->
        if (isStillValid()) {
            val base =
                state.copy(
                    backfillingFeedId = null,
                    feedBackfillCursors = state.feedBackfillCursors + (feedId to failedCursor),
                )
            applyFeedStatusFeedbackToTransientState(
                current = base,
                feedId = feedId,
                message = "Could not load older videos ($detail)",
                isError = true,
            )
        } else {
            clearStaleBackfillingFeed(state, feedId)
        }
    }
}

internal fun formatSyncFallbackBanner(
    outcome: SyncFallbackOutcome,
    hasActiveBoards: Boolean,
    errorPolicy: SyncErrorPolicy,
): String? =
    when (outcome) {
        is SyncFallbackOutcome.SyncedWithServer -> formatServerSyncSuccessMessage(outcome.delta)
        is SyncFallbackOutcome.PolledLocally ->
            if (errorPolicy == SyncErrorPolicy.SHOW_BANNER) {
                formatLocalSyncSuccessMessage(
                    hasActiveBoards = hasActiveBoards,
                    count = outcome.polledSourceCount,
                )
            } else {
                null
            }
        is SyncFallbackOutcome.UnpairedPolledLocally ->
            if (errorPolicy == SyncErrorPolicy.SHOW_BANNER) {
                val localDetail =
                    formatLocalSyncSuccessMessage(
                        hasActiveBoards = hasActiveBoards,
                        count = outcome.polledSourceCount,
                    )
                "Not paired · $localDetail"
            } else {
                null
            }
        is SyncFallbackOutcome.ServerUnreachablePolledLocally ->
            if (errorPolicy == SyncErrorPolicy.SHOW_BANNER) {
                val localDetail =
                    formatLocalSyncSuccessMessage(
                        hasActiveBoards = hasActiveBoards,
                        count = outcome.polledSourceCount,
                    )
                "Server unreachable · $localDetail"
            } else {
                null
            }
    }

internal fun formatSyncDeltaCountPhrase(delta: SyncDelta): String? =
    when {
        delta.entryCount > 0 -> {
            val formatted = formatIntegerCount(delta.entryCount)
            val noun = if (delta.entryCount == 1) LABEL_ENTRY else LABEL_ENTRIES
            "Synced $formatted $noun"
        }
        delta.otherUpdateCount > 0 -> {
            val formatted = formatIntegerCount(delta.otherUpdateCount)
            val noun = if (delta.otherUpdateCount == 1) LABEL_UPDATE else LABEL_UPDATES
            "Synced $formatted $noun"
        }
        else -> {
            null
        }
    }

internal fun formatServerSyncSuccessMessage(delta: SyncDelta): String =
    formatSyncDeltaCountPhrase(delta) ?: SYNC_UP_TO_DATE_MESSAGE

internal fun formatLocalSyncSuccessMessage(
    hasActiveBoards: Boolean,
    count: Int,
): String {
    val noun =
        when {
            hasActiveBoards && count == 1 -> "source"
            hasActiveBoards -> "sources"
            count == 1 -> LABEL_FEED
            else -> LABEL_FEEDS
        }
    return when {
        count == 0 && hasActiveBoards -> "Sources are up to date"
        count == 0 -> "Feeds are up to date"
        else -> "Refreshed $count $noun"
    }
}
