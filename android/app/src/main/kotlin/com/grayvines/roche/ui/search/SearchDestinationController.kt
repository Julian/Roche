package com.grayvines.roche.ui.search

import com.grayvines.roche.data.SearchDomainData
import com.grayvines.roche.data.catalog.CatalogSearchPageResult
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.ui.catalog.CatalogCollectionFeatureModel
import com.grayvines.roche.ui.shell.DestinationUiEnv
import com.grayvines.roche.ui.shell.applyOptimisticFavorites
import com.grayvines.roche.ui.shell.isSearchOpen
import com.grayvines.roche.ui.shell.stateInDestination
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
                env.domainStreams.search
                    .map<SearchDomainData, SearchDomainData?> { it }
                    .onStart { emit(env.domainStreams.latestSearch) }
                    .distinctUntilChanged(),
                env.optimisticFavoritesFlow,
                ::Pair,
            )
            .distinctUntilChanged()

    val state: StateFlow<SearchUiState> =
        combine(
                searchDomainAndOptFlow,
                env.redactedSettingsForUi,
                searchWithOpenFlow,
                catalogBrowseFlow,
                env.inboxFeedsFeature.inFlightOfflineEntryIds,
                ::assembleState,
            )
            .distinctUntilChanged()
            .stateInDestination(env) {
                assembleState(
                    domainAndOpt =
                        env.domainStreams.latestSearch to
                            env.transientState.value.optimisticFavorites,
                    settings = env.currentRedactedSettings(),
                    search =
                        searchFeature.state.value.copy(
                            isSearchOpen = env.navBackStack.value.isSearchOpen
                        ),
                    catalogBrowse = catalogCollectionFeature.catalogBrowseState.value,
                    inFlightOfflineEntryIds = env.inboxFeedsFeature.inFlightOfflineEntryIds.value,
                )
            }

    private fun assembleState(
        domainAndOpt: Pair<SearchDomainData?, Map<String, Boolean>>,
        settings: Settings,
        search: SearchFeatureState,
        catalogBrowse: CatalogSearchPageResult,
        inFlightOfflineEntryIds: Set<String>,
    ): SearchUiState {
        val (domain, optimisticFavorites) = domainAndOpt
        val recentEntries =
            applyOptimisticFavorites(domain?.recentEntries.orEmpty(), optimisticFavorites)
        val normQuery = search.searchQuery.trim().lowercase()
        val deepMatches =
            applyOptimisticFavorites(search.workspaceSearch.entries, optimisticFavorites)
        val mergedBaseEntries = mergeRecentAndDeepEntries(recentEntries, deepMatches)
        val projection =
            buildSearchProjection(
                entries = mergedBaseEntries,
                normalizedQuery = normQuery,
                deepSearchQuery = search.deepSearchQuery,
                workspaceSearch = search.workspaceSearch.copy(entries = deepMatches),
            )
        val entryById = HashMap<String, InboxEntry>(mergedBaseEntries.size)
        domain?.entryById?.forEach { (id, entry) ->
            val opt = optimisticFavorites[id]
            entryById[id] =
                if (opt != null && entry.isFavorite != opt) entry.copy(isFavorite = opt) else entry
        }
        for (entry in mergedBaseEntries) {
            entryById[entry.id] = entry
        }
        return SearchUiState(
            isSearchOpen = search.isSearchOpen,
            searchQuery = search.searchQuery,
            searchResults = projection.results,
            workspaceSearch = projection.workspaceResult,
            catalogBrowseSearch = catalogBrowse,
            catalog = domain?.catalog ?: com.grayvines.roche.data.catalog.CatalogSnapshot(),
            allEntries = recentEntries,
            entryById = entryById,
            readableEntryIds = entryById.keys,
            feeds = domain?.feeds.orEmpty(),
            feedsLoaded = domain?.feedsLoaded == true,
            subscribedFeedIds = domain?.subscribedFeedIds.orEmpty(),
            tags = domain?.tags.orEmpty(),
            audioQueueEntryIds = domain?.audioQueueEntryIds.orEmpty(),
            inFlightOfflineEntryIds = inFlightOfflineEntryIds,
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
