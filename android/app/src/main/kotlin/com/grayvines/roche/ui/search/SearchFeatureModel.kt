package com.grayvines.roche.ui.search

import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.InboxRepository
import com.grayvines.roche.data.SearchScopeFilter
import com.grayvines.roche.data.WorkspaceSearchResult
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CatalogSearchEntryMatch
import com.grayvines.roche.data.catalog.CatalogSearchPageResult
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.matchesSearchQuery
import com.grayvines.roche.data.matchesSearchScopeFilter
import com.grayvines.roche.model.InboxEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class SearchFeatureState(
    val isSearchOpen: Boolean = false,
    val searchQuery: String = "",
    val deepSearchQuery: String = "",
    val workspaceSearch: WorkspaceSearchResult = WorkspaceSearchResult(),
)

internal data class SearchProjection(
    val results: List<InboxEntry> = emptyList(),
    val workspaceResult: WorkspaceSearchResult = WorkspaceSearchResult(),
)

internal data class SearchOverlayComputed(
    val visibleResults: List<InboxEntry>,
    val shownCatalogMatches: List<CatalogSearchEntryMatch>,
    val catalogTotalCount: Int,
    val shownListMatches: List<CatalogListSummary>,
    val listTotalCount: Int,
    val shownDiaryMatches: List<DiaryEntryItem>,
    val diaryTotalCount: Int,
    val scopeCounts: Map<SearchScopeFilter, Int>,
)

internal class SearchFeatureModel(
    private val scope: CoroutineScope,
    private val inbox: InboxRepository,
    private val catalog: CatalogStore,
    initialState: SearchFeatureState = SearchFeatureState(),
) {
    private val _state = MutableStateFlow(initialState)
    val state: StateFlow<SearchFeatureState> = _state.asStateFlow()

    private var deepSearchJob: Job? = null
    private var catalogSearchLimit: Int = DEFAULT_CATALOG_SEARCH_PAGE_SIZE

    fun openSearch() {
        _state.update { it.copy(isSearchOpen = true) }
    }

    fun closeSearch() {
        cancelSearch()
        _state.update {
            if (!it.isSearchOpen && it.searchQuery.isEmpty() && it.deepSearchQuery.isEmpty()) {
                it
            } else {
                SearchFeatureState()
            }
        }
    }

    fun updateSearchQuery(rawQuery: String) {
        val clean = rawQuery.trim()
        _state.update { current ->
            current.copy(
                searchQuery = rawQuery,
                deepSearchQuery = if (clean.isEmpty()) "" else current.deepSearchQuery,
                workspaceSearch =
                    if (clean.isEmpty()) WorkspaceSearchResult() else current.workspaceSearch,
            )
        }
        scheduleWorkspaceSearch(rawQuery)
    }

    fun scheduleWorkspaceSearch(rawQuery: String) {
        deepSearchJob?.cancel()
        catalogSearchLimit = DEFAULT_CATALOG_SEARCH_PAGE_SIZE
        val normalized = rawQuery.trim().lowercase()
        if (normalized.isBlank()) {
            deepSearchJob = null
            return
        }
        deepSearchJob = scope.launch {
            delay(DEEP_SEARCH_DEBOUNCE_MS)
            executeSearch(rawQuery, normalized, catalogSearchLimit)
        }
    }

    fun loadMoreCatalogSearch() {
        val rawQuery = _state.value.searchQuery
        val normalized = rawQuery.trim().lowercase()
        if (normalized.isBlank()) return
        catalogSearchLimit += DEFAULT_CATALOG_SEARCH_PAGE_SIZE
        val targetLimit = catalogSearchLimit
        deepSearchJob?.cancel()
        deepSearchJob = scope.launch {
            val catalogPage =
                catalog.searchCatalogEntries(
                    rawQuery = rawQuery,
                    includeWhenBlank = false,
                    limit = targetLimit,
                )
            _state.update { current ->
                if (current.searchQuery.trim().lowercase() == normalized) {
                    current.copy(
                        deepSearchQuery = normalized,
                        workspaceSearch =
                            current.workspaceSearch.copy(
                                matchedCatalogEntries = catalogPage.matches,
                                catalogTotalCount = catalogPage.totalCount,
                            ),
                    )
                } else {
                    current
                }
            }
        }
    }

    private suspend fun executeSearch(rawQuery: String, normalized: String, catalogLimit: Int) {
        val workspace = inbox.searchWorkspace(rawQuery, catalogLimit = catalogLimit)
        _state.update { current ->
            if (current.searchQuery.trim().lowercase() == normalized) {
                current.copy(
                    deepSearchQuery = normalized,
                    workspaceSearch = workspace,
                )
            } else {
                current
            }
        }
    }

    fun cancelSearch() {
        deepSearchJob?.cancel()
        deepSearchJob = null
        catalogSearchLimit = DEFAULT_CATALOG_SEARCH_PAGE_SIZE
    }

    suspend fun awaitSearchForTest() {
        deepSearchJob?.join()
    }

    companion object {
        private const val DEEP_SEARCH_DEBOUNCE_MS = 140L
        private const val DEFAULT_CATALOG_SEARCH_PAGE_SIZE = 24
    }
}

internal fun buildSearchProjection(
    entries: List<InboxEntry>,
    normalizedQuery: String,
    deepSearchQuery: String,
    workspaceSearch: WorkspaceSearchResult,
): SearchProjection {
    val merged =
        resolveMergedSearchResults(
            entries = entries,
            normalizedQuery = normalizedQuery,
            deepSearchQuery = deepSearchQuery,
            deepSearchResults = workspaceSearch.entries,
        )
    val activeWorkspace =
        if (normalizedQuery.isNotBlank() && deepSearchQuery == normalizedQuery) {
            workspaceSearch
        } else {
            WorkspaceSearchResult()
        }
    return SearchProjection(results = merged, workspaceResult = activeWorkspace)
}

internal fun resolveMergedSearchResults(
    entries: List<InboxEntry>,
    normalizedQuery: String,
    deepSearchQuery: String,
    deepSearchResults: List<InboxEntry>,
): List<InboxEntry> {
    if (normalizedQuery.isBlank()) return entries
    val deepById =
        if (deepSearchQuery == normalizedQuery && deepSearchResults.isNotEmpty()) {
            deepSearchResults.associateBy { it.id }
        } else {
            emptyMap()
        }
    if (deepById.isEmpty()) {
        return entries.filter { entry -> matchesSearchQuery(entry, normalizedQuery) }
    }
    return entries.mapNotNull { entry ->
        val deepMatch = deepById[entry.id]
        when {
            deepMatch != null ->
                entry.copy(
                    summary = deepMatch.summary ?: entry.summary,
                    contentText = deepMatch.contentText ?: entry.contentText,
                    contentHtml = deepMatch.contentHtml ?: entry.contentHtml,
                )
            matchesSearchQuery(entry, normalizedQuery) -> entry
            else -> null
        }
    }
}

internal fun buildSearchOverlayComputed(
    searchQuery: String,
    searchResults: List<InboxEntry>,
    workspaceSearch: WorkspaceSearchResult,
    catalogBrowseSearch: CatalogSearchPageResult,
    catalog: CatalogSnapshot,
    scopeFilter: SearchScopeFilter,
): SearchOverlayComputed {
    val visibleResults = searchResults.filter { matchesSearchScopeFilter(it, scopeFilter) }
    val catalogResult =
        resolveSearchCatalogResult(searchQuery, workspaceSearch, catalogBrowseSearch, scopeFilter)
    val allListMatches =
        resolveSearchListMatches(
            searchQuery = searchQuery,
            workspaceSearch = workspaceSearch,
            catalog = catalog,
            includeWhenBlank = scopeFilter == SearchScopeFilter.LISTS,
        )
    val allDiaryMatches =
        resolveSearchDiaryMatches(
            searchQuery = searchQuery,
            workspaceSearch = workspaceSearch,
            catalog = catalog,
            includeWhenBlank = scopeFilter == SearchScopeFilter.DIARY,
        )
    val effectiveDiaryTotalCount =
        if (searchQuery.isBlank() && scopeFilter == SearchScopeFilter.DIARY) {
            maxOf(catalog.totalDiaryCount, allDiaryMatches.size)
        } else {
            allDiaryMatches.size
        }
    return SearchOverlayComputed(
        visibleResults = visibleResults,
        shownCatalogMatches =
            shownForScope(catalogResult.matches, scopeFilter, SearchScopeFilter.CATALOG),
        catalogTotalCount = catalogResult.totalCount,
        shownListMatches = shownForScope(allListMatches, scopeFilter, SearchScopeFilter.LISTS),
        listTotalCount = allListMatches.size,
        shownDiaryMatches = shownForScope(allDiaryMatches, scopeFilter, SearchScopeFilter.DIARY),
        diaryTotalCount = effectiveDiaryTotalCount,
        scopeCounts =
            computeSearchScopeCounts(
                searchResults = searchResults,
                catalogTotalCount = catalogResult.totalCount,
                listTotalCount = allListMatches.size,
                diaryTotalCount = effectiveDiaryTotalCount,
                hasQuery = searchQuery.isNotBlank(),
            ),
    )
}

private fun <T> shownForScope(
    items: List<T>,
    activeScope: SearchScopeFilter,
    sectionScope: SearchScopeFilter,
): List<T> =
    if (activeScope == SearchScopeFilter.ALL || activeScope == sectionScope) items else emptyList()

private fun resolveSearchCatalogResult(
    searchQuery: String,
    workspaceSearch: WorkspaceSearchResult,
    catalogBrowseSearch: CatalogSearchPageResult,
    scopeFilter: SearchScopeFilter,
): CatalogSearchPageResult {
    val cleanQuery = searchQuery.trim().trimStart('#').trim()
    if (cleanQuery.isEmpty()) {
        return if (scopeFilter == SearchScopeFilter.CATALOG) {
            catalogBrowseSearch
        } else {
            CatalogSearchPageResult()
        }
    }
    return CatalogSearchPageResult(
        matches = workspaceSearch.matchedCatalogEntries,
        totalCount = workspaceSearch.catalogTotalCount,
        hasMore = workspaceSearch.matchedCatalogEntries.size < workspaceSearch.catalogTotalCount,
    )
}

private fun resolveSearchListMatches(
    searchQuery: String,
    workspaceSearch: WorkspaceSearchResult,
    catalog: CatalogSnapshot,
    includeWhenBlank: Boolean,
): List<CatalogListSummary> {
    val cleanQuery = searchQuery.trim().trimStart('#').trim()
    val allCollections = catalog.lists + catalog.wantQueues
    val seen = HashSet<String>()
    val deduped = allCollections.filter { seen.add(it.collectionId) }
    if (cleanQuery.isEmpty()) {
        return if (includeWhenBlank) deduped else emptyList()
    }
    val ftsIds = workspaceSearch.matchedCollectionIds.toHashSet()
    return deduped.filter { col ->
        col.collectionId in ftsIds ||
            stripInlineMathDelimiters(col.title).contains(cleanQuery, ignoreCase = true) ||
            col.slug.contains(cleanQuery, ignoreCase = true)
    }
}

private fun resolveSearchDiaryMatches(
    searchQuery: String,
    workspaceSearch: WorkspaceSearchResult,
    catalog: CatalogSnapshot,
    includeWhenBlank: Boolean,
): List<DiaryEntryItem> {
    val cleanQuery = searchQuery.trim().trimStart('#').trim()
    if (cleanQuery.isEmpty()) {
        return if (includeWhenBlank) catalog.recentDiaryEntries else emptyList()
    }
    return workspaceSearch.matchedDiaryLogs
}

private fun computeSearchScopeCounts(
    searchResults: List<InboxEntry>,
    catalogTotalCount: Int,
    listTotalCount: Int,
    diaryTotalCount: Int,
    hasQuery: Boolean,
): Map<SearchScopeFilter, Int> {
    if (!hasQuery) {
        return buildMap {
            if (catalogTotalCount > 0) put(SearchScopeFilter.CATALOG, catalogTotalCount)
            if (listTotalCount > 0) put(SearchScopeFilter.LISTS, listTotalCount)
            if (diaryTotalCount > 0) put(SearchScopeFilter.DIARY, diaryTotalCount)
        }
    }
    return SearchScopeFilter.entries
        .associateWith { scope ->
            countForSearchScope(
                scope = scope,
                searchResults = searchResults,
                catalogTotalCount = catalogTotalCount,
                listTotalCount = listTotalCount,
                diaryTotalCount = diaryTotalCount,
            )
        }
        .filterValues { it > 0 }
}

private fun countForSearchScope(
    scope: SearchScopeFilter,
    searchResults: List<InboxEntry>,
    catalogTotalCount: Int,
    listTotalCount: Int,
    diaryTotalCount: Int,
): Int =
    when (scope) {
        SearchScopeFilter.CATALOG -> catalogTotalCount
        SearchScopeFilter.LISTS -> listTotalCount
        SearchScopeFilter.DIARY -> diaryTotalCount
        SearchScopeFilter.ALL ->
            searchResults.size + catalogTotalCount + listTotalCount + diaryTotalCount
        else -> searchResults.count { matchesSearchScopeFilter(it, scope) }
    }
