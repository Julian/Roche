package com.grayvines.roche.ui.diary

import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.DEFAULT_DIARY_PAGE_SIZE
import com.grayvines.roche.data.catalog.DEFAULT_ENTRY_DETAIL_LOGS_LIMIT
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.DiaryKindFilter
import com.grayvines.roche.data.catalog.EntryDiaryLogsResult
import com.grayvines.roche.data.catalog.GlobalTierIndex
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.shell.MainAction
import java.util.concurrent.atomic.AtomicInteger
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

data class DiaryUiState(
    val entries: List<DiaryEntryItem> = emptyList(),
    val availableYears: List<String> = emptyList(),
    val nonSongKindCounts: List<Pair<EntryKind, Int>> = emptyList(),
    val hasSongLogs: Boolean = false,
    val totalFilteredCount: Int = 0,
    val hasAnyEntries: Boolean = false,
    val statusFilter: ConsumptionStatus? = ConsumptionStatus.CONSUMED,
    val yearFilter: String? = null,
    val kindFilter: DiaryKindFilter = DiaryKindFilter.DefaultNonSong,
    val hasMore: Boolean = false,
    val isLoadingMore: Boolean = false,
    val isLoaded: Boolean = false,
)

private data class DiaryInvalidationKey(
    val revisionStamp: String,
    val epWarmupRevision: Long,
)

private data class DiaryQueryParams(
    val statusFilter: ConsumptionStatus? = ConsumptionStatus.CONSUMED,
    val yearFilter: String? = null,
    val kindFilter: DiaryKindFilter = DiaryKindFilter.DefaultNonSong,
    val pageLimit: Int = DEFAULT_DIARY_PAGE_SIZE,
    val loadMoreNonce: Int = 0,
)

private data class LoadedDiaryCacheKey(
    val invalidation: DiaryInvalidationKey,
    val statusFilter: ConsumptionStatus?,
    val effectiveYear: String?,
    val kindFilter: DiaryKindFilter,
)

private data class DetailLogsQueryParams(
    val entryId: String? = null,
    val limit: Int = DEFAULT_ENTRY_DETAIL_LOGS_LIMIT,
)

private data class LoadedDetailCacheKey(
    val invalidation: DiaryInvalidationKey,
    val entryId: String,
)

internal class DiaryFeatureModel(
    private val catalog: CatalogStore,
    private val beforeDiaryLoad: (suspend () -> Unit)? = null,
    private val computationDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val diaryQuery = MutableStateFlow(DiaryQueryParams())
    private val detailLogsLimitOverride = MutableStateFlow<Pair<String, Int>?>(null)

    private var lastLoadedDiaryKey: LoadedDiaryCacheKey? = null
    private var lastLoadedDetailKey: LoadedDetailCacheKey? = null

    internal val diaryLoadCount = AtomicInteger(0)

    private val _diaryState = MutableStateFlow(DiaryUiState())
    val diaryState: StateFlow<DiaryUiState> = _diaryState.asStateFlow()

    private val _detailLogsState = MutableStateFlow<EntryDiaryLogsResult?>(null)
    val detailLogsState: StateFlow<EntryDiaryLogsResult?> = _detailLogsState.asStateFlow()

    /**
     * Cold flow driving paginated Diary loads ONLY while a collector (i.e. Diary tab) is actively
     * subscribed. Never executes SQLite queries during cold launch to Home.
     */
    fun observeDiaryPage(
        revisionStampFlow: Flow<String>,
        epWarmupRevisionFlow: Flow<Long>,
    ): Flow<DiaryUiState> {
        val invalidationFlow =
            combine(revisionStampFlow, epWarmupRevisionFlow, ::DiaryInvalidationKey)
                .distinctUntilChanged()
        return combine(invalidationFlow, diaryQuery) { invalidation, query ->
                invalidation to query
            }
            .distinctUntilChanged()
            .conflate()
            .map { (invalidation, query) ->
                beforeDiaryLoad?.invoke()
                diaryLoadCount.incrementAndGet()
                val tiers = catalog.loadGlobalTiersFast()
                refreshDiaryPage(invalidation, query, tiers)
                _diaryState.value
            }
            .flowOn(computationDispatcher)
    }

    /** Cold flow driving per-entry Diary log loads ONLY while a Catalog Detail modal is open. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeDetailLogs(
        revisionStampFlow: Flow<String>,
        epWarmupRevisionFlow: Flow<Long>,
        detailEntryIdFlow: Flow<String?>,
    ): Flow<EntryDiaryLogsResult?> {
        val detailParamsFlow =
            combine(detailEntryIdFlow.distinctUntilChanged(), detailLogsLimitOverride) {
                    entryId,
                    override ->
                    val normalizedId = entryId?.trim()?.takeIf { it.isNotEmpty() }
                    val limit =
                        if (normalizedId != null && override?.first == normalizedId) {
                            override.second
                        } else {
                            DEFAULT_ENTRY_DETAIL_LOGS_LIMIT
                        }
                    DetailLogsQueryParams(entryId = normalizedId, limit = limit)
                }
                .distinctUntilChanged()
        val invalidationFlow =
            combine(revisionStampFlow, epWarmupRevisionFlow, ::DiaryInvalidationKey)
                .distinctUntilChanged()
        return detailParamsFlow
            .flatMapLatest { params ->
                if (params.entryId == null) {
                    lastLoadedDetailKey = null
                    _detailLogsState.value = null
                    flowOf(null)
                } else {
                    invalidationFlow.conflate().map { inv ->
                        val tiers = catalog.loadGlobalTiersFast()
                        refreshDetailLogs(inv, params, tiers)
                        _detailLogsState.value
                    }
                }
            }
            .flowOn(computationDispatcher)
    }

    fun setStatusFilter(status: ConsumptionStatus?) {
        diaryQuery.update { current ->
            if (current.statusFilter == status) {
                current
            } else {
                current.copy(statusFilter = status, pageLimit = DEFAULT_DIARY_PAGE_SIZE)
            }
        }
    }

    fun setYearFilter(year: String?) {
        val cleanYear = year?.trim()?.takeIf { it.isNotEmpty() }
        diaryQuery.update { current ->
            if (current.yearFilter == cleanYear) {
                current
            } else {
                current.copy(yearFilter = cleanYear, pageLimit = DEFAULT_DIARY_PAGE_SIZE)
            }
        }
    }

    fun setKindFilter(kindFilter: DiaryKindFilter) {
        diaryQuery.update { current ->
            if (current.kindFilter == kindFilter) {
                current
            } else {
                current.copy(kindFilter = kindFilter, pageLimit = DEFAULT_DIARY_PAGE_SIZE)
            }
        }
    }

    fun loadMoreDiary() {
        val currentState = _diaryState.value
        if (!currentState.hasMore || currentState.isLoadingMore) return
        _diaryState.update { it.copy(isLoadingMore = true) }
        val nextLimit = currentState.entries.size + DEFAULT_DIARY_PAGE_SIZE
        diaryQuery.update { current ->
            current.copy(pageLimit = nextLimit, loadMoreNonce = current.loadMoreNonce + 1)
        }
    }

    fun loadMoreDetailLogs() {
        val current = _detailLogsState.value ?: return
        if (!current.hasMore) return
        val nextLimit = current.logs.size + DEFAULT_ENTRY_DETAIL_LOGS_LIMIT
        detailLogsLimitOverride.value = current.entryId to nextLimit
    }

    fun clearDetailLogsState() {
        lastLoadedDetailKey = null
        detailLogsLimitOverride.value = null
        _detailLogsState.value = null
    }

    fun handleUiAction(action: MainAction.Ui): Boolean {
        when (action) {
            is MainAction.SetDiaryStatusFilter -> setStatusFilter(action.status)
            is MainAction.SetDiaryYearFilter -> setYearFilter(action.year)
            is MainAction.SetDiaryKindFilter -> setKindFilter(action.kindFilter)
            MainAction.LoadMoreDiary -> loadMoreDiary()
            MainAction.LoadMoreCatalogDetailLogs -> loadMoreDetailLogs()
            else -> return false
        }
        return true
    }

    private suspend fun refreshDiaryPage(
        invalidation: DiaryInvalidationKey,
        query: DiaryQueryParams,
        tiers: GlobalTierIndex,
    ) {
        val prevState = _diaryState.value
        val desiredCacheKey =
            LoadedDiaryCacheKey(
                invalidation = invalidation,
                statusFilter = query.statusFilter,
                effectiveYear = query.yearFilter,
                kindFilter = query.kindFilter,
            )
        if (prevState.isLoaded && lastLoadedDiaryKey == desiredCacheKey) {
            if (query.pageLimit <= prevState.entries.size || !prevState.hasMore) {
                if (prevState.isLoadingMore) {
                    _diaryState.update { it.copy(isLoadingMore = false) }
                }
                return
            }
            if (appendNextDiarySlice(query, prevState, desiredCacheKey, tiers)) {
                return
            }
        }
        reloadFullDiaryWindow(invalidation, query, tiers)
    }

    private suspend fun appendNextDiarySlice(
        query: DiaryQueryParams,
        prevState: DiaryUiState,
        cacheKey: LoadedDiaryCacheKey,
        tiers: GlobalTierIndex,
    ): Boolean {
        val delta = (query.pageLimit - prevState.entries.size).coerceAtLeast(1)
        val result = runSuspendCatching {
            catalog.loadDiaryLogSlice(
                status = query.statusFilter,
                year = prevState.yearFilter,
                kindFilter = query.kindFilter,
                limit = delta,
                offset = prevState.entries.size,
                globalTiers = tiers,
            )
        }
        val loadedRows = result.getOrNull()
        if (loadedRows == null) {
            _diaryState.update { it.copy(isLoadingMore = false) }
            return true
        }
        val merged = mergeUniqueDiaryItems(prevState.entries, loadedRows)
        val hasMore = loadedRows.size >= delta && merged.size < prevState.totalFilteredCount
        lastLoadedDiaryKey = cacheKey
        _diaryState.value =
            prevState.copy(entries = merged, hasMore = hasMore, isLoadingMore = false)
        return true
    }

    private suspend fun reloadFullDiaryWindow(
        invalidation: DiaryInvalidationKey,
        query: DiaryQueryParams,
        tiers: GlobalTierIndex,
    ) {
        val result = runSuspendCatching {
            catalog.loadDiaryPage(
                status = query.statusFilter,
                year = query.yearFilter,
                kindFilter = query.kindFilter,
                limit = query.pageLimit,
                offset = 0,
                globalTiers = tiers,
            )
        }
        val loaded = result.getOrNull()
        if (loaded == null) {
            _diaryState.update { it.copy(isLoadingMore = false) }
            return
        }
        lastLoadedDiaryKey =
            LoadedDiaryCacheKey(
                invalidation = invalidation,
                statusFilter = query.statusFilter,
                effectiveYear = loaded.effectiveYear,
                kindFilter = query.kindFilter,
            )
        _diaryState.value =
            DiaryUiState(
                entries = loaded.entries,
                availableYears = loaded.availableYears,
                nonSongKindCounts = loaded.nonSongKindCounts,
                hasSongLogs = loaded.hasSongLogs,
                totalFilteredCount = loaded.totalFilteredCount,
                hasAnyEntries = loaded.hasAnyEntries,
                statusFilter = query.statusFilter,
                yearFilter = loaded.effectiveYear,
                kindFilter = query.kindFilter,
                hasMore = loaded.hasMore,
                isLoadingMore = false,
                isLoaded = true,
            )
        if (query.yearFilter != null && loaded.effectiveYear == null) {
            diaryQuery.update { cur ->
                if (cur.yearFilter == query.yearFilter) cur.copy(yearFilter = null) else cur
            }
        }
    }

    private suspend fun refreshDetailLogs(
        invalidation: DiaryInvalidationKey,
        params: DetailLogsQueryParams,
        tiers: GlobalTierIndex,
    ) {
        val entryId = params.entryId
        if (entryId == null) {
            lastLoadedDetailKey = null
            _detailLogsState.value = null
            return
        }
        val cacheKey = LoadedDetailCacheKey(invalidation = invalidation, entryId = entryId)
        val prev = _detailLogsState.value
        val canAppend =
            prev != null &&
                lastLoadedDetailKey == cacheKey &&
                prev.entryId == entryId &&
                params.limit > prev.logs.size
        val offset = if (canAppend) prev.logs.size else 0
        val limit = if (canAppend) params.limit - prev.logs.size else params.limit
        val result = runSuspendCatching {
            catalog.loadEntryDiaryLogs(
                entryId = entryId,
                limit = limit,
                offset = offset,
                globalTiers = tiers,
            )
        }
        val loaded = result.getOrNull() ?: return
        lastLoadedDetailKey = cacheKey
        _detailLogsState.value =
            if (canAppend && loaded.entryId == prev.entryId) {
                loaded.copy(logs = mergeUniqueDiaryItems(prev.logs, loaded.logs))
            } else {
                loaded
            }
    }
}

internal fun mergeUniqueDiaryItems(
    existing: List<DiaryEntryItem>,
    incoming: List<DiaryEntryItem>,
): List<DiaryEntryItem> {
    if (incoming.isEmpty()) return existing
    val seen = HashSet<String>(existing.size + incoming.size)
    val merged = ArrayList<DiaryEntryItem>(existing.size + incoming.size)
    existing.forEach { if (seen.add(it.id)) merged.add(it) }
    incoming.forEach { if (seen.add(it.id)) merged.add(it) }
    return merged
}
