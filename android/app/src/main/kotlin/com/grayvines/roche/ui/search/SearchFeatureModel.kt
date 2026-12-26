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
import com.grayvines.roche.data.cleanSearchQuery
import com.grayvines.roche.data.matchesSearchQuery
import com.grayvines.roche.data.matchesSearchScopeFilter
import com.grayvines.roche.data.normalizeForSearchFolded
import com.grayvines.roche.data.resolveSearchableFeedTitle
import com.grayvines.roche.data.searchAndRankFeeds
import com.grayvines.roche.data.sortFeedsForSearchBrowse
import com.grayvines.roche.data.tokenizeSearchQuery
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import java.util.concurrent.atomic.AtomicLong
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
    val shownFeedMatches: List<FeedItem>,
    val feedTotalCount: Int,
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
    private val isFeedsLoaded: () -> Boolean = { false },
    initialState: SearchFeatureState = SearchFeatureState(),
) {
    private val _state = MutableStateFlow(initialState)
    val state: StateFlow<SearchFeatureState> = _state.asStateFlow()

    private var deepSearchJob: Job? = null
    private var catalogSearchLimit: Int = DEFAULT_CATALOG_SEARCH_PAGE_SIZE
    private val mutationGeneration = AtomicLong(0L)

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
        var workspace: WorkspaceSearchResult
        var attempts = 0
        do {
            val startedGen = mutationGeneration.get()
            workspace =
                inbox.searchWorkspace(
                    rawQuery,
                    catalogLimit = catalogLimit,
                    includeFeeds = !isFeedsLoaded(),
                )
            attempts += 1
        } while (mutationGeneration.get() != startedGen && attempts < MAX_SEARCH_MUTATION_RETRIES)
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

    fun patchWorkspaceSearchEntry(
        entryId: String,
        transform: (InboxEntry) -> InboxEntry,
    ) {
        patchWorkspaceSearchEntries(setOf(entryId), transform)
    }

    fun patchWorkspaceSearchEntries(
        entryIds: Set<String>,
        transform: (InboxEntry) -> InboxEntry,
    ) {
        if (entryIds.isEmpty()) return
        mutationGeneration.incrementAndGet()
        _state.update { current ->
            val entries = current.workspaceSearch.entries
            if (entries.none { it.id in entryIds }) {
                current
            } else {
                val updated = entries.map { if (it.id in entryIds) transform(it) else it }
                current.copy(workspaceSearch = current.workspaceSearch.copy(entries = updated))
            }
        }
    }

    fun removeWorkspaceSearchEntry(entryId: String) {
        removeWorkspaceSearchEntries(setOf(entryId))
    }

    fun removeWorkspaceSearchEntries(entryIds: Set<String>) {
        if (entryIds.isEmpty()) return
        mutationGeneration.incrementAndGet()
        _state.update { current ->
            val entries = current.workspaceSearch.entries
            if (entries.none { it.id in entryIds }) {
                current
            } else {
                val updated = entries.filterNot { it.id in entryIds }
                current.copy(workspaceSearch = current.workspaceSearch.copy(entries = updated))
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
        private const val MAX_SEARCH_MUTATION_RETRIES = 2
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

internal const val MAX_ALL_SCOPE_FEED_RESULTS = 5
private const val ENTRY_MATCH_TIER_TITLE_OR_FEED = 0
private const val ENTRY_MATCH_TIER_PARTIAL_TITLE_OR_FEED = 1
private const val ENTRY_MATCH_TIER_BODY_OR_OTHER = 2

internal fun resolveMergedSearchResults(
    entries: List<InboxEntry>,
    normalizedQuery: String,
    deepSearchQuery: String,
    deepSearchResults: List<InboxEntry>,
): List<InboxEntry> {
    if (normalizedQuery.isBlank()) return entries
    val activeDeepResults =
        if (deepSearchQuery == normalizedQuery) deepSearchResults else emptyList()
    val deepById = activeDeepResults.associateBy { it.id }
    val merged = LinkedHashMap<String, InboxEntry>(entries.size + activeDeepResults.size)
    for (entry in entries) {
        mergeEntryWithDeepMatch(entry, deepById[entry.id], normalizedQuery)?.let {
            merged.putIfAbsent(it.id, it)
        }
    }
    for (deepMatch in activeDeepResults) {
        merged.putIfAbsent(deepMatch.id, deepMatch)
    }
    return prioritizeSearchResults(merged.values.toList(), normalizedQuery)
}

private fun mergeEntryWithDeepMatch(
    entry: InboxEntry,
    deepMatch: InboxEntry?,
    normalizedQuery: String,
): InboxEntry? =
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

private fun prioritizeSearchResults(
    results: List<InboxEntry>,
    normalizedQuery: String,
): List<InboxEntry> {
    if (results.size <= 1) return results
    val foldedTokens =
        tokenizeSearchQuery(normalizedQuery).map(::normalizeForSearchFolded).filter {
            it.isNotEmpty()
        }
    if (foldedTokens.isEmpty()) return results
    return results.sortedBy { entry -> entryMatchPriorityTier(entry, foldedTokens) }
}

private fun entryMatchPriorityTier(entry: InboxEntry, foldedTokens: List<String>): Int {
    val foldedTitle = normalizeForSearchFolded(stripInlineMathDelimiters(entry.title))
    val foldedRawTitle = normalizeForSearchFolded(entry.title)
    val searchableFeedTitle = resolveSearchableFeedTitle(entry.feedId, entry.feedTitle)
    val foldedFeed = searchableFeedTitle?.let {
        normalizeForSearchFolded(stripInlineMathDelimiters(it))
    }
    val foldedRawFeed = searchableFeedTitle?.let(::normalizeForSearchFolded)
    var matchedCount = 0
    for (token in foldedTokens) {
        val inTitleOrFeed =
            foldedTitle.contains(token) ||
                foldedRawTitle.contains(token) ||
                foldedFeed?.contains(token) == true ||
                foldedRawFeed?.contains(token) == true
        if (inTitleOrFeed) matchedCount++
    }
    return when {
        matchedCount == foldedTokens.size -> ENTRY_MATCH_TIER_TITLE_OR_FEED
        matchedCount > 0 -> ENTRY_MATCH_TIER_PARTIAL_TITLE_OR_FEED
        else -> ENTRY_MATCH_TIER_BODY_OR_OTHER
    }
}

private data class SearchScopeTotals(
    val feeds: Int,
    val catalog: Int,
    val lists: Int,
    val diary: Int,
)

internal fun buildSearchOverlayComputed(
    searchQuery: String,
    searchResults: List<InboxEntry>,
    workspaceSearch: WorkspaceSearchResult,
    catalogBrowseSearch: CatalogSearchPageResult,
    catalog: CatalogSnapshot,
    scopeFilter: SearchScopeFilter,
    feeds: List<FeedItem> = emptyList(),
    feedsLoaded: Boolean = feeds.isNotEmpty(),
): SearchOverlayComputed {
    val cleanQuery = cleanSearchQuery(searchQuery).trimStart('#').trim()
    val hasQuery = cleanQuery.isNotEmpty()
    val visibleResults = searchResults.filter { matchesSearchScopeFilter(it, scopeFilter) }
    val allFeedMatches =
        resolveSearchFeedMatches(
            searchQuery,
            cleanQuery,
            feeds,
            feedsLoaded,
            workspaceSearch,
            scopeFilter == SearchScopeFilter.FEEDS,
        )
    val catalogResult =
        resolveSearchCatalogResult(cleanQuery, workspaceSearch, catalogBrowseSearch, scopeFilter)
    val allListMatches =
        resolveSearchListMatches(
            searchQuery,
            cleanQuery,
            workspaceSearch,
            catalog,
            scopeFilter == SearchScopeFilter.LISTS,
        )
    val allDiaryMatches =
        resolveSearchDiaryMatches(
            cleanQuery,
            workspaceSearch,
            catalog,
            scopeFilter == SearchScopeFilter.DIARY,
        )
    val diaryCount =
        if (!hasQuery && scopeFilter == SearchScopeFilter.DIARY) {
            maxOf(catalog.totalDiaryCount, allDiaryMatches.size)
        } else {
            allDiaryMatches.size
        }
    val totals =
        SearchScopeTotals(
            allFeedMatches.size,
            catalogResult.totalCount,
            allListMatches.size,
            diaryCount,
        )
    return SearchOverlayComputed(
        visibleResults = visibleResults,
        shownFeedMatches = shownFeedsForScope(allFeedMatches, scopeFilter),
        feedTotalCount = totals.feeds,
        shownCatalogMatches =
            shownForScope(catalogResult.matches, scopeFilter, SearchScopeFilter.CATALOG),
        catalogTotalCount = totals.catalog,
        shownListMatches = shownForScope(allListMatches, scopeFilter, SearchScopeFilter.LISTS),
        listTotalCount = totals.lists,
        shownDiaryMatches = shownForScope(allDiaryMatches, scopeFilter, SearchScopeFilter.DIARY),
        diaryTotalCount = totals.diary,
        scopeCounts = computeSearchScopeCounts(searchResults, totals, hasQuery),
    )
}

private fun shownFeedsForScope(
    allFeedMatches: List<FeedItem>,
    scopeFilter: SearchScopeFilter,
): List<FeedItem> =
    when (scopeFilter) {
        SearchScopeFilter.ALL -> allFeedMatches.take(MAX_ALL_SCOPE_FEED_RESULTS)
        SearchScopeFilter.FEEDS -> allFeedMatches
        else -> emptyList()
    }

private fun <T> shownForScope(
    items: List<T>,
    activeScope: SearchScopeFilter,
    sectionScope: SearchScopeFilter,
): List<T> =
    if (activeScope == SearchScopeFilter.ALL || activeScope == sectionScope) items else emptyList()

private fun resolveSearchFeedMatches(
    searchQuery: String,
    cleanQuery: String,
    feeds: List<FeedItem>,
    feedsLoaded: Boolean,
    workspaceSearch: WorkspaceSearchResult,
    includeWhenBlank: Boolean,
): List<FeedItem> {
    if (cleanQuery.isEmpty()) {
        return if (includeWhenBlank) sortFeedsForSearchBrowse(feeds) else emptyList()
    }
    val sourceFeeds = if (feedsLoaded) feeds else workspaceSearch.matchedFeeds
    return searchAndRankFeeds(sourceFeeds, searchQuery)
}

private fun resolveSearchCatalogResult(
    cleanQuery: String,
    workspaceSearch: WorkspaceSearchResult,
    catalogBrowseSearch: CatalogSearchPageResult,
    scopeFilter: SearchScopeFilter,
): CatalogSearchPageResult {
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
    cleanQuery: String,
    workspaceSearch: WorkspaceSearchResult,
    catalog: CatalogSnapshot,
    includeWhenBlank: Boolean,
): List<CatalogListSummary> {
    val allCollections = catalog.lists + catalog.wantQueues
    val seen = HashSet<String>()
    val deduped = allCollections.filter { seen.add(it.collectionId) }
    if (cleanQuery.isEmpty()) {
        return if (includeWhenBlank) deduped else emptyList()
    }
    val foldedTokens =
        tokenizeSearchQuery(searchQuery).map(::normalizeForSearchFolded).filter { it.isNotEmpty() }
    if (foldedTokens.isEmpty()) return emptyList()
    val ftsIds = workspaceSearch.matchedCollectionIds.toHashSet()
    return deduped.filter { col ->
        col.collectionId in ftsIds || matchesCollectionTokens(col, foldedTokens)
    }
}

private fun matchesCollectionTokens(
    col: CatalogListSummary,
    foldedTokens: List<String>,
): Boolean {
    val foldedTitle = normalizeForSearchFolded(stripInlineMathDelimiters(col.title))
    val foldedRawTitle = normalizeForSearchFolded(col.title)
    val foldedSlug = normalizeForSearchFolded(col.slug)
    return foldedTokens.all { tok ->
        foldedTitle.contains(tok) || foldedRawTitle.contains(tok) || foldedSlug.contains(tok)
    }
}

private fun resolveSearchDiaryMatches(
    cleanQuery: String,
    workspaceSearch: WorkspaceSearchResult,
    catalog: CatalogSnapshot,
    includeWhenBlank: Boolean,
): List<DiaryEntryItem> {
    if (cleanQuery.isEmpty()) {
        return if (includeWhenBlank) catalog.recentDiaryEntries else emptyList()
    }
    return workspaceSearch.matchedDiaryLogs
}

private fun computeSearchScopeCounts(
    searchResults: List<InboxEntry>,
    totals: SearchScopeTotals,
    hasQuery: Boolean,
): Map<SearchScopeFilter, Int> {
    if (!hasQuery) {
        return buildMap {
            if (totals.feeds > 0) put(SearchScopeFilter.FEEDS, totals.feeds)
            if (totals.catalog > 0) put(SearchScopeFilter.CATALOG, totals.catalog)
            if (totals.lists > 0) put(SearchScopeFilter.LISTS, totals.lists)
            if (totals.diary > 0) put(SearchScopeFilter.DIARY, totals.diary)
        }
    }
    return SearchScopeFilter.entries
        .associateWith { scope -> countForSearchScope(scope, searchResults, totals) }
        .filterValues { it > 0 }
}

private fun countForSearchScope(
    scope: SearchScopeFilter,
    searchResults: List<InboxEntry>,
    totals: SearchScopeTotals,
): Int =
    when (scope) {
        SearchScopeFilter.FEEDS -> totals.feeds
        SearchScopeFilter.CATALOG -> totals.catalog
        SearchScopeFilter.LISTS -> totals.lists
        SearchScopeFilter.DIARY -> totals.diary
        SearchScopeFilter.ALL ->
            searchResults.size + totals.feeds + totals.catalog + totals.lists + totals.diary
        else -> searchResults.count { matchesSearchScopeFilter(it, scope) }
    }
