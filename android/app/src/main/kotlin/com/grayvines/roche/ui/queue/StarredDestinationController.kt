package com.grayvines.roche.ui.queue

import com.grayvines.roche.data.StarredDomainData
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.ui.catalog.CatalogCollectionFeatureModel
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.shell.DestinationUiEnv
import com.grayvines.roche.ui.shell.StarredUiState
import com.grayvines.roche.ui.shell.applyOptimisticFavorites
import com.grayvines.roche.ui.shell.stateInDestination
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
                env.domainStreams.starred
                    .map<StarredDomainData, StarredDomainData?> { it }
                    .onStart { emit(env.domainStreams.latestStarred) }
                    .distinctUntilChanged(),
                env.optimisticFavoritesFlow,
                ::Pair,
            )
            .distinctUntilChanged()

    private val starredCollectionFlow =
        catalogCollectionFeature
            .observeStarredCollection(env.domainStreams.catalogRevisionStamp)
            .onStart { emit(catalogCollectionFeature.starredCollectionState.value) }
            .distinctUntilChanged()

    val state: StateFlow<StarredUiState> =
        combine(
                starredAndOptFlow,
                env.redactedSettingsForUi,
                starredCollectionFlow,
                env.inboxFeedsFeature.inFlightOfflineEntryIds,
                env.inboxFeedsFeature.isManualRefreshing,
                ::assembleState,
            )
            .distinctUntilChanged()
            .stateInDestination(env) {
                assembleState(
                    starredAndOpt =
                        env.domainStreams.latestStarred to
                            env.transientState.value.optimisticFavorites,
                    settings = env.currentRedactedSettings(),
                    starredCollection = catalogCollectionFeature.starredCollectionState.value,
                    inFlightOfflineEntryIds = env.inboxFeedsFeature.inFlightOfflineEntryIds.value,
                    isManualRefreshing = env.inboxFeedsFeature.isManualRefreshing.value,
                )
            }

    private fun assembleState(
        starredAndOpt: Pair<StarredDomainData?, Map<String, Boolean>>,
        settings: Settings,
        starredCollection: CatalogCollectionUiState,
        inFlightOfflineEntryIds: Set<String>,
        isManualRefreshing: Boolean,
    ): StarredUiState {
        val (data, optimisticFavorites) = starredAndOpt
        if (data == null) {
            return StarredUiState(
                isInitialLoading = true,
                starredCollection = starredCollection,
                inFlightOfflineEntryIds = inFlightOfflineEntryIds,
                isManualRefreshing = isManualRefreshing,
                settings = settings,
            )
        }
        val effectiveStarred = resolveEffectiveStarred(data.starredEntries, optimisticFavorites)
        val byId = HashMap<String, InboxEntry>(data.entryById.size + effectiveStarred.size)
        for ((id, entry) in data.entryById) {
            val opt = optimisticFavorites[id]
            byId[id] =
                if (opt != null && entry.isFavorite != opt) entry.copy(isFavorite = opt) else entry
        }
        for (entry in effectiveStarred) {
            byId[entry.id] = entry
        }
        val starredIds = computeEffectiveStarredIds(data.allStarredEntryIds, optimisticFavorites)
        return StarredUiState(
            isInitialLoading = false,
            starredEntries = effectiveStarred,
            entryById = byId,
            audioQueueEntryIds = data.audioQueueEntryIds,
            starredCollection = starredCollection,
            catalog = CatalogSnapshot(starredEntryIds = starredIds),
            readableEntryIds = byId.keys,
            subscribedFeedIds = data.subscribedFeedIds,
            inFlightOfflineEntryIds = inFlightOfflineEntryIds,
            isManualRefreshing = isManualRefreshing,
            settings = settings,
        )
    }

    private fun computeEffectiveStarredIds(
        persistedIds: Set<String>,
        optimisticFavorites: Map<String, Boolean>,
    ): Set<String> {
        if (optimisticFavorites.isEmpty()) return persistedIds
        val result = HashSet<String>(persistedIds.size + optimisticFavorites.size)
        result.addAll(persistedIds)
        for ((id, fav) in optimisticFavorites) {
            if (fav) result.add(id) else result.remove(id)
        }
        return result
    }

    private fun resolveEffectiveStarred(
        loaded: List<InboxEntry>,
        optimisticFavorites: Map<String, Boolean>,
    ): List<InboxEntry> {
        if (optimisticFavorites.isEmpty()) return loaded
        val retained =
            applyOptimisticFavorites(loaded, optimisticFavorites)
                .filter { it.isFavorite }
                .toMutableList()
        val presentIds = retained.mapTo(HashSet(retained.size)) { it.id }
        for ((id, fav) in optimisticFavorites) {
            if (!fav || id in presentIds) continue
            env.domainStreams.recentEntries.get(id)?.copy(isFavorite = true)?.let { candidate ->
                retained.add(0, candidate)
                presentIds.add(id)
            }
        }
        return retained
    }
}
