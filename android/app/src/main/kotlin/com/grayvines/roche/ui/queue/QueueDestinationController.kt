package com.grayvines.roche.ui.queue

import com.grayvines.roche.data.QueueDomainData
import com.grayvines.roche.data.resolveSearchableFeedTitle
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.model.InboxEntry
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

private data class ActiveWantQueueMeta(
    val wantQueue: CatalogCollectionUiState,
    val readableIds: Set<String> = emptySet(),
    val feedTitleByEntryId: Map<String, String> = emptyMap(),
)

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

    private val startedEntryIdsFlow =
        queueDomainFlow
            .map { it?.catalog?.activeStartedEntries?.map { entry -> entry.entryId }.orEmpty() }
            .distinctUntilChanged()

    private val activeWantQueueMetaFlow =
        combine(
                catalogCollectionFeature
                    .observeActiveWantQueue(
                        revisionFlow = env.domainStreams.catalogRevisionStamp,
                        wantQueuesFlow =
                            queueDomainFlow
                                .map { it?.catalog?.wantQueues.orEmpty() }
                                .distinctUntilChanged(),
                        selectedWantCollectionIdFlow =
                            env.transientState
                                .map { it.selectedWantCollectionId }
                                .distinctUntilChanged(),
                    )
                    .onStart { emit(catalogCollectionFeature.activeWantQueueState.value) }
                    .distinctUntilChanged(),
                startedEntryIdsFlow,
                ::Pair,
            )
            .distinctUntilChanged()
            .conflate()
            .map { (wantQueue, startedIds) ->
                val wantIds = wantQueue.entries.map { it.entry.id }
                val readable =
                    if (wantIds.isEmpty()) {
                        emptySet()
                    } else {
                        env.repository.inbox.loadLiveEntryIdsIn(wantIds)
                    }
                val titleIds = (wantIds + startedIds).distinct()
                val feedTitles =
                    if (titleIds.isEmpty()) {
                        emptyMap()
                    } else {
                        env.repository.inbox.loadFeedTitlesByEntryIds(titleIds)
                    }
                ActiveWantQueueMeta(
                    wantQueue = wantQueue,
                    readableIds = readable,
                    feedTitleByEntryId = feedTitles,
                )
            }
            .distinctUntilChanged()

    private val queueAndOptFlow =
        combine(queueDomainFlow, env.optimisticFavoritesFlow, ::Pair).distinctUntilChanged()

    val state: StateFlow<QueueUiState> =
        combine(
                queueAndOptFlow,
                env.redactedSettingsForUi,
                env.transientState.map { it.selectedWantCollectionId }.distinctUntilChanged(),
                activeWantQueueMetaFlow,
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
                    wantQueueMeta =
                        ActiveWantQueueMeta(
                            wantQueue = catalogCollectionFeature.activeWantQueueState.value
                        ),
                    isManualRefreshing = env.inboxFeedsFeature.isManualRefreshing.value,
                )
            }

    private fun assembleState(
        queueAndOpt: Pair<QueueDomainData?, Map<String, Boolean>>,
        settings: Settings,
        selectedWantCollectionId: String?,
        wantQueueMeta: ActiveWantQueueMeta,
        isManualRefreshing: Boolean,
    ): QueueUiState {
        val (data, optimisticFavorites) = queueAndOpt
        val activeWantQueue = wantQueueMeta.wantQueue
        if (data == null) {
            return QueueUiState(
                isInitialLoading = true,
                selectedWantCollectionId = selectedWantCollectionId,
                activeWantQueue = activeWantQueue,
                feedTitleByEntryId = wantQueueMeta.feedTitleByEntryId,
                isManualRefreshing = isManualRefreshing,
                settings = settings,
            )
        }
        val effectiveQueue = applyOptimisticFavorites(data.queueEntries, optimisticFavorites)
        val effectiveInProgressReader =
            applyOptimisticFavorites(data.inProgressReaderEntries, optimisticFavorites)
        val effectiveById = applyOptimisticFavoritesById(data.entryById, optimisticFavorites)
        val readableIds =
            if (wantQueueMeta.readableIds.isEmpty()) {
                effectiveById.keys
            } else {
                effectiveById.keys + wantQueueMeta.readableIds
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
            feedTitleByEntryId =
                mergeQueueFeedTitles(wantQueueMeta.feedTitleByEntryId, effectiveById),
            subscribedFeedIds = data.subscribedFeedIds,
            isManualRefreshing = isManualRefreshing,
            settings = settings,
        )
    }
}

internal fun applyOptimisticFavoritesById(
    entryById: Map<String, InboxEntry>,
    optimisticFavorites: Map<String, Boolean>,
): Map<String, InboxEntry> =
    if (optimisticFavorites.isEmpty()) {
        entryById
    } else {
        entryById.mapValues { (id, entry) ->
            val opt = optimisticFavorites[id]
            if (opt != null && entry.isFavorite != opt) entry.copy(isFavorite = opt) else entry
        }
    }

internal fun mergeQueueFeedTitles(
    primaryTitles: Map<String, String>,
    entryById: Map<String, InboxEntry>,
): Map<String, String> = buildMap {
    putAll(primaryTitles)
    for ((id, entry) in entryById) {
        resolveSearchableFeedTitle(entry.feedId, entry.feedTitle)?.let { title ->
            putIfAbsent(id, title)
        }
    }
}
