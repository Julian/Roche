package com.grayvines.roche.ui.reader

import com.grayvines.roche.data.ReaderDomainData
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.playback.PodcastPlayerState
import com.grayvines.roche.ui.shell.DestinationUiEnv
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.activeTab
import com.grayvines.roche.ui.shell.applyOptimisticFavorites
import com.grayvines.roche.ui.shell.isSearchOpen
import com.grayvines.roche.ui.shell.selectedFeedId
import com.grayvines.roche.ui.shell.selectedReaderEntryId
import com.grayvines.roche.ui.shell.selectedTag
import com.grayvines.roche.ui.shell.stateInDestination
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
    private val targetEntryIdsFlow =
        combine(
                env.navBackStack.map { it.selectedReaderEntryId }.distinctUntilChanged(),
                playerStateFlow.map { it.currentEntryId }.distinctUntilChanged(),
            ) { readerId, playerId ->
                setOfNotNull(readerId, playerId)
            }
            .distinctUntilChanged()

    private val readerDataWithOptFlow =
        combine(
                env.domainStreams
                    .reader(
                        targetEntryIdsFlow = targetEntryIdsFlow,
                        selectedFeedIdFlow =
                            env.navBackStack.map { it.selectedFeedId }.distinctUntilChanged(),
                    )
                    .onStart { emit(buildFallbackReaderData()) }
                    .distinctUntilChanged(),
                env.optimisticFavoritesFlow,
                ::Pair,
            )
            .distinctUntilChanged()

    val state: StateFlow<ReaderUiState> =
        combine(
                readerDataWithOptFlow,
                env.redactedSettingsForUi,
                readerFeature.state,
                env.navBackStack.map { it.toReaderNavContext() }.distinctUntilChanged(),
                env.inboxFeedsFeature.inFlightOfflineEntryIds,
                ::assembleState,
            )
            .distinctUntilChanged()
            .stateInDestination(env) {
                assembleState(
                    dataAndOpt =
                        buildFallbackReaderData() to env.transientState.value.optimisticFavorites,
                    settings = env.currentRedactedSettings(),
                    reader = readerFeature.state.value,
                    nav = env.navBackStack.value.toReaderNavContext(),
                    inFlightOfflineEntryIds = env.inboxFeedsFeature.inFlightOfflineEntryIds.value,
                )
            }

    private fun buildFallbackReaderData(): ReaderDomainData {
        val targetIds =
            setOfNotNull(
                env.navBackStack.value.selectedReaderEntryId,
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
        dataAndOpt: Pair<ReaderDomainData, Map<String, Boolean>>,
        settings: Settings,
        reader: ReaderFeatureState,
        nav: ReaderNavContext,
        inFlightOfflineEntryIds: Set<String>,
    ): ReaderUiState {
        val (data, optimisticFavorites) = dataAndOpt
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
        val effectiveQueue = applyOptimisticFavorites(data.queueEntries, optimisticFavorites)
        val selectedId = nav.selectedReaderEntryId
        val activeEntry = selectedId?.let { id ->
            val base = effectiveById[id] ?: env.domainStreams.recentEntries.get(id)
            base?.let { entry ->
                val full =
                    reader.readerContent?.takeIf { it.itemId == entry.id }
                        ?: reader.activePlayerNotesContent?.takeIf { it.itemId == entry.id }
                entry.mergeReaderContent(full)
            }
        }
        val entryMapWithActive =
            if (activeEntry != null && activeEntry.id !in effectiveById) {
                effectiveById + (activeEntry.id to activeEntry)
            } else {
                effectiveById
            }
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
            simulcastBundlesByEntryId = data.simulcastBundlesByEntryId,
            settings = settings,
        )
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
