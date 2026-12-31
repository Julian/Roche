package com.grayvines.roche.ui.queue

import com.grayvines.roche.data.ArchiveRevisionStamp
import com.grayvines.roche.data.SLICE_KEY_STARRED
import com.grayvines.roche.data.StarredDomainData
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.ui.catalog.CatalogCollectionFeatureModel
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.shell.DestinationUiEnv
import com.grayvines.roche.ui.shell.OptimisticEntryTriagePatch
import com.grayvines.roche.ui.shell.StarredUiState
import com.grayvines.roche.ui.shell.applyOptimisticEntryOverlays
import com.grayvines.roche.ui.shell.applyOptimisticEntryOverlaysById
import com.grayvines.roche.ui.shell.filterOfflineDownloadProgress
import com.grayvines.roche.ui.shell.stateInTrackedDestination
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

/**
 * Destination-scoped state holder for Starred. Loads ONLY `STARRED_COLLECTION_ID` live items and
 * the starred catalog collection page while Starred is actively subscribed.
 */
internal class StarredDestinationController(
    private val env: DestinationUiEnv,
    private val catalogCollectionFeature: CatalogCollectionFeatureModel,
) {
    private val starredAndOptFlow =
        combine(
                env.domainStreams.starredStamped
                    .map<
                        Pair<StarredDomainData, ArchiveRevisionStamp>,
                        Pair<StarredDomainData?, ArchiveRevisionStamp>,
                    > {
                        it.first to it.second
                    }
                    .onStart { emit(env.domainStreams.latestStarred to ArchiveRevisionStamp.ZERO) }
                    .distinctUntilChanged(),
                env.optimisticFavoritesFlow,
                env.optimisticArchivesFlow,
                ::Triple,
            )
            .distinctUntilChanged()

    private val starredCollectionFlow =
        catalogCollectionFeature
            .observeStarredCollection(env.domainStreams.catalogRevisionStamp)
            .onStart { emit(catalogCollectionFeature.starredCollectionState.value) }
            .distinctUntilChanged()

    private val baseStateFlow =
        combine(
                starredAndOptFlow,
                env.redactedSettingsForUi,
                starredCollectionFlow,
                env.inboxFeedsFeature.inFlightOfflineEntryIds,
                env.inboxFeedsFeature.isManualRefreshing,
            ) { starredAndOpt, settings, starredCollection, inFlightOffline, isManualRefreshing ->
                assembleState(
                    starredAndOpt = starredAndOpt,
                    settings = settings,
                    starredCollection = starredCollection,
                    inFlightOffline = inFlightOffline,
                    isManualRefreshing = isManualRefreshing,
                ) to starredAndOpt.first.second
            }
            .distinctUntilChanged()

    val state: StateFlow<StarredUiState> =
        combine(
                baseStateFlow,
                env.inboxFeedsFeature.offlineDownloadProgressByEntryId,
            ) { (baseState, stamp), progressByEntryId ->
                val relevantProgress =
                    filterOfflineDownloadProgress(progressByEntryId) { id ->
                        id in baseState.entryById
                    }
                baseState.copy(offlineDownloadProgressByEntryId = relevantProgress) to stamp
            }
            .distinctUntilChanged()
            .stateInTrackedDestination(
                env = env,
                sliceKey = SLICE_KEY_STARRED,
                snapshotNow = {
                    val base =
                        assembleState(
                            starredAndOpt =
                                Triple(
                                    env.domainStreams.latestStarred to ArchiveRevisionStamp.ZERO,
                                    env.transientState.value.optimisticFavorites,
                                    env.transientState.value.optimisticArchives,
                                ),
                            settings = env.currentRedactedSettings(),
                            starredCollection =
                                catalogCollectionFeature.starredCollectionState.value,
                            inFlightOffline = env.inboxFeedsFeature.inFlightOfflineEntryIds.value,
                            isManualRefreshing = env.inboxFeedsFeature.isManualRefreshing.value,
                        )
                    base.copy(
                        offlineDownloadProgressByEntryId =
                            filterOfflineDownloadProgress(
                                env.inboxFeedsFeature.offlineDownloadProgressByEntryId.value
                            ) { id ->
                                id in base.entryById
                            }
                    )
                },
                onCommitted = { stamp ->
                    env.domainStreams.recordArchiveSliceCommitted(SLICE_KEY_STARRED, stamp)
                },
            )

    private fun assembleState(
        starredAndOpt:
            Triple<
                Pair<StarredDomainData?, ArchiveRevisionStamp>,
                Map<String, Boolean>,
                Map<String, OptimisticEntryTriagePatch>,
            >,
        settings: Settings,
        starredCollection: CatalogCollectionUiState,
        inFlightOffline: Set<String>,
        isManualRefreshing: Boolean,
    ): StarredUiState {
        val (stampedData, optimisticFavorites, optimisticArchives) = starredAndOpt
        val data = stampedData.first
        if (data == null) {
            return StarredUiState(
                isInitialLoading = true,
                starredCollection = starredCollection,
                inFlightOfflineEntryIds = inFlightOffline,
                isManualRefreshing = isManualRefreshing,
                settings = settings,
            )
        }
        val effectiveStarred =
            resolveEffectiveStarred(data.starredEntries, optimisticFavorites, optimisticArchives)
        val overlaidById =
            applyOptimisticEntryOverlaysById(
                data.entryById,
                optimisticFavorites,
                optimisticArchives,
            )
        val byId = HashMap<String, InboxEntry>(overlaidById.size + effectiveStarred.size)
        byId.putAll(overlaidById)
        for (entry in effectiveStarred) {
            byId[entry.id] = entry
        }
        val starredIds =
            computeEffectiveStarredIds(
                data.allStarredEntryIds,
                optimisticFavorites,
                optimisticArchives,
            )
        return StarredUiState(
            isInitialLoading = false,
            starredEntries = effectiveStarred,
            entryById = byId,
            audioQueueEntryIds = data.audioQueueEntryIds,
            starredCollection = starredCollection,
            catalog = CatalogSnapshot(starredEntryIds = starredIds),
            readableEntryIds = byId.keys,
            subscribedFeedIds = data.subscribedFeedIds,
            inFlightOfflineEntryIds = inFlightOffline,
            isManualRefreshing = isManualRefreshing,
            settings = settings,
        )
    }

    private fun computeEffectiveStarredIds(
        persistedIds: Set<String>,
        optimisticFavorites: Map<String, Boolean>,
        optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
    ): Set<String> {
        if (optimisticFavorites.isEmpty() && optimisticArchives.isEmpty()) return persistedIds
        val result = HashSet<String>(persistedIds.size + optimisticFavorites.size)
        result.addAll(persistedIds)
        for ((id, fav) in optimisticFavorites) {
            if (fav) result.add(id) else result.remove(id)
        }
        for ((id, patch) in optimisticArchives) {
            if (patch.isDeleted) result.remove(id)
        }
        return result
    }

    private fun resolveEffectiveStarred(
        loaded: List<InboxEntry>,
        optimisticFavorites: Map<String, Boolean>,
        optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
    ): List<InboxEntry> {
        if (optimisticFavorites.isEmpty() && optimisticArchives.isEmpty()) return loaded
        val retained =
            applyOptimisticEntryOverlays(loaded, optimisticFavorites, optimisticArchives)
                .filter { it.isFavorite }
                .toMutableList()
        val presentIds = retained.mapTo(HashSet(retained.size)) { it.id }
        for ((id, fav) in optimisticFavorites) {
            val archivePatch = optimisticArchives[id]
            val cached =
                if (fav && id !in presentIds && archivePatch?.isDeleted != true) {
                    env.domainStreams.recentEntries.get(id)
                } else {
                    null
                }
            if (cached != null) {
                val candidate = (archivePatch?.applyTo(cached) ?: cached).copy(isFavorite = true)
                retained.add(0, candidate)
                presentIds.add(id)
            }
        }
        return retained
    }
}
