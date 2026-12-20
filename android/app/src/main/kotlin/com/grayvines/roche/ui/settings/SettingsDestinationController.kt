package com.grayvines.roche.ui.settings

import com.grayvines.roche.data.SettingsDomainData
import com.grayvines.roche.data.SyncStatusState
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.redactedForUi
import com.grayvines.roche.data.sync.SyncProgressState
import com.grayvines.roche.ui.shell.DestinationUiEnv
import com.grayvines.roche.ui.shell.SettingsNavKey
import com.grayvines.roche.ui.shell.activeSettingsSubpage
import com.grayvines.roche.ui.shell.computeActiveFeeds
import com.grayvines.roche.ui.shell.stateInDestination
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

private data class SettingsSyncRuntime(
    val syncStatus: SyncStatusState,
    val syncProgress: SyncProgressState,
    val isSyncActive: Boolean,
)

/**
 * Destination-scoped state holder for Settings. Loads aggregate counts, feeds, lightweight board
 * summaries (no `BoardSnapshotProjector`), enabled generators, and active peers strictly while
 * Settings is subscribed.
 */
internal class SettingsDestinationController(private val env: DestinationUiEnv) {
    private val syncRuntimeFlow =
        combine(
                env.inboxFeedsFeature.syncStatus,
                env.inboxFeedsFeature.syncProgress,
                env.inboxFeedsFeature.isSyncActive,
                ::SettingsSyncRuntime,
            )
            .distinctUntilChanged()

    val state: StateFlow<SettingsUiState> =
        combine(
                env.settingsForUi,
                env.domainStreams.settings
                    .map<SettingsDomainData, SettingsDomainData?> { it }
                    .onStart { emit(env.domainStreams.latestSettings) }
                    .distinctUntilChanged(),
                env.transientState
                    .map { it.isSyncing to it.localNetworkTier }
                    .distinctUntilChanged(),
                env.navBackStack.map { it.activeSettingsSubpage }.distinctUntilChanged(),
                syncRuntimeFlow,
                ::assembleState,
            )
            .distinctUntilChanged()
            .stateInDestination(env) {
                val local = env.transientState.value
                assembleState(
                    rawSettings = env.currentRawSettings(),
                    data = env.domainStreams.latestSettings,
                    transientSyncTier = local.isSyncing to local.localNetworkTier,
                    activeSubpage = env.navBackStack.value.activeSettingsSubpage,
                    syncRuntime =
                        SettingsSyncRuntime(
                            syncStatus = env.inboxFeedsFeature.syncStatus.value,
                            syncProgress = env.inboxFeedsFeature.syncProgress.value,
                            isSyncActive = env.inboxFeedsFeature.isSyncActive.value,
                        ),
                )
            }

    private fun assembleState(
        rawSettings: Settings,
        data: SettingsDomainData?,
        transientSyncTier: Pair<Boolean, NetworkTier>,
        activeSubpage: SettingsNavKey?,
        syncRuntime: SettingsSyncRuntime,
    ): SettingsUiState {
        val feeds = data?.feeds.orEmpty()
        return SettingsUiState(
            settings = rawSettings.redactedForUi(),
            hasBearerToken = rawSettings.bearerToken.isNotBlank(),
            syncStatus = syncRuntime.syncStatus,
            syncProgress = syncRuntime.syncProgress,
            isSyncing =
                transientSyncTier.first ||
                    syncRuntime.isSyncActive ||
                    syncRuntime.syncProgress.isActive,
            localNetworkTier = transientSyncTier.second,
            activePeers = data?.activePeers.orEmpty(),
            feeds = feeds,
            activeFeeds = computeActiveFeeds(feeds),
            boards = data?.boards.orEmpty(),
            enabledGenerators = data?.enabledGenerators.orEmpty(),
            consumedCount = data?.consumedCount ?: 0,
            wantItemCount = data?.wantItemCount ?: 0,
            totalStarredCount = data?.totalStarredCount ?: 0,
            inProgressCount = data?.inProgressCount ?: 0,
            offlineEntryCount = data?.offlineEntryCount ?: 0,
            activeSubpage = activeSubpage,
        )
    }
}
