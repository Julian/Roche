package com.grayvines.roche.ui.settings

import com.grayvines.roche.data.SyncManager
import com.grayvines.roche.data.SyncStatusState
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.catalog.CollectionGeneratorState
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PeerNodeDto
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.settings.extractNormalizedServerHost
import com.grayvines.roche.data.settings.normalizeServerUrl
import com.grayvines.roche.data.sync.SyncDelta
import com.grayvines.roche.data.sync.SyncProgressState
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.applyViewModeChange
import com.grayvines.roche.model.withViewModeOverride
import com.grayvines.roche.model.withoutViewModeOverride
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.UndoActionEvent
import com.grayvines.roche.ui.shell.UndoActionKind
import com.grayvines.roche.ui.shell.formatErrorDetail
import com.grayvines.roche.ui.shell.formatSyncDeltaCountPhrase

enum class ConfigSaveFeedback {
    SHOW_BANNER,
    SILENT,
}

data class SettingsUiState(
    val settings: Settings = Settings(),
    val hasBearerToken: Boolean = settings.bearerToken.isNotBlank(),
    val syncStatus: SyncStatusState = SyncStatusState(),
    val syncProgress: SyncProgressState = SyncProgressState.Idle,
    val isSyncing: Boolean = false,
    val localNetworkTier: NetworkTier = NetworkTier.WIFI,
    val activePeers: List<PeerNodeDto> = emptyList(),
    val feeds: List<FeedItem> = emptyList(),
    val activeFeeds: List<FeedItem> =
        if (feeds.isEmpty()) emptyList() else feeds.filter { !it.isArchived },
    val boards: List<BoardSummary> = emptyList(),
    val enabledGenerators: List<CollectionGeneratorState> = emptyList(),
    val consumedCount: Int = 0,
    val wantItemCount: Int = 0,
    val totalStarredCount: Int = 0,
    val inProgressCount: Int = 0,
    val offlineEntryCount: Int = 0,
)

internal class SettingsFeatureModel(
    private val settingsRepository: SettingsRepository,
    private val syncManager: SyncManager,
    private val onRefreshLocalNetworkTier: () -> Unit,
    private val onShowStatusMessage: (String) -> Unit,
    private val onShowUndoAction: (UndoActionEvent) -> Unit,
) {
    suspend fun execute(action: MainAction.SettingsServerAction) {
        when (action) {
            is MainAction.DisplayPreferenceAction -> executeDisplayPreference(action)
            is MainAction.SetBottomNavSlot -> performSetBottomNavSlot(action.slotIndex, action.tab)
            MainAction.ResetBottomNavTabs -> performResetBottomNavTabs()
            is MainAction.UpdateServerConfig -> updateServerConfig(action)
            MainAction.DisconnectServer -> performDisconnectServer()
            is MainAction.PairWithServer -> performPairWithServer(action)
            MainAction.DiscoverServer -> performDiscoverServer()
        }
    }

    private suspend fun executeDisplayPreference(action: MainAction.DisplayPreferenceAction) {
        settingsRepository.update { current ->
            when (action) {
                is MainAction.SetThemeMode -> current.copy(themeMode = action.mode)
                is MainAction.SetHeadlineFont -> current.copy(headlineFont = action.font)
                is MainAction.SetUltraDenseRows -> current.copy(ultraDenseRows = action.enabled)
                is MainAction.SetReaderFontScale -> current.copy(readerFontScale = action.scale)
                is MainAction.SetSwipeToArchive -> current.copy(swipeToArchive = action.enabled)
                is MainAction.SetShowCollectionDrawsOnHome ->
                    current.copy(showCollectionDrawsOnHome = action.enabled)
                is MainAction.SetDeArrowEnabled -> current.copy(deArrowEnabled = action.enabled)
                is MainAction.UpdateViewMode -> applyViewModeUpdate(current, action)
                is MainAction.SetFeedSortOrder -> current.copy(feedSortOrder = action.sortOrder)
            }
        }
    }

    private fun applyViewModeUpdate(
        current: Settings,
        action: MainAction.UpdateViewMode,
    ): Settings {
        val nextOverride =
            applyViewModeChange(
                existing = current.viewModeOverrides[action.scopeKey],
                change = action.change,
            )
        val nextOverrides =
            if (nextOverride == null || nextOverride.isEmpty) {
                current.viewModeOverrides.withoutViewModeOverride(action.scopeKey)
            } else {
                current.viewModeOverrides.withViewModeOverride(
                    scopeKey = action.scopeKey,
                    override = nextOverride,
                )
            }
        return current.copy(viewModeOverrides = nextOverrides)
    }

    internal suspend fun updateServerConfig(action: MainAction.UpdateServerConfig) {
        val normalizedTargetUrl = normalizeServerUrl(action.serverUrl)
        val nextHost = extractNormalizedServerHost(normalizedTargetUrl)
        var clearedTokenOnHostChange = false
        var credentialsChanged = false
        settingsRepository.update { current ->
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
            val normalizedCurrentUrl = normalizeServerUrl(current.serverUrl)
            credentialsChanged =
                normalizedCurrentUrl != normalizedTargetUrl ||
                    current.bearerToken.trim() != nextToken.trim()
            current.copy(serverUrl = action.serverUrl, bearerToken = nextToken)
        }
        syncManager.clearServerConfigState(
            clearLastSyncedAt = false,
            clearSyncCursor = credentialsChanged,
        )
        if (action.feedback == ConfigSaveFeedback.SHOW_BANNER) {
            val msg =
                if (clearedTokenOnHostChange) {
                    "Saved new server URL · Previous token cleared"
                } else {
                    "Saved server settings"
                }
            onShowStatusMessage(msg)
        }
    }

    private suspend fun performSetBottomNavSlot(slotIndex: Int, tab: AppTab) {
        var blockedForSettingsAccess = false
        settingsRepository.update { current ->
            val before = AppTab.normalizeBottomTabs(current.bottomNavTabs)
            val updatedTabs = updateBottomNavSlot(before, slotIndex, tab)
            val isValidSwap = slotIndex in before.indices && tab in AppTab.bottomTabCandidates
            blockedForSettingsAccess =
                isValidSwap && before[slotIndex] != tab && updatedTabs == before
            current.copy(bottomNavTabs = updatedTabs)
        }
        if (blockedForSettingsAccess) {
            onShowStatusMessage("Keep Home or Settings in the bar to access Settings")
        }
    }

    private suspend fun performResetBottomNavTabs() {
        var previousTabs: List<AppTab> = AppTab.defaultSideTabs
        settingsRepository.update { current ->
            previousTabs = AppTab.normalizeBottomTabs(current.bottomNavTabs)
            current.copy(bottomNavTabs = AppTab.defaultSideTabs)
        }
        if (previousTabs != AppTab.defaultSideTabs) {
            onShowUndoAction(
                UndoActionEvent(
                    message = "Navigation bar reset to defaults",
                    kind = UndoActionKind.RestoreBottomNavTabs(previousTabs),
                )
            )
        }
    }

    private suspend fun performDisconnectServer() {
        settingsRepository.update { current -> current.copy(serverUrl = "", bearerToken = "") }
        syncManager.clearServerConfigState(clearLastSyncedAt = true)
        onShowStatusMessage("Disconnected from server")
    }

    private suspend fun performDiscoverServer() {
        val message =
            syncManager
                .discoverServer()
                .fold(
                    onSuccess = { url -> "Discovered Roche server at $url" },
                    onFailure = { err ->
                        "Discovery failed (${formatErrorDetail(err, "not found")})"
                    },
                )
        onShowStatusMessage(message)
    }

    private suspend fun performPairWithServer(action: MainAction.PairWithServer) {
        if (action.pairingCode.isBlank()) {
            onShowStatusMessage("Enter a pairing code")
            return
        }
        onRefreshLocalNetworkTier()
        syncManager
            .pairWithCode(
                serverUrl = action.serverUrl,
                pairingCode = action.pairingCode,
                deviceName = action.deviceName,
            )
            .onSuccess {
                val syncResult = syncManager.syncWithServerDelta()
                onRefreshLocalNetworkTier()
                val suffix = formatPairingSyncSuffix(syncResult)
                onShowStatusMessage("Paired with server$suffix")
            }
            .onFailure { error ->
                onRefreshLocalNetworkTier()
                onShowStatusMessage("Pairing failed (${formatErrorDetail(error, "error")})")
            }
    }
}

internal fun formatPairingSyncSuffix(syncResult: Result<SyncDelta>): String =
    syncResult.fold(
        onSuccess = { delta ->
            formatSyncDeltaCountPhrase(delta)?.let { " · $it" }.orEmpty()
        },
        onFailure = { error ->
            " · Initial sync failed (${formatErrorDetail(error, "error")})"
        },
    )

internal fun updateBottomNavSlot(
    current: List<AppTab>,
    slotIndex: Int,
    newTab: AppTab,
): List<AppTab> {
    val baseline = AppTab.normalizeBottomTabs(current)
    if (newTab !in AppTab.bottomTabCandidates || slotIndex !in baseline.indices) {
        return baseline
    }
    val normalized = baseline.toMutableList()
    val existingIndex = normalized.indexOf(newTab)
    val oldTab = normalized[slotIndex]
    normalized[slotIndex] = newTab
    if (existingIndex != -1 && existingIndex != slotIndex) {
        normalized[existingIndex] = oldTab
    }
    return if (AppTab.hasSettingsAccessTab(normalized)) {
        AppTab.normalizeBottomTabs(normalized)
    } else {
        baseline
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
