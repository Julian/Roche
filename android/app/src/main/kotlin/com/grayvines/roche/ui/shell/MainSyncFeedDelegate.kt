package com.grayvines.roche.ui.shell

import com.grayvines.roche.core.normalizeTagName
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.SyncFallbackOutcome
import com.grayvines.roche.data.feeds.DEFAULT_YT_BACKFILL_MAX_PAGES
import com.grayvines.roche.data.feeds.YoutubeBackfillCursor
import com.grayvines.roche.data.feeds.YoutubeBackfillResult
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.ProblemDetailsException
import com.grayvines.roche.data.remote.RocheProblemTypes
import com.grayvines.roche.data.remote.formatProblemDetailsMessage
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.extractNormalizedServerHost
import com.grayvines.roche.data.settings.normalizeServerUrl
import com.grayvines.roche.data.sync.IncompleteSyncException
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.ui.settings.formatAntennaPodImportResultMessage
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.first

internal class MainSyncFeedDelegate(private val host: MainViewModel) {
    private val backfillGenerations = ConcurrentHashMap<String, Long>()
    private val antennaPodImport = AntennaPodImportCoordinator(host)

    internal fun cleanupStagedAntennaPodFile() {
        antennaPodImport.cleanupStagedFile()
    }

    private fun currentBackfillGen(feedId: String): Long = backfillGenerations[feedId] ?: 0L

    private fun invalidateBackfillFeed(feedId: String) {
        backfillGenerations.compute(feedId) { _, prev -> (prev ?: 0L) + 1L }
    }

    internal suspend fun execute(action: MainAction.SyncFeedMutation) {
        when (action) {
            is MainAction.FeedSyncAction -> executeFeedSyncAction(action)
            is MainAction.SettingsServerAction -> executeSettingsServerAction(action)
        }
    }

    private suspend fun executeFeedSyncAction(action: MainAction.FeedSyncAction) {
        when (action) {
            is MainAction.FeedManagementAction -> executeFeedManagementAction(action)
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
            is MainAction.RenameFeed -> performRenameFeed(action.feedId, action.newTitle)
            is MainAction.UpdateFeedUrl -> performUpdateFeedUrl(action.feedId, action.newUrl)
            is MainAction.FeedSettingsAction -> executeFeedSettingsAction(action)
            is MainAction.ApplyTagToFeed -> performApplyTagToFeed(action.feedId, action.tagName)
            is MainAction.ArchiveFeedUnread -> performArchiveFeedUnread(action.feedId)
            is MainAction.ToggleFeedArchive -> performToggleFeedArchive(action.feedId)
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
        }
    }

    private suspend fun executeSettingsServerAction(action: MainAction.SettingsServerAction) {
        when (action) {
            is MainAction.SetThemeMode ->
                host.settingsRepository.update { it.copy(themeMode = action.mode) }
            is MainAction.SetHeadlineFont ->
                host.settingsRepository.update { it.copy(headlineFont = action.font) }
            is MainAction.SetUltraDenseRows ->
                host.settingsRepository.update { it.copy(ultraDenseRows = action.enabled) }
            is MainAction.SetReaderFontScale ->
                host.settingsRepository.update { it.copy(readerFontScale = action.scale) }
            is MainAction.SetSwipeToArchive ->
                host.settingsRepository.update { it.copy(swipeToArchive = action.enabled) }
            is MainAction.SetShowCollectionDrawsOnHome ->
                host.settingsRepository.update {
                    it.copy(showCollectionDrawsOnHome = action.enabled)
                }
            is MainAction.SetBottomNavSlot -> performSetBottomNavSlot(action.slotIndex, action.tab)
            MainAction.ResetBottomNavTabs -> performResetBottomNavTabs()
            is MainAction.UpdateServerConfig -> performUpdateServerConfig(action)
            MainAction.DisconnectServer -> performDisconnectServer()
            is MainAction.PairWithServer -> performPairWithServer(action)
            MainAction.DiscoverServer -> performDiscoverServer()
        }
    }

    private suspend fun performSetBottomNavSlot(slotIndex: Int, tab: AppTab) {
        var blockedForSettingsAccess = false
        host.settingsRepository.update { current ->
            val before = AppTab.normalizeBottomTabs(current.bottomNavTabs)
            val updatedTabs = updateBottomNavSlot(before, slotIndex, tab)
            val isValidSwap = slotIndex in before.indices && tab in AppTab.bottomTabCandidates
            blockedForSettingsAccess =
                isValidSwap && before[slotIndex] != tab && updatedTabs == before
            current.copy(bottomNavTabs = updatedTabs)
        }
        if (blockedForSettingsAccess) {
            host.showStatusMessage("Keep Home or Settings in the bar to access Settings")
        }
    }

    private suspend fun performResetBottomNavTabs() {
        var previousTabs: List<AppTab> = AppTab.defaultSideTabs
        host.settingsRepository.update { current ->
            previousTabs = AppTab.normalizeBottomTabs(current.bottomNavTabs)
            current.copy(bottomNavTabs = AppTab.defaultSideTabs)
        }
        if (previousTabs != AppTab.defaultSideTabs) {
            host.showUndoAction(
                UndoActionEvent(
                    message = "Navigation bar reset to defaults",
                    kind = UndoActionKind.RestoreBottomNavTabs(previousTabs),
                )
            )
        }
    }

    internal suspend fun performImportOpml(opmlXml: String) {
        if (!host.tryAcquireSyncLock()) return
        try {
            host.repository.feeds
                .importOpml(opmlXml)
                .onSuccess { importedCount ->
                    val noun = if (importedCount == 1) LABEL_FEED else LABEL_FEEDS
                    host.showStatusMessage("Imported $importedCount $noun from OPML")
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

    private suspend fun performRefreshFeed(feedId: String) {
        if (!host.tryAcquireSyncLock()) return
        host.updateTransient { it.copy(refreshingFeedIds = it.refreshingFeedIds + feedId) }
        try {
            host.repository.feeds
                .refreshFeed(feedId)
                .onSuccess { title ->
                    val cleanTitle = stripInlineMathDelimiters(title).take(SNACKBAR_TITLE_LIMIT)
                    host.showStatusMessage("Refreshed \"$cleanTitle\"")
                }
                .onFailure { error ->
                    host.showStatusMessage(
                        "Refresh failed (${formatErrorDetail(error, "unreachable")})"
                    )
                }
        } finally {
            host.updateTransient {
                it.copy(isSyncing = false, refreshingFeedIds = it.refreshingFeedIds - feedId)
            }
        }
    }

    private suspend fun performBackfillYoutubeFeed(feedId: String, silent: Boolean = false) {
        val current = host.currentTransientState()
        val existingCursor = current.feedBackfillCursors[feedId]
        if (!canStartYoutubeBackfill(current.backfillingFeedId, existingCursor, silent)) {
            if (!silent && existingCursor?.hasMore == false) {
                host.showStatusMessage("All available videos loaded")
            }
            return
        }
        val startGeneration = currentBackfillGen(feedId)
        val isStillValid = { currentBackfillGen(feedId) == startGeneration }
        val requestCursor = existingCursor?.takeIf {
            !it.continuation.isNullOrBlank() && !it.apiKey.isNullOrBlank()
        }
        host.updateTransient { it.copy(backfillingFeedId = feedId) }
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
                    applyBackfillFailure(
                        host,
                        feedId,
                        existingCursor,
                        formatErrorDetail(error, "unreachable"),
                        isStillValid,
                    )
                }
        } finally {
            if (host.currentTransientState().backfillingFeedId == feedId) {
                host.updateTransient { it.copy(backfillingFeedId = null) }
            }
        }
    }

    private suspend fun performRenameFeed(feedId: String, newTitle: String) {
        val updatedTitle = host.repository.feeds.renameFeed(feedId = feedId, newTitle = newTitle)
        if (updatedTitle != null) {
            val cleanTitle = stripInlineMathDelimiters(updatedTitle).take(SNACKBAR_TITLE_LIMIT)
            host.showStatusMessage("Renamed feed to \"$cleanTitle\"")
        }
    }

    private suspend fun performUpdateFeedUrl(feedId: String, newUrl: String) {
        host.repository.feeds
            .updateFeedUrl(feedId = feedId, rawNewUrl = newUrl)
            .onSuccess { (_, changed) ->
                if (changed) {
                    invalidateBackfillFeed(feedId)
                    host.updateTransient { state ->
                        state.copy(feedBackfillCursors = state.feedBackfillCursors - feedId)
                    }
                }
                val message = if (changed) "Updated feed URL" else "Feed URL is unchanged"
                host.showStatusMessage(message)
            }
            .onFailure { error ->
                host.showStatusMessage(
                    "Feed URL update failed (${formatErrorDetail(error, "invalid URL")})"
                )
            }
    }

    private suspend fun performApplyTagToFeed(feedId: String, tagName: String) {
        val count = host.repository.feeds.applyTagToFeedItems(feedId = feedId, tagName = tagName)
        val cleanTag = normalizeTagName(tagName)
        if (cleanTag.isNotBlank()) {
            val msg =
                if (count > 0) {
                    "Tagged $count ${entryCountNoun(count)} with #$cleanTag"
                } else {
                    "All active feed entries already have #$cleanTag"
                }
            host.showStatusMessage(msg)
        }
    }

    private suspend fun performArchiveFeedUnread(feedId: String) {
        val newIds = host.latestEntries().filter { it.feedId == feedId && it.isNew }.map { it.id }
        if (newIds.isEmpty()) return
        val snapshots =
            host.repository.inbox.archiveBatchWithSnapshots(
                entryIds = newIds,
                feedId = feedId,
                allUnread = false,
            )
        if (snapshots.isEmpty()) return
        val dismissedIds = snapshots.map { it.itemId }.toSet()
        host.cleanupRemovedEntries(dismissedIds)
        val count = snapshots.size
        val noun = entryCountNoun(count)
        host.updateTransient {
            it.copy(
                activeModal = it.activeModal.clearFeedContext(),
                statusBanner = null,
                messageSequence = it.messageSequence + 1,
                undoEvent =
                    UndoActionEvent(
                        message = "Dismissed $count $noun in feed",
                        kind = UndoActionKind.RestoreBatchArchive(snapshots),
                    ),
            )
        }
    }

    private suspend fun performToggleFeedArchive(feedId: String) {
        host.repository.feeds
            .toggleFeedArchive(feedId)
            .onSuccess { (title, isArchived) ->
                val verb = if (isArchived) "Paused feed" else "Resumed feed"
                host.updateTransient { current ->
                    current.copy(
                        activeModal = current.activeModal.clearFeedContextIfMatching(feedId),
                        undoEvent = null,
                        statusBanner = "$verb \"${title.take(SNACKBAR_TITLE_LIMIT)}\"",
                        messageSequence = current.messageSequence + 1,
                    )
                }
            }
            .onFailure { error ->
                host.showStatusMessage("Feed update failed (${formatErrorDetail(error, "error")})")
            }
    }

    private suspend fun performDeleteFeed(feedId: String) {
        val feedEntryIds = host.latestEntries().filter { it.feedId == feedId }.map { it.id }.toSet()
        host.repository.feeds
            .deleteFeed(feedId)
            .onSuccess { title ->
                invalidateBackfillFeed(feedId)
                if (feedEntryIds.isNotEmpty()) {
                    host.cleanupRemovedEntries(feedEntryIds)
                }
                host.navController.clearDeletedFeedScope(feedId)
                host.updateTransient { current ->
                    applyDeletedFeedState(current = current, feedId = feedId, title = title)
                }
            }
            .onFailure { error ->
                host.showStatusMessage("Unsubscribe failed (${formatErrorDetail(error, "error")})")
            }
    }

    private fun applyDeletedFeedState(
        current: TransientUiState,
        feedId: String,
        title: String,
    ): TransientUiState =
        current.copy(
            activeModal = current.activeModal.clearFeedContextIfMatching(feedId),
            feedBackfillCursors = current.feedBackfillCursors - feedId,
            undoEvent = null,
            statusBanner = "Unsubscribed from \"${title.take(SNACKBAR_TITLE_LIMIT)}\"",
            messageSequence = current.messageSequence + 1,
        )

    private suspend fun performSyncWithServerConfig(action: MainAction.SyncWithServerConfig) {
        host.refreshLocalNetworkTier()
        performUpdateServerConfig(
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

    private suspend fun performUpdateServerConfig(action: MainAction.UpdateServerConfig) {
        val normalizedTargetUrl = normalizeServerUrl(action.serverUrl)
        val nextHost = extractNormalizedServerHost(normalizedTargetUrl)
        var clearedTokenOnHostChange = false
        host.settingsRepository.update { current ->
            val currentHost = extractNormalizedServerHost(current.serverUrl)
            val hostChanged = currentHost.isNotEmpty() && nextHost != currentHost
            val nextToken =
                resolveNextBearerToken(
                    current = current,
                    requestedToken = action.bearerToken,
                    normalizedTargetUrl = normalizedTargetUrl,
                    hostChanged = hostChanged,
                )
            if (hostChanged && current.bearerToken.isNotBlank() && nextToken.isBlank()) {
                clearedTokenOnHostChange = true
            }
            current.copy(serverUrl = action.serverUrl, bearerToken = nextToken)
        }
        host.repository.sync.clearServerConfigState(clearLastSyncedAt = false)
        if (action.feedback == ConfigSaveFeedback.SHOW_BANNER) {
            val msg =
                if (clearedTokenOnHostChange) {
                    "Saved new server URL · Previous token cleared"
                } else {
                    "Saved server settings"
                }
            host.showStatusMessage(msg)
        }
    }

    private suspend fun performDisconnectServer() {
        host.settingsRepository.update { current -> current.copy(serverUrl = "", bearerToken = "") }
        host.repository.sync.clearServerConfigState(clearLastSyncedAt = true)
        host.showStatusMessage("Disconnected from server")
    }

    private suspend fun performDiscoverServer() {
        val message =
            host.repository.sync
                .discoverServer()
                .fold(
                    onSuccess = { url -> "Discovered Roche server at $url" },
                    onFailure = { err ->
                        "Discovery failed (${formatErrorDetail(err, "not found")})"
                    },
                )
        host.showStatusMessage(message)
    }

    private suspend fun performPairWithServer(action: MainAction.PairWithServer) {
        if (action.pairingCode.isBlank()) {
            host.showStatusMessage("Enter a pairing code")
            return
        }
        host.refreshLocalNetworkTier()
        host.repository.sync
            .pairWithCode(
                serverUrl = action.serverUrl,
                pairingCode = action.pairingCode,
                deviceName = action.deviceName,
            )
            .onSuccess {
                val syncCount = host.repository.sync.syncWithServer().getOrNull()
                host.refreshLocalNetworkTier()
                val suffix = syncCount?.let { " · Synced $it entries" }.orEmpty()
                host.showStatusMessage("Paired with server$suffix")
            }
            .onFailure { error ->
                host.refreshLocalNetworkTier()
                host.showStatusMessage("Pairing failed (${formatErrorDetail(error, "error")})")
            }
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
        } finally {
            host.refreshLocalNetworkTier()
            host.updateTransient { it.copy(isSyncing = false) }
        }
    }

    private suspend fun performManualRefresh() {
        if (host.isManualRefreshing()) return
        if (!host.tryAcquireSyncLock()) {
            host.setManualRefreshing(true)
            try {
                host.awaitSyncFinished()
                host.repository.sync.syncStatus.value.lastError
                    ?.takeIf { it.isNotBlank() }
                    ?.let { err -> host.showStatusMessage(err) }
            } finally {
                host.setManualRefreshing(false)
            }
            return
        }
        host.setManualRefreshing(true)
        try {
            executeLockedSync(
                errorPolicy = SyncErrorPolicy.SHOW_BANNER,
                requirePairedWhenServerConfigured = false,
            )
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
            executeLockedSync(
                errorPolicy = errorPolicy,
                requirePairedWhenServerConfigured = requirePairedWhenServerConfigured,
            )
        } finally {
            host.refreshLocalNetworkTier()
            host.updateTransient { it.copy(isSyncing = false) }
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
                val hasActiveBoards =
                    host.repository.latestSnapshot?.boards?.any { it.isActive } == true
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
                    val detail = formatErrorDetail(error, "unreachable")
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

internal class AntennaPodImportCoordinator(private val host: MainViewModel) {
    private val generation = AtomicLong(0L)
    @Volatile private var stagedFile: File? = null

    internal suspend fun preview(backupFile: File, displayName: String) {
        val active = host.currentTransientState().activeModal as? ActiveModalSheet.AntennaPodImport
        if (active?.isImporting == true) {
            deleteFileIfDifferentFromStaged(backupFile)
            return
        }
        val gen = generation.incrementAndGet()
        replaceStagedFile(backupFile)
        val path = backupFile.absolutePath
        host.updateTransient {
            it.copy(
                activeModal =
                    ActiveModalSheet.AntennaPodImport(
                        stagedFilePath = path,
                        displayName = displayName,
                        isLoadingPreview = true,
                    )
            )
        }
        host.repository.feeds
            .previewAntennaPodImport(backupFile)
            .onSuccess { report ->
                if (generation.get() != gen) {
                    deleteFileIfDifferentFromStaged(backupFile)
                } else {
                    updateMatchingModal(path) {
                        it.copy(
                            isLoadingPreview = false,
                            previewReport = report,
                            errorMessage = null,
                        )
                    }
                }
            }
            .onFailure { error ->
                val detail = formatErrorDetail(error, "Invalid AntennaPod backup")
                if (generation.get() == gen) {
                    cleanupStagedFile()
                    updateMatchingModal(path) {
                        it.copy(
                            isLoadingPreview = false,
                            previewReport = null,
                            errorMessage = detail,
                        )
                    }
                } else {
                    deleteFileIfDifferentFromStaged(backupFile)
                }
            }
    }

    internal suspend fun confirm() {
        val modal = host.currentTransientState().activeModal as? ActiveModalSheet.AntennaPodImport
        val canConfirm =
            modal != null &&
                !modal.isImporting &&
                !modal.isLoadingPreview &&
                modal.previewReport != null
        if (!canConfirm) return
        if (!host.tryAcquireSyncLock()) {
            host.showStatusMessage("Another sync or import is already running")
            return
        }
        val targetFile = stagedFile ?: File(modal.stagedFilePath)
        updateMatchingModal(modal.stagedFilePath) {
            it.copy(isImporting = true, errorMessage = null)
        }
        try {
            host.repository.feeds
                .importAntennaPodBackup(targetFile)
                .onSuccess { report ->
                    cleanupStagedFile()
                    clearAntennaPodModal()
                    host.showStatusMessage(formatAntennaPodImportResultMessage(report))
                }
                .onFailure { error ->
                    cleanupStagedFile()
                    val detail = formatErrorDetail(error, "Import failed")
                    updateMatchingModal(modal.stagedFilePath) {
                        it.copy(isImporting = false, errorMessage = detail)
                    }
                }
        } finally {
            host.updateTransient { it.copy(isSyncing = false) }
        }
    }

    internal fun dismiss() {
        val modal = host.currentTransientState().activeModal as? ActiveModalSheet.AntennaPodImport
        if (modal?.isImporting == true) return
        generation.incrementAndGet()
        cleanupStagedFile()
        if (modal != null) clearAntennaPodModal()
    }

    internal fun cleanupStagedFile() {
        val old = stagedFile
        stagedFile = null
        if (old != null) runCatchingIgnoring { old.delete() }
    }

    private fun updateMatchingModal(
        stagedPath: String,
        transform: (ActiveModalSheet.AntennaPodImport) -> ActiveModalSheet.AntennaPodImport,
    ) {
        host.updateTransient { state ->
            val cur = state.activeModal as? ActiveModalSheet.AntennaPodImport
            if (cur != null && cur.stagedFilePath == stagedPath) {
                state.copy(activeModal = transform(cur))
            } else {
                state
            }
        }
    }

    private fun clearAntennaPodModal() {
        host.updateTransient { state ->
            if (state.activeModal is ActiveModalSheet.AntennaPodImport) {
                state.copy(activeModal = null)
            } else {
                state
            }
        }
    }

    private fun replaceStagedFile(next: File) {
        val prev = stagedFile
        stagedFile = next
        if (prev != null && prev.absolutePath != next.absolutePath) {
            runCatchingIgnoring { prev.delete() }
        }
    }

    private fun deleteFileIfDifferentFromStaged(file: File) {
        if (stagedFile?.absolutePath != file.absolutePath) {
            runCatchingIgnoring { file.delete() }
        }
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
            host.showStatusMessage("Updated feed type to $label")
        }
        .onFailure { error ->
            host.showStatusMessage("Feed type update failed (${formatErrorDetail(error, "error")})")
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
            host.showStatusMessage(msg)
        }
        .onFailure { error -> showFeedUpdateFailure(host, error) }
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
            host.showStatusMessage(msg)
        }
        .onFailure { error -> showFeedUpdateFailure(host, error) }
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
            host.showStatusMessage(msg)
        }
        .onFailure { error -> showFeedUpdateFailure(host, error) }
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
                host.showStatusMessage(statusMessage)
            }
        }
        .onFailure { error -> showFeedUpdateFailure(host, error) }
}

private fun showFeedUpdateFailure(host: MainViewModel, error: Throwable) {
    host.showStatusMessage("Feed update failed (${formatErrorDetail(error, "error")})")
}

internal fun formatErrorDetail(error: Throwable, fallback: String): String =
    if (error is ProblemDetailsException) {
        formatProblemDetailsMessage(error)
    } else {
        error.message?.takeIf { it.isNotBlank() } ?: fallback
    }

private const val LABEL_FEED = "feed"
private const val LABEL_FEEDS = "feeds"

internal fun formatYoutubeBackfillBanner(result: YoutubeBackfillResult): String =
    when {
        result.inserted > 0 -> formatLoadedOlderVideosBanner(result.inserted)
        !result.cursor.hasMore -> "All available videos loaded"
        else -> "No new older videos found · Tap again to look further back"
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
    val updatedCursor =
        outcome.cursor.copy(
            lastFailed = false,
            autoPaused = outcome.inserted == 0 && outcome.cursor.hasMore,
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
): TransientUiState =
    state.copy(
        backfillingFeedId = null,
        feedBackfillCursors = state.feedBackfillCursors + (feedId to updatedCursor),
        undoEvent = if (banner != null) null else state.undoEvent,
        statusBanner = banner ?: state.statusBanner,
        messageSequence = if (banner != null) state.messageSequence + 1 else state.messageSequence,
    )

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
) {
    val failedCursor =
        existingCursor?.copy(lastFailed = true)
            ?: YoutubeBackfillCursor(
                continuation = null,
                apiKey = null,
                clientVersion = null,
                hasMore = true,
                lastFailed = true,
            )
    host.updateTransient { state ->
        if (isStillValid()) {
            state.copy(
                backfillingFeedId = null,
                feedBackfillCursors = state.feedBackfillCursors + (feedId to failedCursor),
                undoEvent = null,
                statusBanner = "Could not load older videos ($detail)",
                messageSequence = state.messageSequence + 1,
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
        is SyncFallbackOutcome.SyncedWithServer ->
            formatLocalSyncSuccessMessage(
                hasServer = true,
                hasActiveBoards = hasActiveBoards,
                count = outcome.syncedEntryCount,
            )
        is SyncFallbackOutcome.PolledLocally ->
            if (errorPolicy == SyncErrorPolicy.SHOW_BANNER) {
                formatLocalSyncSuccessMessage(
                    hasServer = false,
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
                        hasServer = false,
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
                        hasServer = false,
                        hasActiveBoards = hasActiveBoards,
                        count = outcome.polledSourceCount,
                    )
                "Server unreachable · $localDetail"
            } else {
                null
            }
    }

internal fun formatLocalSyncSuccessMessage(
    hasServer: Boolean,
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
        hasServer -> "Synced $count entries from server"
        count == 0 && hasActiveBoards -> "Sources are up to date"
        count == 0 -> "Feeds are up to date"
        else -> "Refreshed $count $noun"
    }
}

internal fun resolveNextBearerToken(
    current: Settings,
    requestedToken: String?,
    normalizedTargetUrl: String,
    hostChanged: Boolean,
): String {
    val trimmedRequested = requestedToken?.trim()
    return when {
        requestedToken == null ->
            if (hostChanged || normalizedTargetUrl.isEmpty()) "" else current.bearerToken
        trimmedRequested.isNullOrEmpty() ->
            resolveBlankTokenFallback(current, normalizedTargetUrl, hostChanged)
        hostChanged && trimmedRequested == current.bearerToken.trim() -> ""
        else -> trimmedRequested
    }
}

private fun resolveBlankTokenFallback(
    current: Settings,
    normalizedTargetUrl: String,
    hostChanged: Boolean,
): String {
    val preserveUndecryptable =
        !hostChanged && current.hasUndecryptableToken && normalizedTargetUrl.isNotEmpty()
    return if (preserveUndecryptable) current.bearerToken else ""
}
