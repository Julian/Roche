package com.grayvines.roche.ui.queue

import com.grayvines.roche.data.ArchiveRevisionStamp
import com.grayvines.roche.data.QueueDomainData
import com.grayvines.roche.data.SLICE_KEY_QUEUE
import com.grayvines.roche.data.resolveSearchableFeedTitle
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.ui.catalog.CatalogCollectionFeatureModel
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.home.computeInProgressItems
import com.grayvines.roche.ui.home.filterOptimisticStartedEntries
import com.grayvines.roche.ui.shell.DestinationUiEnv
import com.grayvines.roche.ui.shell.OptimisticEntryTriagePatch
import com.grayvines.roche.ui.shell.QueueUiState
import com.grayvines.roche.ui.shell.applyOptimisticEntryOverlays
import com.grayvines.roche.ui.shell.applyOptimisticEntryOverlaysById
import com.grayvines.roche.ui.shell.stateInTrackedDestination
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
    private val queueStampedFlow =
        env.domainStreams.queueStamped
            .map<
                Pair<QueueDomainData, ArchiveRevisionStamp>,
                Pair<QueueDomainData?, ArchiveRevisionStamp>,
            > {
                it.first to it.second
            }
            .onStart { emit(env.domainStreams.latestQueue to ArchiveRevisionStamp.ZERO) }
            .distinctUntilChanged()

    private val queueDomainFlow = queueStampedFlow.map { it.first }.distinctUntilChanged()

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
        combine(
                queueStampedFlow,
                env.optimisticFavoritesFlow,
                env.optimisticArchivesFlow,
                ::Triple,
            )
            .distinctUntilChanged()

    val state: StateFlow<QueueUiState> =
        combine(
                queueAndOptFlow,
                env.redactedSettingsForUi,
                env.transientState.map { it.selectedWantCollectionId }.distinctUntilChanged(),
                activeWantQueueMetaFlow,
                env.inboxFeedsFeature.isManualRefreshing,
            ) { queueAndOpt, settings, selectedWantCollectionId, wantQueueMeta, isManualRefreshing
                ->
                assembleState(
                    queueAndOpt = queueAndOpt,
                    settings = settings,
                    selectedWantCollectionId = selectedWantCollectionId,
                    wantQueueMeta = wantQueueMeta,
                    isManualRefreshing = isManualRefreshing,
                ) to queueAndOpt.first.second
            }
            .distinctUntilChanged()
            .stateInTrackedDestination(
                env = env,
                sliceKey = SLICE_KEY_QUEUE,
                snapshotNow = {
                    assembleState(
                        queueAndOpt =
                            Triple(
                                env.domainStreams.latestQueue to ArchiveRevisionStamp.ZERO,
                                env.transientState.value.optimisticFavorites,
                                env.transientState.value.optimisticArchives,
                            ),
                        settings = env.currentRedactedSettings(),
                        selectedWantCollectionId =
                            env.transientState.value.selectedWantCollectionId,
                        wantQueueMeta =
                            ActiveWantQueueMeta(
                                wantQueue = catalogCollectionFeature.activeWantQueueState.value
                            ),
                        isManualRefreshing = env.inboxFeedsFeature.isManualRefreshing.value,
                    )
                },
                onCommitted = { stamp ->
                    env.domainStreams.recordArchiveSliceCommitted(SLICE_KEY_QUEUE, stamp)
                },
            )

    private fun assembleState(
        queueAndOpt:
            Triple<
                Pair<QueueDomainData?, ArchiveRevisionStamp>,
                Map<String, Boolean>,
                Map<String, OptimisticEntryTriagePatch>,
            >,
        settings: Settings,
        selectedWantCollectionId: String?,
        wantQueueMeta: ActiveWantQueueMeta,
        isManualRefreshing: Boolean,
    ): QueueUiState {
        val (stampedData, optimisticFavorites, optimisticArchives) = queueAndOpt
        val data = stampedData.first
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
        val effectiveQueue =
            applyOptimisticEntryOverlays(data.queueEntries, optimisticFavorites, optimisticArchives)
                .filter { !it.isArchived && !it.isFinished && it.isPlayableAudio }
        val effectiveInProgressReader =
            applyOptimisticEntryOverlays(
                    data.inProgressReaderEntries,
                    optimisticFavorites,
                    optimisticArchives,
                )
                .filter { it.isInProgress }
        val effectiveById =
            applyOptimisticEntryOverlaysById(
                data.entryById,
                optimisticFavorites,
                optimisticArchives,
            )
        val effectiveStarted =
            filterOptimisticStartedEntries(data.catalog.activeStartedEntries, optimisticArchives)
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
            inProgressItems = computeInProgressItems(effectiveInProgressReader, effectiveStarted),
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
