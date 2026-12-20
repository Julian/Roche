package com.grayvines.roche.ui.feeds

import com.grayvines.roche.data.OfflineDomainData
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.ui.inbox.OfflineCacheSizes
import com.grayvines.roche.ui.shell.DestinationUiEnv
import com.grayvines.roche.ui.shell.OfflineUiState
import com.grayvines.roche.ui.shell.stateInDestination
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

/**
 * Destination-scoped state holder for Offline Vault. Hydrates ONLY cached/in-flight entries and
 * computes disk cache byte sizes strictly while Offline is actively subscribed.
 */
internal class OfflineDestinationController(private val env: DestinationUiEnv) {
    private val offlineWithSizesFlow =
        env.domainStreams
            .offline(env.inboxFeedsFeature.inFlightOfflineEntryIds)
            .conflate()
            .map<OfflineDomainData, Pair<OfflineDomainData?, OfflineCacheSizes>> { data ->
                val sizes =
                    env.inboxFeedsFeature.computeOfflineSizesFor(data.offlineEntries.map { it.id })
                data to sizes
            }
            .onStart {
                emit(env.domainStreams.latestOffline to env.inboxFeedsFeature.offlineSizes.value)
            }
            .distinctUntilChanged()

    val state: StateFlow<OfflineUiState> =
        combine(
                offlineWithSizesFlow,
                env.redactedSettingsForUi,
                env.inboxFeedsFeature.offlineSizes,
                env.inboxFeedsFeature.inFlightOfflineEntryIds,
                env.inboxFeedsFeature.isManualRefreshing,
                ::assembleState,
            )
            .distinctUntilChanged()
            .stateInDestination(env) {
                assembleState(
                    dataAndSizes =
                        env.domainStreams.latestOffline to env.inboxFeedsFeature.offlineSizes.value,
                    settings = env.currentRedactedSettings(),
                    latestSizes = env.inboxFeedsFeature.offlineSizes.value,
                    inFlightOfflineEntryIds = env.inboxFeedsFeature.inFlightOfflineEntryIds.value,
                    isManualRefreshing = env.inboxFeedsFeature.isManualRefreshing.value,
                )
            }

    private fun assembleState(
        dataAndSizes: Pair<OfflineDomainData?, OfflineCacheSizes>,
        settings: Settings,
        latestSizes: OfflineCacheSizes,
        inFlightOfflineEntryIds: Set<String>,
        isManualRefreshing: Boolean,
    ): OfflineUiState {
        val (data, computedSizes) = dataAndSizes
        val effectiveSizes =
            if (latestSizes.totalBytes != computedSizes.totalBytes) latestSizes else computedSizes
        return OfflineUiState(
            isInitialLoading = data == null,
            offlineEntries = data?.offlineEntries.orEmpty(),
            entryById = data?.entryById.orEmpty(),
            offlineBytesByEntryId = effectiveSizes.bytesByEntryId,
            totalOfflineCacheBytes = effectiveSizes.totalBytes,
            inFlightOfflineEntryIds = inFlightOfflineEntryIds,
            isManualRefreshing = isManualRefreshing,
            settings = settings,
        )
    }
}
