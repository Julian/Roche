package com.grayvines.roche.ui.reader

import com.grayvines.roche.data.ArchiveRevisionStamp
import com.grayvines.roche.data.ReaderDomainData
import com.grayvines.roche.data.ReaderTargetSpec
import com.grayvines.roche.data.SLICE_KEY_READER
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ReaderSimulcastBundle
import com.grayvines.roche.playback.PodcastPlayerState
import com.grayvines.roche.ui.shell.DestinationUiEnv
import com.grayvines.roche.ui.shell.OptimisticEntryTriagePatch
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.activeTab
import com.grayvines.roche.ui.shell.applyOptimisticEntryOverlays
import com.grayvines.roche.ui.shell.applyOptimisticEntryOverlaysById
import com.grayvines.roche.ui.shell.applySingleEntryOverlays
import com.grayvines.roche.ui.shell.isSearchOpen
import com.grayvines.roche.ui.shell.selectedFeedId
import com.grayvines.roche.ui.shell.selectedReaderEntryId
import com.grayvines.roche.ui.shell.selectedReaderExactEdition
import com.grayvines.roche.ui.shell.selectedReaderRequestedEntryId
import com.grayvines.roche.ui.shell.selectedTag
import com.grayvines.roche.ui.shell.stateInTrackedDestination
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

private data class ReaderNavContext(
    val activeTab: AppTab,
    val selectedFeedId: String?,
    val selectedTag: String?,
    val selectedReaderEntryId: String?,
    val isSearchOpen: Boolean,
)

/**
 * Destination-scoped state holder for Reader and Player surfaces. Loads ONLY the active reader
 * entry, active audio episode, audio queue, and referenced feed metadata, with instant Frame-1
 * entry lookup from [RecentEntryCache].
 */
internal class ReaderDestinationController(
    private val env: DestinationUiEnv,
    private val readerFeature: ReaderFeatureModel,
    private val playerStateFlow: StateFlow<PodcastPlayerState>,
) {
    private val targetSpecFlow =
        combine(
                env.navBackStack
                    .map {
                        Triple(
                            it.selectedReaderEntryId,
                            it.selectedReaderRequestedEntryId,
                            it.selectedReaderExactEdition,
                        )
                    }
                    .distinctUntilChanged(),
                playerStateFlow.map { it.currentEntryId }.distinctUntilChanged(),
            ) { (readerId, requestedId, exactEdition), playerId ->
                ReaderTargetSpec(
                    readerEntryId = readerId,
                    readerRequestedEntryId = requestedId,
                    exactEdition = exactEdition,
                    playerEntryId = playerId,
                )
            }
            .distinctUntilChanged()

    private val readerDataWithOptFlow =
        combine(
                env.domainStreams
                    .readerStamped(
                        targetSpecFlow = targetSpecFlow,
                        selectedFeedIdFlow =
                            env.navBackStack.map { it.selectedFeedId }.distinctUntilChanged(),
                    )
                    .onStart { emit(buildFallbackReaderData() to ArchiveRevisionStamp.ZERO) }
                    .distinctUntilChanged(),
                env.optimisticFavoritesFlow,
                env.optimisticArchivesFlow,
                ::Triple,
            )
            .distinctUntilChanged()

    val state: StateFlow<ReaderUiState> =
        combine(
                readerDataWithOptFlow,
                env.redactedSettingsForUi,
                readerFeature.state,
                env.navBackStack.map { it.toReaderNavContext() }.distinctUntilChanged(),
                env.inboxFeedsFeature.inFlightOfflineEntryIds,
            ) { dataAndOpt, settings, reader, nav, inFlightOffline ->
                assembleState(dataAndOpt, settings, reader, nav, inFlightOffline) to
                    dataAndOpt.first.second
            }
            .distinctUntilChanged()
            .stateInTrackedDestination(
                env = env,
                sliceKey = SLICE_KEY_READER,
                snapshotNow = {
                    assembleState(
                        dataAndOpt =
                            Triple(
                                buildFallbackReaderData() to ArchiveRevisionStamp.ZERO,
                                env.transientState.value.optimisticFavorites,
                                env.transientState.value.optimisticArchives,
                            ),
                        settings = env.currentRedactedSettings(),
                        reader = readerFeature.state.value,
                        nav = env.navBackStack.value.toReaderNavContext(),
                        inFlightOfflineEntryIds =
                            env.inboxFeedsFeature.inFlightOfflineEntryIds.value,
                    )
                },
                onCommitted = { stamp ->
                    env.domainStreams.recordArchiveSliceCommitted(SLICE_KEY_READER, stamp)
                },
            )

    private fun buildFallbackReaderData(): ReaderDomainData {
        val targetIds =
            setOfNotNull(
                env.navBackStack.value.selectedReaderEntryId,
                env.navBackStack.value.selectedReaderRequestedEntryId,
                playerStateFlow.value.currentEntryId,
            )
        val cachedPlayback = env.domainStreams.latestPlaybackAudio
        val cachedQueue = env.domainStreams.latestQueue
        val audioQueueIds =
            cachedPlayback?.audioQueueEntryIds ?: cachedQueue?.audioQueueEntryIds.orEmpty()
        val cachedById = HashMap<String, InboxEntry>()
        cachedPlayback?.entries?.forEach { cachedById[it.id] = it }
        cachedQueue?.entryById?.forEach { (id, entry) -> cachedById.putIfAbsent(id, entry) }
        for (id in targetIds) {
            if (id !in cachedById) {
                env.domainStreams.recentEntries.get(id)?.let { cachedById[id] = it }
            }
        }
        for (id in audioQueueIds) {
            if (id !in cachedById) {
                env.domainStreams.recentEntries.get(id)?.let { cachedById[id] = it }
            }
        }
        val queueEntries = audioQueueIds.mapNotNull { id ->
            cachedById[id]?.takeIf { !it.isArchived && !it.isFinished && it.isPlayableAudio }
        }
        val selectedFeedId = env.navBackStack.value.selectedFeedId
        val cachedFeeds =
            (env.domainStreams.latestFeeds?.feeds.orEmpty() + cachedPlayback?.feeds.orEmpty())
                .distinctBy { it.id }
        return ReaderDomainData(
            entryById = cachedById,
            feeds = cachedFeeds,
            audioQueueEntryIds = audioQueueIds,
            queueEntries = queueEntries,
            selectedFeedTitle =
                selectedFeedId?.let { id ->
                    cachedFeeds.firstOrNull { it.id == id }?.title
                },
        )
    }

    private fun assembleState(
        dataAndOpt:
            Triple<
                Pair<ReaderDomainData, ArchiveRevisionStamp>,
                Map<String, Boolean>,
                Map<String, OptimisticEntryTriagePatch>,
            >,
        settings: Settings,
        reader: ReaderFeatureState,
        nav: ReaderNavContext,
        inFlightOfflineEntryIds: Set<String>,
    ): ReaderUiState {
        val (stampedData, optimisticFavorites, optimisticArchives) = dataAndOpt
        val data = stampedData.first
        val effectiveById =
            applyOptimisticEntryOverlaysById(
                data.entryById,
                optimisticFavorites,
                optimisticArchives,
            )
        val effectiveQueue =
            applyOptimisticEntryOverlays(data.queueEntries, optimisticFavorites, optimisticArchives)
                .filter { !it.isArchived && !it.isFinished && it.isPlayableAudio }
        val selectedId = nav.selectedReaderEntryId
        val activeEntry =
            resolveActiveEntryForAssemble(
                selectedId,
                data,
                effectiveById,
                reader,
                optimisticFavorites,
                optimisticArchives,
            )
        val entryMapWithActive =
            if (activeEntry != null && activeEntry.id !in effectiveById) {
                effectiveById + (activeEntry.id to activeEntry)
            } else {
                effectiveById
            }
        val effectiveBundles =
            overlaySimulcastBundles(
                data.simulcastBundlesByEntryId,
                optimisticFavorites,
                optimisticArchives,
            )
        return ReaderUiState(
            selectedReaderEntryId = selectedId,
            activeReaderEntry = activeEntry,
            entryById = entryMapWithActive,
            readerContent =
                reader.readerContent?.takeIf { selectedId != null && it.itemId == selectedId },
            activePlayerNotesContent = reader.activePlayerNotesContent,
            feeds = data.feeds,
            audioQueueEntryIds = data.audioQueueEntryIds,
            queueEntries = effectiveQueue,
            isReaderHydrating = selectedId != null && selectedId in reader.activeHydratingIds,
            readerContentResetSeq = reader.contentResetSeq,
            inFlightOfflineEntryIds = inFlightOfflineEntryIds,
            activeTab = nav.activeTab,
            isSearchOpen = nav.isSearchOpen,
            selectedFeedId = nav.selectedFeedId,
            selectedFeedTitle =
                data.selectedFeedTitle
                    ?: data.feeds.firstOrNull { it.id == nav.selectedFeedId }?.title,
            selectedTag = nav.selectedTag,
            simulcastBundlesByEntryId = effectiveBundles,
            rebroadcastBundlesByEntryId = data.rebroadcastBundlesByEntryId,
            settings = settings,
        )
    }

    @Suppress("LongParameterList")
    private fun resolveActiveEntryForAssemble(
        selectedId: String?,
        data: ReaderDomainData,
        effectiveById: Map<String, InboxEntry>,
        reader: ReaderFeatureState,
        optimisticFavorites: Map<String, Boolean>,
        optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
    ): InboxEntry? {
        val resolvedSelectedId = selectedId?.let {
            data.rebroadcastBundlesByEntryId[it]?.resolvedEntryId ?: it
        }
        return resolveActiveReaderEntry(
            resolvedSelectedId,
            effectiveById,
            reader,
            optimisticFavorites,
            optimisticArchives,
        )
    }

    private fun resolveActiveReaderEntry(
        selectedId: String?,
        effectiveById: Map<String, InboxEntry>,
        reader: ReaderFeatureState,
        optimisticFavorites: Map<String, Boolean>,
        optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
    ): InboxEntry? {
        val id = selectedId ?: return null
        val archivePatch = optimisticArchives[id]
        val base =
            if (archivePatch?.isDeleted == true) {
                null
            } else {
                effectiveById[id]
                    ?: env.domainStreams.recentEntries.get(id)?.let { cached ->
                        applySingleEntryOverlays(cached, archivePatch, optimisticFavorites[id])
                    }
            }
        return base?.let { entry ->
            val full =
                reader.readerContent?.takeIf { it.itemId == entry.id }
                    ?: reader.activePlayerNotesContent?.takeIf { it.itemId == entry.id }
            entry.mergeReaderContent(full)
        }
    }

    private fun overlaySimulcastBundles(
        bundles: Map<String, ReaderSimulcastBundle>,
        optimisticFavorites: Map<String, Boolean>,
        optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
    ): Map<String, ReaderSimulcastBundle> {
        if (bundles.isEmpty() || optimisticFavorites.isEmpty() && optimisticArchives.isEmpty()) {
            return bundles
        }
        return bundles.mapValues { (_, bundle) ->
            bundle.copy(
                audioEntry =
                    bundle.audioEntry?.let { entry ->
                        overlayNullableEntry(entry, optimisticFavorites, optimisticArchives)
                    },
                videoEntry =
                    bundle.videoEntry?.let { entry ->
                        overlayNullableEntry(entry, optimisticFavorites, optimisticArchives)
                    },
            )
        }
    }

    private fun overlayNullableEntry(
        entry: InboxEntry,
        optimisticFavorites: Map<String, Boolean>,
        optimisticArchives: Map<String, OptimisticEntryTriagePatch>,
    ): InboxEntry? {
        val patch = optimisticArchives[entry.id]
        return if (patch?.isDeleted == true) {
            null
        } else {
            applySingleEntryOverlays(entry, patch, optimisticFavorites[entry.id])
        }
    }

    private fun List<RocheNavKey>.toReaderNavContext(): ReaderNavContext =
        ReaderNavContext(
            activeTab = activeTab,
            selectedFeedId = selectedFeedId,
            selectedTag = selectedTag,
            selectedReaderEntryId = selectedReaderEntryId,
            isSearchOpen = isSearchOpen,
        )
}
