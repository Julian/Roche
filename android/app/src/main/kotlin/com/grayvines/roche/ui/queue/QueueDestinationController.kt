package com.grayvines.roche.ui.queue

import com.grayvines.roche.data.QueueDomainData
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.ui.catalog.CatalogCollectionFeatureModel
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.home.computeInProgressItems
import com.grayvines.roche.ui.shell.DestinationUiEnv
import com.grayvines.roche.ui.shell.QueueUiState
import com.grayvines.roche.ui.shell.applyOptimisticFavorites
import com.grayvines.roche.ui.shell.stateInDestination
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

/**
 * Destination-scoped state holder for Queue. Loads ONLY audio queue, in-progress items, and want
 * queues while Queue is actively subscribed.
 */
internal class QueueDestinationController(
    private val env: DestinationUiEnv,
    private val catalogCollectionFeature: CatalogCollectionFeatureModel,
) {
    private val queueDomainFlow =
        env.domainStreams.queue
            .map<QueueDomainData, QueueDomainData?> { it }
            .onStart { emit(env.domainStreams.latestQueue) }
            .distinctUntilChanged()

    private val activeWantQueueWithReadableFlow =
        catalogCollectionFeature
            .observeActiveWantQueue(
                revisionFlow = env.domainStreams.catalogRevisionStamp,
                wantQueuesFlow =
                    queueDomainFlow
                        .map { it?.catalog?.wantQueues.orEmpty() }
                        .distinctUntilChanged(),
                selectedWantCollectionIdFlow =
                    env.transientState.map { it.selectedWantCollectionId }.distinctUntilChanged(),
            )
            .onStart { emit(catalogCollectionFeature.activeWantQueueState.value) }
            .distinctUntilChanged()
            .conflate()
            .map { wantQueue ->
                val ids = wantQueue.entries.map { it.entry.id }
                val readable =
                    if (ids.isEmpty()) emptySet() else env.repository.inbox.loadLiveEntryIdsIn(ids)
                wantQueue to readable
            }
            .distinctUntilChanged()

    private val queueAndOptFlow =
        combine(queueDomainFlow, env.optimisticFavoritesFlow, ::Pair).distinctUntilChanged()

    val state: StateFlow<QueueUiState> =
        combine(
                queueAndOptFlow,
                env.redactedSettingsForUi,
                env.transientState.map { it.selectedWantCollectionId }.distinctUntilChanged(),
                activeWantQueueWithReadableFlow,
                env.inboxFeedsFeature.isManualRefreshing,
                ::assembleState,
            )
            .distinctUntilChanged()
            .stateInDestination(env) {
                assembleState(
                    queueAndOpt =
                        env.domainStreams.latestQueue to
                            env.transientState.value.optimisticFavorites,
                    settings = env.currentRedactedSettings(),
                    selectedWantCollectionId = env.transientState.value.selectedWantCollectionId,
                    wantQueueAndReadable =
                        catalogCollectionFeature.activeWantQueueState.value to emptySet(),
                    isManualRefreshing = env.inboxFeedsFeature.isManualRefreshing.value,
                )
            }

    private fun assembleState(
        queueAndOpt: Pair<QueueDomainData?, Map<String, Boolean>>,
        settings: Settings,
        selectedWantCollectionId: String?,
        wantQueueAndReadable: Pair<CatalogCollectionUiState, Set<String>>,
        isManualRefreshing: Boolean,
    ): QueueUiState {
        val (data, optimisticFavorites) = queueAndOpt
        val (activeWantQueue, extraReadableIds) = wantQueueAndReadable
        if (data == null) {
            return QueueUiState(
                isInitialLoading = true,
                selectedWantCollectionId = selectedWantCollectionId,
                activeWantQueue = activeWantQueue,
                isManualRefreshing = isManualRefreshing,
                settings = settings,
            )
        }
        val effectiveQueue = applyOptimisticFavorites(data.queueEntries, optimisticFavorites)
        val effectiveInProgressReader =
            applyOptimisticFavorites(data.inProgressReaderEntries, optimisticFavorites)
        val effectiveById =
            if (optimisticFavorites.isEmpty()) {
                data.entryById
            } else {
                data.entryById.mapValues { (id, entry) ->
                    val opt = optimisticFavorites[id]
                    if (opt != null && entry.isFavorite != opt) {
                        entry.copy(isFavorite = opt)
                    } else {
                        entry
                    }
                }
            }
        val readableIds =
            if (extraReadableIds.isEmpty()) {
                effectiveById.keys
            } else {
                effectiveById.keys + extraReadableIds
            }
        return QueueUiState(
            isInitialLoading = false,
            entryById = effectiveById,
            audioQueueEntryIds = data.audioQueueEntryIds,
            queueEntries = effectiveQueue,
            catalog = data.catalog,
            inProgressItems =
                computeInProgressItems(
                    effectiveInProgressReader,
                    data.catalog.activeStartedEntries,
                ),
            selectedWantCollectionId = selectedWantCollectionId,
            activeWantQueue = activeWantQueue,
            readableEntryIds = readableIds,
            subscribedFeedIds = data.subscribedFeedIds,
            isManualRefreshing = isManualRefreshing,
            settings = settings,
        )
    }
}
