package com.grayvines.roche.ui.search

import com.grayvines.roche.data.ArchiveRevisionStamp
import com.grayvines.roche.data.SLICE_KEY_SEARCH
import com.grayvines.roche.data.SearchDomainData
import com.grayvines.roche.data.catalog.CatalogSearchPageResult
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.ui.catalog.CatalogCollectionFeatureModel
import com.grayvines.roche.ui.shell.DestinationUiEnv
import com.grayvines.roche.ui.shell.OptimisticEntryTriagePatch
import com.grayvines.roche.ui.shell.applyOptimisticEntryOverlays
import com.grayvines.roche.ui.shell.applyOptimisticEntryOverlaysById
import com.grayvines.roche.ui.shell.filterOfflineDownloadProgress
import com.grayvines.roche.ui.shell.isSearchOpen
import com.grayvines.roche.ui.shell.stateInTrackedDestination
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

/**
 * Destination-scoped state holder for Search overlay. Loads on-demand FTS5 workspace search,
 * bounded recent entry preview, and blank catalog browse strictly while Search is subscribed.
 */
internal class SearchDestinationController(
    private val env: DestinationUiEnv,
    private val searchFeature: SearchFeatureModel,
    private val catalogCollectionFeature: CatalogCollectionFeatureModel,
) {
    private val searchWithOpenFlow =
        combine(
                searchFeature.state,
                env.navBackStack.map { it.isSearchOpen }.distinctUntilChanged(),
            ) { searchState, isOpen ->
                searchState.copy(isSearchOpen = isOpen)
            }
            .distinctUntilChanged()

    private val catalogBrowseFlow =
        catalogCollectionFeature
            .observeCatalogBrowseSearch(
                revisionFlow = env.domainStreams.catalogRevisionStamp,
                epWarmupRevisionFlow = env.repository.catalog.epWarmupRevision,
                isSearchOpenFlow = env.navBackStack.map { it.isSearchOpen }.distinctUntilChanged(),
                searchFlow = searchFeature.state,
            )
            .onStart { emit(catalogCollectionFeature.catalogBrowseState.value) }
            .distinctUntilChanged()

    private val searchDomainAndOptFlow =
        combine(
                env.domainStreams.searchStamped
                    .map<
                        Pair<SearchDomainData, ArchiveRevisionStamp>,
                        Pair<SearchDomainData?, ArchiveRevisionStamp>,
                    > {
                        it.first to it.second
                    }
                    .onStart { emit(env.domainStreams.latestSearch to ArchiveRevisionStamp.ZERO) }
                    .distinctUntilChanged(),
                env.optimisticFavoritesFlow,
                env.optimisticArchivesFlow,
                ::Triple,
            )
            .distinctUntilChanged()

    private val baseStateFlow =
        combine(
                searchDomainAndOptFlow,
                env.redactedSettingsForUi,
                searchWithOpenFlow,
                catalogBrowseFlow,
                env.inboxFeedsFeature.inFlightOfflineEntryIds,
            ) { domainAndOpt, settings, search, catalogBrowse, inFlightOffline ->
                assembleState(domainAndOpt, settings, search, catalogBrowse, inFlightOffline) to
                    domainAndOpt.first.second
            }
            .distinctUntilChanged()

    val state: StateFlow<SearchUiState> =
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
                sliceKey = SLICE_KEY_SEARCH,
                snapshotNow = {
                    val base =
                        assembleState(
                            domainAndOpt =
                                Triple(
                                    env.domainStreams.latestSearch to ArchiveRevisionStamp.ZERO,
                                    env.transientState.value.optimisticFavorites,
                                    env.transientState.value.optimisticArchives,
                                ),
                            settings = env.currentRedactedSettings(),
                            search =
                                searchFeature.state.value.copy(
                                    isSearchOpen = env.navBackStack.value.isSearchOpen
                                ),
                            catalogBrowse = catalogCollectionFeature.catalogBrowseState.value,
                            inFlightOffline = env.inboxFeedsFeature.inFlightOfflineEntryIds.value,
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
                    env.domainStreams.recordArchiveSliceCommitted(SLICE_KEY_SEARCH, stamp)
                },
            )

    private fun assembleState(
        domainAndOpt:
            Triple<
                Pair<SearchDomainData?, ArchiveRevisionStamp>,
                Map<String, Boolean>,
                Map<String, OptimisticEntryTriagePatch>,
            >,
        settings: Settings,
        search: SearchFeatureState,
        catalogBrowse: CatalogSearchPageResult,
        inFlightOffline: Set<String>,
    ): SearchUiState {
        val (stampedDomain, optimisticFavorites, optimisticArchives) = domainAndOpt
        val domain = stampedDomain.first
        val recentEntries =
            applyOptimisticEntryOverlays(
                domain?.recentEntries.orEmpty(),
                optimisticFavorites,
                optimisticArchives,
            )
        val normQuery = search.searchQuery.trim().lowercase()
        val deepMatches =
            applyOptimisticEntryOverlays(
                search.workspaceSearch.entries,
                optimisticFavorites,
                optimisticArchives,
            )
        val mergedBaseEntries = mergeRecentAndDeepEntries(recentEntries, deepMatches)
        val projection =
            buildSearchProjection(
                entries = mergedBaseEntries,
                normalizedQuery = normQuery,
                deepSearchQuery = search.deepSearchQuery,
                workspaceSearch = search.workspaceSearch.copy(entries = deepMatches),
            )
        val overlaidDomainById =
            domain?.entryById?.let {
                applyOptimisticEntryOverlaysById(it, optimisticFavorites, optimisticArchives)
            } ?: emptyMap()
        val entryById =
            HashMap<String, InboxEntry>(overlaidDomainById.size + mergedBaseEntries.size)
        entryById.putAll(overlaidDomainById)
        for (entry in mergedBaseEntries) {
            entryById[entry.id] = entry
        }
        return SearchUiState(
            isSearchOpen = search.isSearchOpen,
            searchQuery = search.searchQuery,
            searchResults = projection.results,
            workspaceSearch = projection.workspaceResult,
            catalogBrowseSearch = catalogBrowse,
            catalog = domain?.catalog ?: CatalogSnapshot(),
            allEntries = recentEntries,
            entryById = entryById,
            readableEntryIds = entryById.keys,
            feeds = domain?.feeds.orEmpty(),
            feedsLoaded = domain?.feedsLoaded == true,
            subscribedFeedIds = domain?.subscribedFeedIds.orEmpty(),
            tags = domain?.tags.orEmpty(),
            audioQueueEntryIds = domain?.audioQueueEntryIds.orEmpty(),
            inFlightOfflineEntryIds = inFlightOffline,
            totalLiveEntryCount = domain?.totalLiveEntryCount,
            settings = settings,
        )
    }

    private fun mergeRecentAndDeepEntries(
        recentEntries: List<InboxEntry>,
        deepMatches: List<InboxEntry>,
    ): List<InboxEntry> {
        if (deepMatches.isEmpty()) return recentEntries
        if (recentEntries.isEmpty()) return deepMatches
        val seen = HashSet<String>(recentEntries.size + deepMatches.size)
        val merged = ArrayList<InboxEntry>(recentEntries.size + deepMatches.size)
        for (entry in recentEntries) {
            if (seen.add(entry.id)) merged.add(entry)
        }
        for (entry in deepMatches) {
            if (seen.add(entry.id)) merged.add(entry)
        }
        return merged
    }
}
