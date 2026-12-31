package com.grayvines.roche.ui.reader

import com.grayvines.roche.data.ArchiveRevisionStamp
import com.grayvines.roche.data.PlaybackAudioData
import com.grayvines.roche.data.QueueDomainData
import com.grayvines.roche.data.ReaderDomainData
import com.grayvines.roche.data.ReaderTargetSpec
import com.grayvines.roche.data.SLICE_KEY_READER
import com.grayvines.roche.data.local.followMergedIdInDao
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
import com.grayvines.roche.ui.shell.catalogDetailBelowTopReaderId
import com.grayvines.roche.ui.shell.filterOfflineDownloadProgress
import com.grayvines.roche.ui.shell.isSearchOpen
import com.grayvines.roche.ui.shell.previousBoardReaderId
import com.grayvines.roche.ui.shell.previousReaderEntryId
import com.grayvines.roche.ui.shell.selectedFeedId
import com.grayvines.roche.ui.shell.selectedReaderEntryId
import com.grayvines.roche.ui.shell.selectedReaderExactEdition
import com.grayvines.roche.ui.shell.selectedReaderRequestedEntryId
import com.grayvines.roche.ui.shell.selectedTag
import com.grayvines.roche.ui.shell.stateInTrackedDestination
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

private data class ReaderNavContext(
    val activeTab: AppTab,
    val selectedFeedId: String?,
    val selectedTag: String?,
    val selectedReaderEntryId: String?,
    val previousReaderEntryId: String?,
    val previousBoardReaderId: String?,
    val previousCatalogDetailEntryId: String?,
    val previousCatalogDetailTitle: String? = null,
    val isSearchOpen: Boolean,
)

private data class ReaderTargetNavKey(
    val readerEntryId: String?,
    val requestedEntryId: String?,
    val exactEdition: Boolean,
    val previousReaderEntryId: String?,
    val previousBoardId: String?,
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
                        ReaderTargetNavKey(
                            readerEntryId = it.selectedReaderEntryId,
                            requestedEntryId = it.selectedReaderRequestedEntryId,
                            exactEdition = it.selectedReaderExactEdition,
                            previousReaderEntryId = it.previousReaderEntryId,
                            previousBoardId = it.previousBoardReaderId,
                        )
                    }
                    .distinctUntilChanged(),
                playerStateFlow.map { it.currentEntryId }.distinctUntilChanged(),
            ) { navKey, playerId ->
                ReaderTargetSpec(
                    readerEntryId = navKey.readerEntryId,
                    readerRequestedEntryId = navKey.requestedEntryId,
                    exactEdition = navKey.exactEdition,
                    playerEntryId = playerId,
                    previousReaderEntryId = navKey.previousReaderEntryId,
                    previousBoardId = navKey.previousBoardId,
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

    @OptIn(ExperimentalCoroutinesApi::class)
    private val previousCatalogDetailTitleFlow: Flow<String?> =
        env.navBackStack
            .map { it.catalogDetailBelowTopReaderId }
            .distinctUntilChanged()
            .flatMapLatest { detailId ->
                if (detailId == null) {
                    flowOf<String?>(null)
                } else {
                    flow {
                        val cached = lookupCachedCatalogDetailTitle(detailId)
                        emit(cached)
                        val resolved = resolveCatalogDetailTitleFromDao(detailId)
                        if (resolved != null && resolved != cached) {
                            emit(resolved)
                        }
                    }
                }
            }
            .distinctUntilChanged()

    private val readerNavContextFlow: Flow<ReaderNavContext> =
        combine(
                env.navBackStack.map { it.toReaderNavContext() }.distinctUntilChanged(),
                previousCatalogDetailTitleFlow,
            ) { nav, detailTitle ->
                nav.copy(previousCatalogDetailTitle = detailTitle)
            }
            .distinctUntilChanged()

    private val baseStateFlow: Flow<Pair<ReaderUiState, ArchiveRevisionStamp>> =
        combine(
                readerDataWithOptFlow,
                env.redactedSettingsForUi,
                readerFeature.state,
                readerNavContextFlow,
                env.inboxFeedsFeature.inFlightOfflineEntryIds,
            ) { dataAndOpt, settings, reader, nav, inFlightOffline ->
                assembleState(dataAndOpt, settings, reader, nav, inFlightOffline) to
                    dataAndOpt.first.second
            }
            .distinctUntilChanged()

    val state: StateFlow<ReaderUiState> =
        combine(
                baseStateFlow,
                env.inboxFeedsFeature.offlineDownloadProgressByEntryId,
            ) { (baseState, stamp), progressByEntryId ->
                val relevantProgress =
                    filterOfflineDownloadProgress(progressByEntryId) { id ->
                        isRelevantReaderProgressId(baseState, id)
                    }
                baseState.copy(offlineDownloadProgressByEntryId = relevantProgress) to stamp
            }
            .distinctUntilChanged()
            .stateInTrackedDestination(
                env = env,
                sliceKey = SLICE_KEY_READER,
                snapshotNow = {
                    val base =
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
                            inFlightOffline = env.inboxFeedsFeature.inFlightOfflineEntryIds.value,
                        )
                    base.copy(
                        offlineDownloadProgressByEntryId =
                            filterOfflineDownloadProgress(
                                env.inboxFeedsFeature.offlineDownloadProgressByEntryId.value
                            ) { id ->
                                isRelevantReaderProgressId(base, id)
                            }
                    )
                },
                onCommitted = { stamp ->
                    env.domainStreams.recordArchiveSliceCommitted(SLICE_KEY_READER, stamp)
                },
            )

    private fun isRelevantReaderProgressId(state: ReaderUiState, id: String): Boolean =
        id in state.entryById ||
            id == state.selectedReaderEntryId ||
            id == state.activeReaderEntry?.id ||
            state.simulcastBundlesByEntryId.values.any {
                it.audioEntry?.id == id || it.videoEntry?.id == id
            }

    private fun buildFallbackReaderData(): ReaderDomainData {
        val navStack = env.navBackStack.value
        val targetIds =
            setOfNotNull(
                navStack.selectedReaderEntryId,
                navStack.selectedReaderRequestedEntryId,
                playerStateFlow.value.currentEntryId,
            )
        val cachedPlayback = env.domainStreams.latestPlaybackAudio
        val cachedQueue = env.domainStreams.latestQueue
        val audioQueueIds =
            cachedPlayback?.audioQueueEntryIds ?: cachedQueue?.audioQueueEntryIds.orEmpty()
        val cachedById =
            collectFallbackCachedEntries(cachedPlayback, cachedQueue, targetIds, audioQueueIds)
        val queueEntries = audioQueueIds.mapNotNull { id ->
            cachedById[id]?.takeIf { !it.isArchived && !it.isFinished && it.isPlayableAudio }
        }
        val cachedFeeds =
            (env.domainStreams.latestFeeds?.feeds.orEmpty() + cachedPlayback?.feeds.orEmpty())
                .distinctBy { it.id }
        return ReaderDomainData(
            entryById = cachedById,
            feeds = cachedFeeds,
            audioQueueEntryIds = audioQueueIds,
            queueEntries = queueEntries,
            selectedFeedTitle =
                navStack.selectedFeedId?.let { id ->
                    cachedFeeds.firstOrNull { it.id == id }?.title
                },
            previousReaderTitle =
                lookupCachedEntryTitle(navStack.previousReaderEntryId, cachedById),
            previousBoardTitle = lookupCachedBoardTitle(navStack.previousBoardReaderId),
        )
    }

    private fun collectFallbackCachedEntries(
        cachedPlayback: PlaybackAudioData?,
        cachedQueue: QueueDomainData?,
        targetIds: Set<String>,
        audioQueueIds: List<String>,
    ): Map<String, InboxEntry> {
        val cachedById = HashMap<String, InboxEntry>()
        cachedPlayback?.entries?.forEach { cachedById[it.id] = it }
        cachedQueue?.entryById?.forEach { (id, entry) -> cachedById.putIfAbsent(id, entry) }
        for (id in targetIds + audioQueueIds) {
            if (id !in cachedById) {
                env.domainStreams.recentEntries.get(id)?.let { cachedById[id] = it }
            }
        }
        return cachedById
    }

    private fun lookupCachedEntryTitle(
        entryId: String?,
        entryById: Map<String, InboxEntry>,
    ): String? = entryId?.let { id ->
        entryById[id]?.title ?: env.domainStreams.recentEntries.get(id)?.title
    }

    private fun lookupCachedBoardTitle(boardId: String?): String? = boardId?.let { id ->
        env.domainStreams.latestBoards?.boards?.firstOrNull { it.id == id }?.title
    }

    private fun lookupCachedCatalogDetailTitle(entryId: String?): String? {
        val id = entryId ?: return null
        return env.domainStreams.recentEntries.get(id)?.title
            ?: env.domainStreams.latestCatalogOverview
                ?.recentDiaryEntries
                ?.firstOrNull { it.entryId == id }
                ?.title
            ?: env.domainStreams.latestCatalogOverview
                ?.wantToReadPreview
                ?.firstOrNull { it.entry.id == id }
                ?.entry
                ?.title
    }

    private suspend fun resolveCatalogDetailTitleFromDao(entryId: String): String? {
        val dao = env.domainStreams.dao
        val resolvedId = followMergedIdInDao(dao, entryId) ?: entryId
        return dao.getEntryById(resolvedId)?.title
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
        inFlightOffline: Set<String>,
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
        val activeEntry =
            resolveActiveEntryForAssemble(
                nav.selectedReaderEntryId,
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
        return buildReaderUiState(
            data = data,
            entryMapWithActive = entryMapWithActive,
            activeEntry = activeEntry,
            effectiveQueue = effectiveQueue,
            effectiveBundles = effectiveBundles,
            settings = settings,
            reader = reader,
            nav = nav,
            inFlightOffline = inFlightOffline,
        )
    }

    @Suppress("LongParameterList")
    private fun buildReaderUiState(
        data: ReaderDomainData,
        entryMapWithActive: Map<String, InboxEntry>,
        activeEntry: InboxEntry?,
        effectiveQueue: List<InboxEntry>,
        effectiveBundles: Map<String, ReaderSimulcastBundle>,
        settings: Settings,
        reader: ReaderFeatureState,
        nav: ReaderNavContext,
        inFlightOffline: Set<String>,
    ): ReaderUiState {
        val selectedId = nav.selectedReaderEntryId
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
            inFlightOfflineEntryIds = inFlightOffline,
            activeTab = nav.activeTab,
            isSearchOpen = nav.isSearchOpen,
            selectedFeedId = nav.selectedFeedId,
            selectedFeedTitle =
                data.selectedFeedTitle
                    ?: data.feeds.firstOrNull { it.id == nav.selectedFeedId }?.title,
            selectedTag = nav.selectedTag,
            isAboveReader = nav.previousReaderEntryId != null,
            previousReaderTitle =
                data.previousReaderTitle
                    ?: lookupCachedEntryTitle(nav.previousReaderEntryId, entryMapWithActive),
            isAboveBoardReader = nav.previousBoardReaderId != null,
            previousBoardTitle =
                data.previousBoardTitle ?: lookupCachedBoardTitle(nav.previousBoardReaderId),
            isAboveCatalogDetail = nav.previousCatalogDetailEntryId != null,
            previousCatalogDetailTitle =
                nav.previousCatalogDetailTitle
                    ?: lookupCachedCatalogDetailTitle(nav.previousCatalogDetailEntryId),
            simulcastBundlesByEntryId = effectiveBundles,
            rebroadcastBundlesByEntryId = data.rebroadcastBundlesByEntryId,
            foundInLinksByEntryId = data.foundInLinksByEntryId,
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
            previousReaderEntryId = previousReaderEntryId,
            previousBoardReaderId = previousBoardReaderId,
            previousCatalogDetailEntryId = catalogDetailBelowTopReaderId,
            previousCatalogDetailTitle =
                lookupCachedCatalogDetailTitle(catalogDetailBelowTopReaderId),
            isSearchOpen = isSearchOpen,
        )
}
