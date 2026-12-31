package com.grayvines.roche.ui.feeds

import com.grayvines.roche.data.ArchiveRevisionStamp
import com.grayvines.roche.data.OfflineDomainData
import com.grayvines.roche.data.SLICE_KEY_OFFLINE
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.ui.inbox.OfflineCacheSizes
import com.grayvines.roche.ui.shell.DestinationUiEnv
import com.grayvines.roche.ui.shell.OfflineUiState
import com.grayvines.roche.ui.shell.OptimisticEntryTriagePatch
import com.grayvines.roche.ui.shell.applyOptimisticEntryOverlays
import com.grayvines.roche.ui.shell.applyOptimisticEntryOverlaysById
import com.grayvines.roche.ui.shell.filterOfflineDownloadProgress
import com.grayvines.roche.ui.shell.stateInTrackedDestination
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

private data class OfflineDataAndOpt(
    val data: OfflineDomainData?,
    val computedSizes: OfflineCacheSizes,
    val archiveStamp: ArchiveRevisionStamp,
    val optimisticFavorites: Map<String, Boolean>,
    val optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
)

/**
 * Destination-scoped state holder for Offline Vault. Hydrates ONLY cached/in-flight entries and
 * computes disk cache byte sizes strictly while Offline is actively subscribed.
 */
internal class OfflineDestinationController(private val env: DestinationUiEnv) {
    private val offlineWithSizesFlow =
        env.domainStreams
            .offlineStamped(env.inboxFeedsFeature.inFlightOfflineEntryIds)
            .conflate()
            .map<
                Pair<OfflineDomainData, ArchiveRevisionStamp>,
                Triple<OfflineDomainData?, OfflineCacheSizes, ArchiveRevisionStamp>,
            > { (data, stamp) ->
                val sizes =
                    env.inboxFeedsFeature.computeOfflineSizesFor(data.offlineEntries.map { it.id })
                Triple(data, sizes, stamp)
            }
            .onStart {
                emit(
                    Triple(
                        env.domainStreams.latestOffline,
                        env.inboxFeedsFeature.offlineSizes.value,
                        ArchiveRevisionStamp.ZERO,
                    )
                )
            }
            .distinctUntilChanged()

    private val offlineWithOptFlow =
        combine(
                offlineWithSizesFlow,
                env.optimisticFavoritesFlow,
                env.optimisticArchivesFlow,
            ) { (data, sizes, stamp), optFav, optArchive ->
                OfflineDataAndOpt(data, sizes, stamp, optFav, optArchive)
            }
            .distinctUntilChanged()

    private val baseStateFlow =
        combine(
                offlineWithOptFlow,
                env.redactedSettingsForUi,
                env.inboxFeedsFeature.offlineSizes,
                env.inboxFeedsFeature.inFlightOfflineEntryIds,
                env.inboxFeedsFeature.isManualRefreshing,
            ) { dataAndOpt, settings, latestSizes, inFlightOffline, isManualRefreshing ->
                assembleState(
                    dataAndOpt = dataAndOpt,
                    settings = settings,
                    latestSizes = latestSizes,
                    inFlightOffline = inFlightOffline,
                    isManualRefreshing = isManualRefreshing,
                ) to dataAndOpt.archiveStamp
            }
            .distinctUntilChanged()

    val state: StateFlow<OfflineUiState> =
        combine(
                baseStateFlow,
                env.inboxFeedsFeature.offlineDownloadProgressByEntryId,
            ) { (baseState, stamp), progressByEntryId ->
                val relevantProgress =
                    filterOfflineDownloadProgress(progressByEntryId) { id ->
                        id in baseState.inFlightOfflineEntryIds || id in baseState.entryById
                    }
                baseState.copy(offlineDownloadProgressByEntryId = relevantProgress) to stamp
            }
            .distinctUntilChanged()
            .stateInTrackedDestination(
                env = env,
                sliceKey = SLICE_KEY_OFFLINE,
                snapshotNow = {
                    val base =
                        assembleState(
                            dataAndOpt =
                                OfflineDataAndOpt(
                                    data = env.domainStreams.latestOffline,
                                    computedSizes = env.inboxFeedsFeature.offlineSizes.value,
                                    archiveStamp = ArchiveRevisionStamp.ZERO,
                                    optimisticFavorites =
                                        env.transientState.value.optimisticFavorites,
                                    optimisticArchives =
                                        env.transientState.value.optimisticArchives,
                                ),
                            settings = env.currentRedactedSettings(),
                            latestSizes = env.inboxFeedsFeature.offlineSizes.value,
                            inFlightOffline = env.inboxFeedsFeature.inFlightOfflineEntryIds.value,
                            isManualRefreshing = env.inboxFeedsFeature.isManualRefreshing.value,
                        )
                    base.copy(
                        offlineDownloadProgressByEntryId =
                            filterOfflineDownloadProgress(
                                env.inboxFeedsFeature.offlineDownloadProgressByEntryId.value
                            ) { id ->
                                id in base.inFlightOfflineEntryIds || id in base.entryById
                            }
                    )
                },
                onCommitted = { stamp ->
                    env.domainStreams.recordArchiveSliceCommitted(SLICE_KEY_OFFLINE, stamp)
                },
            )

    private fun assembleState(
        dataAndOpt: OfflineDataAndOpt,
        settings: Settings,
        latestSizes: OfflineCacheSizes,
        inFlightOffline: Set<String>,
        isManualRefreshing: Boolean,
    ): OfflineUiState {
        val data = dataAndOpt.data
        val computedSizes = dataAndOpt.computedSizes
        val effectiveSizes =
            if (latestSizes.totalBytes != computedSizes.totalBytes) latestSizes else computedSizes
        val effectiveEntries =
            applyOptimisticEntryOverlays(
                data?.offlineEntries.orEmpty(),
                dataAndOpt.optimisticFavorites,
                dataAndOpt.optimisticArchives,
            )
        val effectiveById =
            applyOptimisticEntryOverlaysById(
                data?.entryById.orEmpty(),
                dataAndOpt.optimisticFavorites,
                dataAndOpt.optimisticArchives,
            )
        return OfflineUiState(
            isInitialLoading = data == null,
            offlineEntries = effectiveEntries,
            entryById = effectiveById,
            offlineBytesByEntryId = effectiveSizes.bytesByEntryId,
            totalOfflineCacheBytes = effectiveSizes.totalBytes,
            inFlightOfflineEntryIds = inFlightOffline,
            isManualRefreshing = isManualRefreshing,
            settings = settings,
        )
    }
}
