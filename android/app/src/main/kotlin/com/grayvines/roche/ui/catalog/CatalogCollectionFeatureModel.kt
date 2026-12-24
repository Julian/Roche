package com.grayvines.roche.ui.catalog

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.catalog.CatalogCollectionPageResult
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CatalogSearchPageResult
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.DEFAULT_COLLECTION_PAGE_SIZE
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.ListStatusFilter
import com.grayvines.roche.model.computeArtworkCoverage
import com.grayvines.roche.ui.queue.resolveActiveWantQueue
import com.grayvines.roche.ui.search.SearchFeatureState
import com.grayvines.roche.ui.shell.MainAction
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

data class CatalogCollectionUiState(
    val collectionId: String? = null,
    val entries: List<RankedCatalogEntry> = emptyList(),
    val totalCount: Int = 0,
    val allTotalCount: Int = totalCount,
    val filteredTotalCount: Int = totalCount,
    val selectedStatus: ListStatusFilter = ListStatusFilter.ALL,
    val defaultStatus: ListStatusFilter = ListStatusFilter.ALL,
    val tierCounts: Map<Char, Int> = emptyMap(),
    val kindCounts: List<Pair<EntryKind, Int>> = emptyList(),
    val selectedTier: Char? = null,
    val selectedKind: EntryKind? = null,
    val selectedKinds: Set<EntryKind> = emptySet(),
    val selectedFilterKey: String? = null,
    val requestedFilterKey: String? = selectedFilterKey,
    val hasMore: Boolean = false,
    val isLoadingMore: Boolean = false,
    val isLoaded: Boolean = false,
    val baselineArtworkCoverage: Float? = null,
)

private const val DEFAULT_STARRED_FILTER_KEY = "all"

private data class StarredFilterQuery(
    val filterKey: String = DEFAULT_STARRED_FILTER_KEY,
    val kindFilters: Set<EntryKind> = emptySet(),
)

private data class ActiveCollectionQueryParams(
    val collectionId: String? = null,
    val statusFilter: ListStatusFilter? = null,
    val tierFilter: Char? = null,
    val kindFilter: EntryKind? = null,
    val pageLimit: Int = DEFAULT_COLLECTION_PAGE_SIZE,
    val loadMoreNonce: Int = 0,
)

private data class ActiveCollectionCacheKey(
    val revisionStamp: String,
    val collectionId: String,
    val statusFilter: ListStatusFilter?,
    val tierFilter: Char?,
    val kindFilter: EntryKind?,
)

private data class StarredQueryParams(
    val filterKey: String = DEFAULT_STARRED_FILTER_KEY,
    val kindFilters: Set<EntryKind> = emptySet(),
    val pageLimit: Int = DEFAULT_COLLECTION_PAGE_SIZE,
    val loadMoreNonce: Int = 0,
)

private data class StarredCacheKey(
    val revisionStamp: String,
    val filterKey: String,
    val kindFilters: Set<EntryKind>,
)

private data class BrowseCatalogQueryKey(
    val revisionStamp: String,
    val epWarmupRevision: Long,
    val active: Boolean,
    val limit: Int,
)

internal class CatalogCollectionFeatureModel(
    private val catalog: CatalogStore,
    private val computationDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val activeStatusOverride = MutableStateFlow<Pair<String, ListStatusFilter?>?>(null)
    private val activeTierOverride = MutableStateFlow<Pair<String, Char?>?>(null)
    private val activeKindOverride = MutableStateFlow<Pair<String, EntryKind?>?>(null)
    private val activeLimitOverride = MutableStateFlow<Triple<String, Int, Int>?>(null)
    private val starredFilterOverride = MutableStateFlow(StarredFilterQuery())
    private val starredLimitOverride = MutableStateFlow(DEFAULT_COLLECTION_PAGE_SIZE to 0)
    private val browseCatalogLimit = MutableStateFlow(DEFAULT_BROWSE_CATALOG_LIMIT)

    private var lastActiveCacheKey: ActiveCollectionCacheKey? = null
    private var lastStarredCacheKey: StarredCacheKey? = null
    private val activeBaselineCoverageByScope = HashMap<Pair<String, EntryKind?>, Float>()
    private val starredBaselineCoverageByFilterKey = HashMap<String, Float>()

    private val _activeCollectionState = MutableStateFlow(CatalogCollectionUiState())
    val activeCollectionState: StateFlow<CatalogCollectionUiState> =
        _activeCollectionState.asStateFlow()

    private val _starredCollectionState = MutableStateFlow(CatalogCollectionUiState())
    val starredCollectionState: StateFlow<CatalogCollectionUiState> =
        _starredCollectionState.asStateFlow()

    private val _activeWantQueueState = MutableStateFlow(CatalogCollectionUiState())
    val activeWantQueueState: StateFlow<CatalogCollectionUiState> =
        _activeWantQueueState.asStateFlow()

    private val _catalogBrowseState = MutableStateFlow(CatalogSearchPageResult())
    val catalogBrowseState: StateFlow<CatalogSearchPageResult> = _catalogBrowseState.asStateFlow()

    /**
     * Cold flow loading the selected Lists collection ONLY while Lists destination is subscribed.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeActiveCollection(
        revisionFlow: Flow<String>,
        selectedCollectionIdFlow: Flow<String?>,
    ): Flow<CatalogCollectionUiState> {
        val paramsFlow =
            combine(
                    selectedCollectionIdFlow.distinctUntilChanged(),
                    activeStatusOverride,
                    activeTierOverride,
                    activeKindOverride,
                    activeLimitOverride,
                    ::buildActiveCollectionParams,
                )
                .distinctUntilChanged()
        return paramsFlow
            .flatMapLatest { params ->
                if (params.collectionId == null) {
                    clearActiveCollectionState()
                    flowOf(_activeCollectionState.value)
                } else {
                    revisionFlow.conflate().map { rev ->
                        refreshActiveCollection(rev, params)
                        _activeCollectionState.value
                    }
                }
            }
            .flowOn(computationDispatcher)
    }

    /** Cold flow loading Starred catalog page ONLY while Starred destination is subscribed. */
    fun observeStarredCollection(revisionFlow: Flow<String>): Flow<CatalogCollectionUiState> {
        val paramsFlow =
            combine(starredFilterOverride, starredLimitOverride) { filter, (limit, nonce) ->
                    StarredQueryParams(
                        filterKey = filter.filterKey,
                        kindFilters = filter.kindFilters,
                        pageLimit = limit,
                        loadMoreNonce = nonce,
                    )
                }
                .distinctUntilChanged()
        return combine(revisionFlow, paramsFlow) { rev, params -> rev to params }
            .distinctUntilChanged()
            .conflate()
            .map { (rev, params) ->
                refreshStarredCollection(rev, params)
                _starredCollectionState.value
            }
            .flowOn(computationDispatcher)
    }

    /** Cold flow loading the active Want queue page ONLY while Queue destination is subscribed. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeActiveWantQueue(
        revisionFlow: Flow<String>,
        wantQueuesFlow: Flow<List<CatalogListSummary>>,
        selectedWantCollectionIdFlow: Flow<String?>,
    ): Flow<CatalogCollectionUiState> {
        val targetColIdFlow =
            combine(
                    wantQueuesFlow.distinctUntilChanged(),
                    selectedWantCollectionIdFlow.distinctUntilChanged(),
                ) { queues, selectedId ->
                    resolveActiveWantQueue(queues, selectedId)?.collectionId
                }
                .distinctUntilChanged()
        return targetColIdFlow
            .flatMapLatest { targetColId ->
                if (targetColId == null) {
                    flowOf(_activeWantQueueState.value)
                } else {
                    revisionFlow.conflate().map {
                        refreshStaticCollection(targetColId, _activeWantQueueState)
                        _activeWantQueueState.value
                    }
                }
            }
            .flowOn(computationDispatcher)
    }

    /** Cold flow loading blank catalog browse ONLY while Search is open with blank query. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeCatalogBrowseSearch(
        revisionFlow: Flow<String>,
        epWarmupRevisionFlow: Flow<Long>,
        isSearchOpenFlow: Flow<Boolean>,
        searchFlow: Flow<SearchFeatureState>,
    ): Flow<CatalogSearchPageResult> {
        val activeFlow =
            combine(
                    isSearchOpenFlow.distinctUntilChanged(),
                    searchFlow.map { it.searchQuery.isBlank() }.distinctUntilChanged(),
                ) { isOpen, isBlank ->
                    isOpen && isBlank
                }
                .distinctUntilChanged()
        return activeFlow
            .flatMapLatest { active ->
                if (!active) {
                    flowOf(_catalogBrowseState.value)
                } else {
                    combine(revisionFlow, epWarmupRevisionFlow, browseCatalogLimit) { rev, ep, lim
                            ->
                            BrowseCatalogQueryKey(rev, ep, active = true, limit = lim)
                        }
                        .distinctUntilChanged()
                        .conflate()
                        .map { key ->
                            refreshCatalogBrowse(key)
                            _catalogBrowseState.value
                        }
                }
            }
            .flowOn(computationDispatcher)
    }

    fun setCollectionStatusFilter(collectionId: String?, status: ListStatusFilter?) {
        val colId = collectionId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val current = _activeCollectionState.value
        activeStatusOverride.value = colId to status
        if (
            current.collectionId == colId &&
                current.defaultStatus == ListStatusFilter.ENGAGED &&
                status?.includeNew == true
        ) {
            activeTierOverride.value = colId to null
        }
        activeLimitOverride.value = Triple(colId, DEFAULT_COLLECTION_PAGE_SIZE, 0)
    }

    fun setCollectionTierFilter(collectionId: String?, tier: Char?) {
        val colId = collectionId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val current = _activeCollectionState.value
        activeTierOverride.value = colId to tier
        val includesNewOnEngaged =
            current.collectionId == colId &&
                current.defaultStatus == ListStatusFilter.ENGAGED &&
                current.selectedStatus.includeNew
        if (tier != null && includesNewOnEngaged) {
            val narrowed = current.selectedStatus.engagedPoolFilter()
            activeStatusOverride.value =
                colId to narrowed.takeUnless { it == current.defaultStatus }
        }
        activeLimitOverride.value = Triple(colId, DEFAULT_COLLECTION_PAGE_SIZE, 0)
    }

    fun setCollectionKindFilter(collectionId: String?, kind: EntryKind?) {
        val colId = collectionId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        activeKindOverride.value = colId to kind
        activeLimitOverride.value = Triple(colId, DEFAULT_COLLECTION_PAGE_SIZE, 0)
    }

    fun loadMoreActiveCollection() {
        val current = _activeCollectionState.value
        val colId = current.collectionId ?: return
        if (!current.hasMore || current.isLoadingMore) return
        _activeCollectionState.update { it.copy(isLoadingMore = true) }
        val nextLimit = current.entries.size + DEFAULT_COLLECTION_PAGE_SIZE
        val nextNonce = (activeLimitOverride.value?.third ?: 0) + 1
        activeLimitOverride.value = Triple(colId, nextLimit, nextNonce)
    }

    fun setStarredKindFilter(
        kind: EntryKind?,
        filterKey: String? = null,
        kinds: Set<EntryKind> = emptySet(),
    ) {
        val effectiveKinds = kinds.ifEmpty { kind?.let(::setOf) ?: emptySet() }
        val effectiveKey =
            filterKey ?: kind?.let { "kind_${it.wireValue}" } ?: DEFAULT_STARRED_FILTER_KEY
        val next = StarredFilterQuery(filterKey = effectiveKey, kindFilters = effectiveKinds)
        if (starredFilterOverride.value == next) return
        _starredCollectionState.update { it.copy(requestedFilterKey = effectiveKey) }
        starredFilterOverride.value = next
        starredLimitOverride.value = DEFAULT_COLLECTION_PAGE_SIZE to 0
    }

    fun loadMoreStarredCollection() {
        val current = _starredCollectionState.value
        if (!current.hasMore || current.isLoadingMore) return
        _starredCollectionState.update { it.copy(isLoadingMore = true) }
        val nextLimit = current.entries.size + DEFAULT_COLLECTION_PAGE_SIZE
        val nextNonce = starredLimitOverride.value.second + 1
        starredLimitOverride.value = nextLimit to nextNonce
    }

    fun loadMoreBrowseCatalog() {
        val current = _catalogBrowseState.value
        if (!current.hasMore) return
        browseCatalogLimit.update { it + DEFAULT_BROWSE_CATALOG_LIMIT }
    }

    fun resetBrowseCatalogLimit() {
        browseCatalogLimit.value = DEFAULT_BROWSE_CATALOG_LIMIT
    }

    fun handleUiAction(action: MainAction.Ui): Boolean {
        when (action) {
            is MainAction.SetCatalogCollectionStatusFilter ->
                setCollectionStatusFilter(action.collectionId, action.status)
            is MainAction.SetCatalogCollectionTierFilter ->
                setCollectionTierFilter(action.collectionId, action.tier)
            is MainAction.SetCatalogCollectionKindFilter ->
                setCollectionKindFilter(action.collectionId, action.kind)
            MainAction.LoadMoreCatalogCollection -> loadMoreActiveCollection()
            is MainAction.SetStarredKindFilter ->
                setStarredKindFilter(action.kind, action.filterKey, action.kinds)
            MainAction.LoadMoreStarredCollection -> loadMoreStarredCollection()
            else -> return false
        }
        return true
    }

    private fun buildActiveCollectionParams(
        colId: String?,
        statusOverride: Pair<String, ListStatusFilter?>?,
        tierOverride: Pair<String, Char?>?,
        kindOverride: Pair<String, EntryKind?>?,
        limitOverride: Triple<String, Int, Int>?,
    ): ActiveCollectionQueryParams {
        val sameStatus = colId != null && statusOverride?.first == colId
        val sameTier = colId != null && tierOverride?.first == colId
        val sameKind = colId != null && kindOverride?.first == colId
        val sameLimit = colId != null && limitOverride?.first == colId
        return ActiveCollectionQueryParams(
            collectionId = colId,
            statusFilter = if (sameStatus) statusOverride.second else null,
            tierFilter = if (sameTier) tierOverride.second else null,
            kindFilter = if (sameKind) kindOverride.second else null,
            pageLimit = if (sameLimit) limitOverride.second else DEFAULT_COLLECTION_PAGE_SIZE,
            loadMoreNonce = if (sameLimit) limitOverride.third else 0,
        )
    }

    private suspend fun refreshStarredCollection(
        revisionStamp: String,
        params: StarredQueryParams,
    ) {
        val cacheKey = StarredCacheKey(revisionStamp, params.filterKey, params.kindFilters)
        val prev = _starredCollectionState.value
        val sameCache =
            prev.isLoaded &&
                lastStarredCacheKey == cacheKey &&
                prev.collectionId == STARRED_COLLECTION_ID
        if (sameCache && (params.pageLimit <= prev.entries.size || !prev.hasMore)) {
            if (prev.isLoadingMore) {
                _starredCollectionState.update { it.copy(isLoadingMore = false) }
            }
            return
        }
        val canAppend = sameCache && params.pageLimit > prev.entries.size
        val offset = if (canAppend) prev.entries.size else 0
        val limit = if (canAppend) params.pageLimit - prev.entries.size else params.pageLimit
        val loaded = runSuspendCatching {
            catalog.loadCollectionPage(
                collectionIdOrSlug = STARRED_COLLECTION_ID,
                kindFilters = params.kindFilters,
                limit = limit,
                offset = offset,
            )
        }
            .getOrNull()
        if (loaded == null) {
            _starredCollectionState.update { it.copy(isLoadingMore = false) }
            return
        }
        applyStarredPageResult(cacheKey, params, prev, canAppend, loaded)
    }

    private fun applyStarredPageResult(
        cacheKey: StarredCacheKey,
        params: StarredQueryParams,
        prev: CatalogCollectionUiState,
        canAppend: Boolean,
        loaded: com.grayvines.roche.data.catalog.CatalogCollectionPageResult,
    ) {
        val vanishedDynamicKind =
            params.filterKey.startsWith("kind_") &&
                loaded.filteredTotalCount == 0 &&
                loaded.kindCounts.none { "kind_${it.first.wireValue}" == params.filterKey }
        val mergedEntries =
            if (canAppend && loaded.collectionId == prev.collectionId) {
                mergeUniqueRankedEntries(prev.entries, loaded.entries)
            } else {
                loaded.entries
            }
        val baselineCoverage =
            resolveNextStarredBaselineCoverage(
                filterKey = params.filterKey,
                prev = prev,
                canAppend = canAppend,
                mergedEntries = mergedEntries,
            )
        lastStarredCacheKey = cacheKey
        _starredCollectionState.value =
            CatalogCollectionUiState(
                collectionId = loaded.collectionId,
                entries = mergedEntries,
                totalCount = loaded.totalCount,
                filteredTotalCount = loaded.filteredTotalCount,
                tierCounts = loaded.tierCounts,
                kindCounts = loaded.kindCounts,
                selectedKind = params.kindFilters.singleOrNull(),
                selectedKinds = params.kindFilters,
                selectedFilterKey = params.filterKey,
                requestedFilterKey = starredFilterOverride.value.filterKey,
                hasMore = loaded.hasMore,
                isLoadingMore = false,
                isLoaded = true,
                baselineArtworkCoverage = baselineCoverage,
            )
        if (vanishedDynamicKind && starredFilterOverride.value.filterKey == params.filterKey) {
            setStarredKindFilter(kind = null, filterKey = DEFAULT_STARRED_FILTER_KEY)
        }
    }

    private fun resolveNextStarredBaselineCoverage(
        filterKey: String,
        prev: CatalogCollectionUiState,
        canAppend: Boolean,
        mergedEntries: List<RankedCatalogEntry>,
    ): Float? =
        resolveNextStarredBaselineCoverageCore(
            filterKey = filterKey,
            prev = prev,
            canAppend = canAppend,
            mergedEntries = mergedEntries,
            cachedByFilterKey = starredBaselineCoverageByFilterKey,
        )

    private suspend fun refreshStaticCollection(
        collectionIdOrSlug: String,
        targetFlow: MutableStateFlow<CatalogCollectionUiState>,
    ) {
        val result = runSuspendCatching {
            catalog.loadCollectionPage(
                collectionIdOrSlug = collectionIdOrSlug,
                limit = WANT_QUEUE_FULL_LIMIT,
                offset = 0,
            )
        }
        val loaded = result.getOrNull() ?: return
        val baselineCoverage =
            if (loaded.entries.isNotEmpty()) {
                computeArtworkCoverage(loaded.entries.map { it.entry.thumbnailUrl })
            } else {
                null
            }
        targetFlow.value =
            CatalogCollectionUiState(
                collectionId = loaded.collectionId,
                entries = loaded.entries,
                totalCount = loaded.totalCount,
                filteredTotalCount = loaded.filteredTotalCount,
                tierCounts = loaded.tierCounts,
                kindCounts = loaded.kindCounts,
                hasMore = loaded.hasMore,
                isLoaded = true,
                baselineArtworkCoverage = baselineCoverage,
            )
    }

    private suspend fun refreshCatalogBrowse(key: BrowseCatalogQueryKey) {
        val tiers = catalog.loadGlobalTiersFast()
        val result = runSuspendCatching {
            catalog.searchCatalogEntries(
                rawQuery = "",
                includeWhenBlank = true,
                limit = key.limit,
                globalTiers = tiers,
            )
        }
        val loaded = result.getOrNull() ?: return
        _catalogBrowseState.value = loaded
    }

    private suspend fun refreshActiveCollection(
        revisionStamp: String,
        params: ActiveCollectionQueryParams,
    ) {
        val colId = params.collectionId
        if (colId == null) {
            clearActiveCollectionState()
            return
        }
        val prev = _activeCollectionState.value
        if (prev.collectionId != null && prev.collectionId != colId) {
            clearStaleActiveOverridesFor(colId)
        }
        val cacheKey =
            ActiveCollectionCacheKey(
                revisionStamp,
                colId,
                params.statusFilter,
                params.tierFilter,
                params.kindFilter,
            )
        val sameCache =
            prev.isLoaded && lastActiveCacheKey == cacheKey && prev.collectionId == colId
        if (sameCache && (params.pageLimit <= prev.entries.size || !prev.hasMore)) {
            if (prev.isLoadingMore) {
                _activeCollectionState.update { it.copy(isLoadingMore = false) }
            }
            return
        }
        fetchAndApplyActiveCollection(cacheKey, colId, params, prev, sameCache)
    }

    private fun clearActiveCollectionState() {
        activeStatusOverride.value = null
        activeTierOverride.value = null
        activeKindOverride.value = null
        activeLimitOverride.value = null
        lastActiveCacheKey = null
        _activeCollectionState.value = CatalogCollectionUiState()
    }

    private fun clearStaleActiveOverridesFor(colId: String) {
        if (activeStatusOverride.value?.first != colId) activeStatusOverride.value = null
        if (activeTierOverride.value?.first != colId) activeTierOverride.value = null
        if (activeKindOverride.value?.first != colId) activeKindOverride.value = null
        if (activeLimitOverride.value?.first != colId) activeLimitOverride.value = null
    }

    private suspend fun fetchAndApplyActiveCollection(
        cacheKey: ActiveCollectionCacheKey,
        colId: String,
        params: ActiveCollectionQueryParams,
        prev: CatalogCollectionUiState,
        sameCache: Boolean,
    ) {
        val canAppend = sameCache && params.pageLimit > prev.entries.size
        val offset = if (canAppend) prev.entries.size else 0
        val limit = if (canAppend) params.pageLimit - prev.entries.size else params.pageLimit
        val loaded = runSuspendCatching {
            catalog.loadCollectionPage(
                collectionIdOrSlug = colId,
                statusFilter = params.statusFilter,
                tierFilter = params.tierFilter,
                kindFilter = params.kindFilter,
                limit = limit,
                offset = offset,
            )
        }
            .getOrNull()
        if (loaded == null) {
            _activeCollectionState.update { it.copy(isLoadingMore = false) }
            return
        }
        val mergedEntries =
            if (canAppend && loaded.collectionId == prev.collectionId) {
                mergeUniqueRankedEntries(prev.entries, loaded.entries)
            } else {
                loaded.entries
            }
        lastActiveCacheKey = cacheKey
        _activeCollectionState.value =
            buildLoadedActiveCollectionState(loaded, prev, params, mergedEntries, canAppend)
    }

    private fun buildLoadedActiveCollectionState(
        loaded: CatalogCollectionPageResult,
        prev: CatalogCollectionUiState,
        params: ActiveCollectionQueryParams,
        mergedEntries: List<RankedCatalogEntry>,
        isAppend: Boolean,
    ): CatalogCollectionUiState =
        CatalogCollectionUiState(
            collectionId = loaded.collectionId,
            entries = mergedEntries,
            totalCount = loaded.totalCount,
            allTotalCount = loaded.allTotalCount,
            filteredTotalCount = loaded.filteredTotalCount,
            selectedStatus = loaded.statusFilter,
            defaultStatus = loaded.defaultStatusFilter,
            tierCounts = loaded.tierCounts,
            kindCounts = loaded.kindCounts,
            selectedTier = params.tierFilter,
            selectedKind = params.kindFilter,
            hasMore = loaded.hasMore,
            isLoadingMore = false,
            isLoaded = true,
            baselineArtworkCoverage =
                resolveNextBaselineArtworkCoverage(
                    prev = prev,
                    loadedCollectionId = loaded.collectionId,
                    loadedStatus = loaded.statusFilter,
                    defaultStatus = loaded.defaultStatusFilter,
                    mergedEntries = mergedEntries,
                    tierFilter = params.tierFilter,
                    kindFilter = params.kindFilter,
                    isAppend = isAppend,
                    cachedByScope = activeBaselineCoverageByScope,
                ),
        )

    private companion object {
        const val DEFAULT_BROWSE_CATALOG_LIMIT = 24
        const val WANT_QUEUE_FULL_LIMIT = 10_000
    }
}

internal fun resolveNextBaselineArtworkCoverage(
    prev: CatalogCollectionUiState,
    loadedCollectionId: String,
    loadedStatus: ListStatusFilter,
    defaultStatus: ListStatusFilter,
    mergedEntries: List<RankedCatalogEntry>,
    tierFilter: Char?,
    kindFilter: EntryKind?,
    isAppend: Boolean = false,
    cachedByScope: MutableMap<Pair<String, EntryKind?>, Float> = HashMap(),
): Float? {
    val scope = loadedCollectionId to kindFilter
    val sameScope = prev.collectionId == loadedCollectionId && prev.selectedKind == kindFilter
    val isScopeDefaultUnfiltered = tierFilter == null && loadedStatus == defaultStatus
    val preserved = resolvePreservedScopeBaseline(prev, scope, sameScope, cachedByScope)
    val shouldFreezeAppend = isAppend && sameScope && preserved != null
    val shouldRecompute = isScopeDefaultUnfiltered || preserved == null
    return when {
        shouldFreezeAppend -> {
            preserved
        }
        shouldRecompute && mergedEntries.isNotEmpty() -> {
            recordScopeBaselineCoverage(scope, mergedEntries, cachedByScope)
        }
        isScopeDefaultUnfiltered && !isAppend -> {
            cachedByScope.remove(scope)
            null
        }
        else -> {
            preserved
        }
    }
}

private fun resolvePreservedScopeBaseline(
    prev: CatalogCollectionUiState,
    scope: Pair<String, EntryKind?>,
    sameScope: Boolean,
    cachedByScope: Map<Pair<String, EntryKind?>, Float>,
): Float? =
    if (sameScope) prev.baselineArtworkCoverage ?: cachedByScope[scope] else cachedByScope[scope]

private fun recordScopeBaselineCoverage(
    scope: Pair<String, EntryKind?>,
    entries: List<RankedCatalogEntry>,
    cachedByScope: MutableMap<Pair<String, EntryKind?>, Float>,
): Float =
    computeArtworkCoverage(entries.map { it.entry.thumbnailUrl }).also { cov ->
        cachedByScope[scope] = cov
    }

internal fun resolveNextStarredBaselineCoverageCore(
    filterKey: String,
    prev: CatalogCollectionUiState,
    canAppend: Boolean,
    mergedEntries: List<RankedCatalogEntry>,
    cachedByFilterKey: MutableMap<String, Float>,
): Float? {
    val preserved =
        if (canAppend && prev.selectedFilterKey == filterKey) {
            prev.baselineArtworkCoverage ?: cachedByFilterKey[filterKey]
        } else {
            null
        }
    return when {
        preserved != null -> {
            preserved
        }
        mergedEntries.isNotEmpty() -> {
            computeArtworkCoverage(mergedEntries.map { it.entry.thumbnailUrl }).also { cov ->
                cachedByFilterKey[filterKey] = cov
            }
        }
        !canAppend -> {
            cachedByFilterKey.remove(filterKey)
            null
        }
        else -> {
            cachedByFilterKey[filterKey]
        }
    }
}

internal fun mergeUniqueRankedEntries(
    existing: List<RankedCatalogEntry>,
    incoming: List<RankedCatalogEntry>,
): List<RankedCatalogEntry> {
    if (incoming.isEmpty()) return existing
    val seen = HashSet<String>(existing.size + incoming.size)
    val merged = ArrayList<RankedCatalogEntry>(existing.size + incoming.size)
    existing.forEach { if (seen.add(it.entry.id)) merged.add(it) }
    incoming.forEach { if (seen.add(it.entry.id)) merged.add(it) }
    return merged
}
