@file:Suppress("MagicNumber")

package com.grayvines.roche.data.catalog

import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.DiaryDao
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.ranking.EpRankingEngine
import uniffi.roche_core_ffi.crdtCanonicalizeComparisonOrderingsBatch

internal const val MAX_CACHED_EP_COMPONENTS = 512
internal const val MAX_CACHED_EP_SCOPES = 64
private const val INITIAL_SCOPE_MAP_CAP = 16

internal data class EpScopeStamp(
    val comparisonsStamp: Long,
    val entriesStamp: Long,
)

internal data class IndexedEpComponent(
    val digest: ComponentDigest,
    val component: EpRankingEngine.EpComponent,
)

internal data class ScopeOrderingsSnapshot(
    val orderings: List<List<List<String>>>,
    val comparedIds: List<String>,
    val components: List<IndexedEpComponent>,
    val itemToComponent: Map<String, Int>,
) {
    companion object {
        val EMPTY =
            ScopeOrderingsSnapshot(
                orderings = emptyList(),
                comparedIds = emptyList(),
                components = emptyList(),
                itemToComponent = emptyMap(),
            )
    }
}

private data class CachedScopeSnapshot(
    val stamp: EpScopeStamp?,
    val mergeKeys: List<Pair<String, String>>,
    val key: EpScoreKey,
    val snapshot: ScopeOrderingsSnapshot,
) {
    fun matchesStamp(target: EpScopeStamp): Boolean = stamp == target

    fun matchesCompStampAndMerges(
        target: EpScopeStamp,
        merges: List<Pair<String, String>>,
    ): Boolean = stamp?.comparisonsStamp == target.comparisonsStamp && mergeKeys == merges

    fun canAdvanceStamp(target: EpScopeStamp?, targetKey: EpScoreKey): Boolean =
        target != null && key == targetKey && isStampAtLeast(target, stamp)
}

internal data class ConsistentScopeRead(
    val stamp: EpScopeStamp,
    val redirects: MergeRedirectIndex,
    val comparisons: List<ComparisonEntity>,
)

internal class EpScoreCache(
    maxCachedComponents: Int = MAX_CACHED_EP_COMPONENTS,
    writeLock: DbWriteLock? = null,
    solveComponentFn: (EpRankingEngine.EpComponent) -> List<EpRankingEngine.Score>? =
        EpRankingEngine::solveEpComponent,
) {
    private val lock = Any()
    private val solver = EpComponentSolver(maxCachedComponents, writeLock, solveComponentFn)
    private var cachedGlobalScope: CachedScopeSnapshot? = null
    private var cachedGlobal: CachedEpEntry? = null
    private val cachedLocalScopes =
        object : LinkedHashMap<String, CachedScopeSnapshot>(INITIAL_SCOPE_MAP_CAP, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, CachedScopeSnapshot>?
            ): Boolean = size > MAX_CACHED_EP_SCOPES
        }
    private val cachedLocalByScope =
        object : LinkedHashMap<String, CachedEpEntry>(INITIAL_SCOPE_MAP_CAP, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, CachedEpEntry>?
            ): Boolean = size > MAX_CACHED_EP_SCOPES
        }

    private var globalRecomputes: Int = 0
    private var globalHits: Int = 0
    private var localRecomputes: Int = 0
    private var localHits: Int = 0
    private val localRecomputesByScope = HashMap<String, Int>()

    val stats: EpScoreCacheStats
        get() =
            synchronized(lock) {
                EpScoreCacheStats(
                    globalRecomputes = globalRecomputes,
                    globalHits = globalHits,
                    localRecomputes = localRecomputes,
                    localHits = localHits,
                    cachedScopeCount = cachedLocalByScope.size,
                    localRecomputesByScope = HashMap(localRecomputesByScope),
                    componentSolves = solver.componentSolves,
                )
            }

    fun peekCachedGlobal(): CachedEpScores? = synchronized(lock) { cachedGlobal?.result }

    fun peekCachedGlobalForStamp(stamp: EpScopeStamp): CachedEpScores? =
        synchronized(lock) {
            val scope = cachedGlobalScope
            val entry = cachedGlobal
            val hit = scope != null && entry != null && scope.matchesStamp(stamp)
            if (hit && entry.key == scope.key) entry.result else null
        }

    fun peekCachedLocal(scopeCollectionId: String): CachedEpScores? =
        synchronized(lock) { cachedLocalByScope[scopeCollectionId]?.result }

    fun peekCachedLocalForStamp(
        scopeCollectionId: String,
        stamp: EpScopeStamp,
    ): CachedEpScores? =
        synchronized(lock) {
            val scope = cachedLocalScopes[scopeCollectionId]
            val entry = cachedLocalByScope[scopeCollectionId]
            val hit = scope != null && entry != null && scope.matchesStamp(stamp)
            if (hit && entry.key == scope.key) entry.result else null
        }

    /**
     * Pre-warms global EP scores outside any open Room transaction so cold launches solve on
     * [kotlinx.coroutines.Dispatchers.Default] and persist to `ep_component_cache` without holding
     * a SQLite transaction.
     */
    suspend fun prewarmGlobalFromDao(dao: RocheDao): Boolean {
        val quickStamp = readScopeStamp(dao)
        if (hasWarmGlobalForStamp(quickStamp)) return false
        val (txStamp, redirects) = readStampAndRedirects(dao)
        val mergeKeys = canonicalMergeKeys(redirects)
        if (refreshWarmGlobalStamp(txStamp, mergeKeys)) return false
        val consistent = readGlobalConsistent(dao)
        resolveGlobalInternal(
            comparisons = consistent.comparisons,
            redirects = consistent.redirects,
            stamp = consistent.stamp,
            dao = dao,
            persistToSqlite = true,
            countHit = false,
        )
        return true
    }

    suspend fun prewarmLocalFromDao(dao: RocheDao, scopeCollectionId: String): Boolean {
        val quickStamp = readScopeStamp(dao)
        if (hasWarmLocalForStamp(scopeCollectionId, quickStamp)) return false
        val (txStamp, redirects) = readStampAndRedirects(dao)
        val mergeKeys = canonicalMergeKeys(redirects)
        if (refreshWarmLocalStamp(scopeCollectionId, txStamp, mergeKeys)) return false
        val consistent = readLocalConsistent(dao, scopeCollectionId)
        resolveLocalInternal(
            scopeCollectionId = scopeCollectionId,
            comparisons = consistent.comparisons,
            redirects = consistent.redirects,
            stamp = consistent.stamp,
            dao = dao,
            persistToSqlite = true,
            countHit = false,
        )
        return true
    }

    /**
     * Loads or reuses the revision-cached global [ScopeOrderingsSnapshot] without scanning
     * `comparisons` on cache hit. When [inTxRedirects] is null, reads `(stamp, redirects,
     * comparisons)` atomically in a brief read transaction before exiting to build the graph.
     */
    suspend fun loadGlobalScopeSnapshot(
        dao: RocheDao,
        inTxRedirects: MergeRedirectIndex? = null,
    ): ScopeOrderingsSnapshot {
        val quickStamp = readScopeStamp(dao)
        val existing = synchronized(lock) { cachedGlobalScope }
        if (existing != null && existing.matchesStamp(quickStamp)) {
            return existing.snapshot
        }
        val (txStamp, redirects) =
            if (inTxRedirects != null) quickStamp to inTxRedirects else readStampAndRedirects(dao)
        val mergeKeys = canonicalMergeKeys(redirects)
        return if (existing != null && existing.matchesCompStampAndMerges(txStamp, mergeKeys)) {
            updateGlobalScopeStamp(existing, txStamp)
            existing.snapshot
        } else {
            val consistent =
                if (inTxRedirects != null) {
                    ConsistentScopeRead(txStamp, inTxRedirects, dao.getGlobalComparisons())
                } else {
                    readGlobalConsistent(dao)
                }
            rebuildGlobalScope(existing, consistent)
        }
    }

    /**
     * Loads or reuses a priority-scoped [ScopeOrderingsSnapshot] for [scopeCollectionId] without
     * scanning `comparisons` when the scope stamp is unchanged.
     */
    suspend fun loadLocalScopeSnapshot(
        dao: RocheDao,
        scopeCollectionId: String,
        inTxRedirects: MergeRedirectIndex? = null,
    ): ScopeOrderingsSnapshot {
        val quickStamp = readScopeStamp(dao)
        val existing = synchronized(lock) { cachedLocalScopes[scopeCollectionId] }
        if (existing != null && existing.matchesStamp(quickStamp)) {
            return existing.snapshot
        }
        val (txStamp, redirects) =
            if (inTxRedirects != null) quickStamp to inTxRedirects else readStampAndRedirects(dao)
        val mergeKeys = canonicalMergeKeys(redirects)
        return if (existing != null && existing.matchesCompStampAndMerges(txStamp, mergeKeys)) {
            updateLocalScopeStamp(scopeCollectionId, existing, txStamp)
            existing.snapshot
        } else {
            val consistent =
                if (inTxRedirects != null) {
                    ConsistentScopeRead(
                        txStamp,
                        inTxRedirects,
                        loadScopedComparisons(dao, scopeCollectionId, inTxRedirects),
                    )
                } else {
                    readLocalConsistent(dao, scopeCollectionId)
                }
            rebuildLocalScope(scopeCollectionId, existing, consistent)
        }
    }

    /**
     * Resolves EP scores ONLY for connected components intersecting [targetIds] from [snapshot].
     */
    suspend fun resolveScoresForTargets(
        snapshot: ScopeOrderingsSnapshot,
        targetIds: Collection<String>,
        dao: DiaryDao? = null,
        persistToSqlite: Boolean = true,
    ): Map<String, EpRankingEngine.Score> {
        if (targetIds.isEmpty() || snapshot.components.isEmpty()) return emptyMap()
        val matched = selectMatchedComponents(snapshot, targetIds)
        if (matched.isEmpty()) return emptyMap()
        val resolved = solver.resolveComponents(matched, dao, persistToSqlite)
        return collectTargetScores(resolved, targetIds)
    }

    suspend fun resolveGlobalFromDao(
        dao: RocheDao,
        inTxRedirects: MergeRedirectIndex? = null,
        persistToSqlite: Boolean = true,
    ): CachedEpScores {
        val quickStamp = readScopeStamp(dao)
        val fastHit = tryHitGlobalByStamp(quickStamp)
        if (fastHit != null) return fastHit
        val (txStamp, redirects) =
            if (inTxRedirects != null) quickStamp to inTxRedirects else readStampAndRedirects(dao)
        val mergeKeys = canonicalMergeKeys(redirects)
        return tryHitGlobalByComparisonsStamp(txStamp, mergeKeys)
            ?: run {
                val consistent =
                    if (inTxRedirects != null) {
                        ConsistentScopeRead(txStamp, inTxRedirects, dao.getGlobalComparisons())
                    } else {
                        readGlobalConsistent(dao)
                    }
                resolveGlobalInternal(
                    comparisons = consistent.comparisons,
                    redirects = consistent.redirects,
                    stamp = consistent.stamp,
                    dao = dao,
                    persistToSqlite = persistToSqlite,
                    countHit = true,
                )
            }
    }

    suspend fun resolveLocalFromDao(
        dao: RocheDao,
        scopeCollectionId: String,
        inTxRedirects: MergeRedirectIndex? = null,
        persistToSqlite: Boolean = true,
    ): CachedEpScores {
        val quickStamp = readScopeStamp(dao)
        val fastHit = tryHitLocalByStamp(scopeCollectionId, quickStamp)
        if (fastHit != null) return fastHit
        val (txStamp, redirects) =
            if (inTxRedirects != null) quickStamp to inTxRedirects else readStampAndRedirects(dao)
        val mergeKeys = canonicalMergeKeys(redirects)
        return tryHitLocalByComparisonsStamp(scopeCollectionId, txStamp, mergeKeys)
            ?: run {
                val consistent =
                    if (inTxRedirects != null) {
                        ConsistentScopeRead(
                            txStamp,
                            inTxRedirects,
                            loadScopedComparisons(dao, scopeCollectionId, inTxRedirects),
                        )
                    } else {
                        readLocalConsistent(dao, scopeCollectionId)
                    }
                resolveLocalInternal(
                    scopeCollectionId = scopeCollectionId,
                    comparisons = consistent.comparisons,
                    redirects = consistent.redirects,
                    stamp = consistent.stamp,
                    dao = dao,
                    persistToSqlite = persistToSqlite,
                )
            }
    }

    fun evictUnusedScopes(activeScopeIds: Set<String>) {
        synchronized(lock) {
            cachedLocalByScope.keys.retainAll(activeScopeIds)
            cachedLocalScopes.keys.retainAll(activeScopeIds)
        }
    }

    private fun rebuildGlobalScope(
        existing: CachedScopeSnapshot?,
        consistent: ConsistentScopeRead,
    ): ScopeOrderingsSnapshot {
        if (consistent.comparisons.isEmpty()) {
            clearGlobalIfMonotonic(consistent.stamp)
            return ScopeOrderingsSnapshot.EMPTY
        }
        val key = buildEpScoreKey(consistent.comparisons, consistent.redirects)
        val snapshot =
            if (existing != null && existing.key == key) {
                existing.snapshot
            } else {
                buildScopeSnapshot(consistent.comparisons, consistent.redirects)
            }
        commitGlobalScopeMonotonic(consistent.stamp, key, snapshot)
        return snapshot
    }

    private fun rebuildLocalScope(
        scopeCollectionId: String,
        existing: CachedScopeSnapshot?,
        consistent: ConsistentScopeRead,
    ): ScopeOrderingsSnapshot {
        if (consistent.comparisons.isEmpty()) {
            clearLocalIfMonotonic(scopeCollectionId, consistent.stamp)
            return ScopeOrderingsSnapshot.EMPTY
        }
        val key = buildEpScoreKey(consistent.comparisons, consistent.redirects)
        val snapshot =
            if (existing != null && existing.key == key) {
                existing.snapshot
            } else {
                buildScopeSnapshot(consistent.comparisons, consistent.redirects)
            }
        commitLocalScopeMonotonic(scopeCollectionId, consistent.stamp, key, snapshot)
        return snapshot
    }

    private fun hasWarmGlobalForStamp(stamp: EpScopeStamp): Boolean =
        synchronized(lock) {
            val scope = cachedGlobalScope
            val full = cachedGlobal
            scope != null && full != null && scope.matchesStamp(stamp) && full.key == scope.key
        }

    private fun refreshWarmGlobalStamp(
        stamp: EpScopeStamp,
        mergeKeys: List<Pair<String, String>>,
    ): Boolean =
        synchronized(lock) {
            val scope = cachedGlobalScope
            val full = cachedGlobal
            val matched =
                scope != null && full != null && scope.matchesCompStampAndMerges(stamp, mergeKeys)
            val ok = matched && full.key == scope.key
            if (ok && isStampAtLeast(stamp, scope.stamp)) {
                cachedGlobalScope = scope.copy(stamp = stamp)
            }
            ok
        }

    private fun hasWarmLocalForStamp(scopeCollectionId: String, stamp: EpScopeStamp): Boolean =
        synchronized(lock) {
            val scope = cachedLocalScopes[scopeCollectionId]
            val full = cachedLocalByScope[scopeCollectionId]
            scope != null && full != null && scope.matchesStamp(stamp) && full.key == scope.key
        }

    private fun refreshWarmLocalStamp(
        scopeCollectionId: String,
        stamp: EpScopeStamp,
        mergeKeys: List<Pair<String, String>>,
    ): Boolean =
        synchronized(lock) {
            val scope = cachedLocalScopes[scopeCollectionId]
            val full = cachedLocalByScope[scopeCollectionId]
            val matched =
                scope != null && full != null && scope.matchesCompStampAndMerges(stamp, mergeKeys)
            val ok = matched && full.key == scope.key
            if (ok && isStampAtLeast(stamp, scope.stamp)) {
                cachedLocalScopes[scopeCollectionId] = scope.copy(stamp = stamp)
            }
            ok
        }

    private fun updateGlobalScopeStamp(expected: CachedScopeSnapshot, stamp: EpScopeStamp) {
        synchronized(lock) {
            if (cachedGlobalScope === expected && isStampAtLeast(stamp, expected.stamp)) {
                cachedGlobalScope = expected.copy(stamp = stamp)
            }
        }
    }

    private fun updateLocalScopeStamp(
        scopeCollectionId: String,
        expected: CachedScopeSnapshot,
        stamp: EpScopeStamp,
    ) {
        synchronized(lock) {
            if (
                cachedLocalScopes[scopeCollectionId] === expected &&
                    isStampAtLeast(stamp, expected.stamp)
            ) {
                cachedLocalScopes[scopeCollectionId] = expected.copy(stamp = stamp)
            }
        }
    }

    private fun commitGlobalScopeMonotonic(
        stamp: EpScopeStamp?,
        key: EpScoreKey,
        snapshot: ScopeOrderingsSnapshot,
    ) {
        synchronized(lock) {
            if (isStampAtLeast(stamp, cachedGlobalScope?.stamp)) {
                cachedGlobalScope = CachedScopeSnapshot(stamp, key.merges, key, snapshot)
            }
        }
    }

    private fun commitLocalScopeMonotonic(
        scopeCollectionId: String,
        stamp: EpScopeStamp?,
        key: EpScoreKey,
        snapshot: ScopeOrderingsSnapshot,
    ) {
        synchronized(lock) {
            if (isStampAtLeast(stamp, cachedLocalScopes[scopeCollectionId]?.stamp)) {
                cachedLocalScopes[scopeCollectionId] =
                    CachedScopeSnapshot(stamp, key.merges, key, snapshot)
            }
        }
    }

    private fun clearGlobalIfMonotonic(stamp: EpScopeStamp?) {
        synchronized(lock) {
            if (stamp == null || isStampAtLeast(stamp, cachedGlobalScope?.stamp)) {
                cachedGlobalScope = null
                cachedGlobal = null
            }
        }
    }

    private fun clearLocalIfMonotonic(scopeCollectionId: String, stamp: EpScopeStamp?) {
        synchronized(lock) {
            if (
                stamp == null || isStampAtLeast(stamp, cachedLocalScopes[scopeCollectionId]?.stamp)
            ) {
                cachedLocalScopes.remove(scopeCollectionId)
                cachedLocalByScope.remove(scopeCollectionId)
            }
        }
    }

    private fun tryHitGlobalByStamp(stamp: EpScopeStamp): CachedEpScores? =
        synchronized(lock) {
            val scope = cachedGlobalScope
            val entry = cachedGlobal
            val hit = scope != null && entry != null && scope.matchesStamp(stamp)
            if (hit && entry.key == scope.key) {
                globalHits += 1
                entry.result
            } else {
                null
            }
        }

    private fun tryHitGlobalByComparisonsStamp(
        stamp: EpScopeStamp,
        mergeKeys: List<Pair<String, String>>,
    ): CachedEpScores? =
        synchronized(lock) {
            val scope = cachedGlobalScope
            val entry = cachedGlobal
            val matched =
                scope != null && entry != null && scope.matchesCompStampAndMerges(stamp, mergeKeys)
            if (matched && entry.key == scope.key) {
                if (isStampAtLeast(stamp, scope.stamp)) {
                    cachedGlobalScope = scope.copy(stamp = stamp)
                }
                globalHits += 1
                entry.result
            } else {
                null
            }
        }

    private fun tryHitLocalByStamp(
        scopeCollectionId: String,
        stamp: EpScopeStamp,
    ): CachedEpScores? =
        synchronized(lock) {
            val scope = cachedLocalScopes[scopeCollectionId]
            val entry = cachedLocalByScope[scopeCollectionId]
            val hit = scope != null && entry != null && scope.matchesStamp(stamp)
            if (hit && entry.key == scope.key) {
                localHits += 1
                entry.result
            } else {
                null
            }
        }

    private fun tryHitLocalByComparisonsStamp(
        scopeCollectionId: String,
        stamp: EpScopeStamp,
        mergeKeys: List<Pair<String, String>>,
    ): CachedEpScores? =
        synchronized(lock) {
            val scope = cachedLocalScopes[scopeCollectionId]
            val entry = cachedLocalByScope[scopeCollectionId]
            val matched =
                scope != null && entry != null && scope.matchesCompStampAndMerges(stamp, mergeKeys)
            if (matched && entry.key == scope.key) {
                if (isStampAtLeast(stamp, scope.stamp)) {
                    cachedLocalScopes[scopeCollectionId] = scope.copy(stamp = stamp)
                }
                localHits += 1
                entry.result
            } else {
                null
            }
        }

    private fun tryHitGlobalByKey(
        key: EpScoreKey,
        stamp: EpScopeStamp?,
        countHit: Boolean,
    ): CachedEpScores? =
        synchronized(lock) {
            val cur = cachedGlobal
            if (cur != null && cur.key == key) {
                if (countHit) globalHits += 1
                val curScope = cachedGlobalScope
                if (curScope != null && curScope.canAdvanceStamp(stamp, key)) {
                    cachedGlobalScope = curScope.copy(stamp = stamp, mergeKeys = key.merges)
                }
                cur.result
            } else {
                null
            }
        }

    private fun tryHitLocalByKey(
        scopeCollectionId: String,
        key: EpScoreKey,
        stamp: EpScopeStamp?,
        countHit: Boolean = true,
    ): CachedEpScores? =
        synchronized(lock) {
            val cur = cachedLocalByScope[scopeCollectionId]
            if (cur != null && cur.key == key) {
                if (countHit) localHits += 1
                val curScope = cachedLocalScopes[scopeCollectionId]
                if (curScope != null && curScope.canAdvanceStamp(stamp, key)) {
                    cachedLocalScopes[scopeCollectionId] =
                        curScope.copy(stamp = stamp, mergeKeys = key.merges)
                }
                cur.result
            } else {
                null
            }
        }

    internal suspend fun resolveGlobalInternal(
        comparisons: List<ComparisonEntity>,
        redirects: MergeRedirectIndex,
        stamp: EpScopeStamp? = null,
        dao: DiaryDao? = null,
        persistToSqlite: Boolean = true,
        countHit: Boolean = true,
    ): CachedEpScores {
        if (comparisons.isEmpty()) {
            clearGlobalIfMonotonic(stamp)
            return EMPTY_CACHED_EP_SCORES
        }
        val key = buildEpScoreKey(comparisons, redirects)
        tryHitGlobalByKey(key, stamp, countHit)?.let {
            return it
        }
        val snapshot = buildScopeSnapshot(comparisons, redirects)
        val computed = buildFullCachedScores(solver, snapshot, dao, persistToSqlite)
        return commitGlobalResult(key, stamp, snapshot, computed, countHit)
    }

    private fun commitGlobalResult(
        key: EpScoreKey,
        stamp: EpScopeStamp?,
        snapshot: ScopeOrderingsSnapshot,
        computed: CachedEpScores,
        countHit: Boolean,
    ): CachedEpScores =
        synchronized(lock) {
            val cur = cachedGlobal
            if (cur != null && cur.key == key) {
                if (countHit) globalHits += 1
                cur.result
            } else {
                if (stamp == null || isStampAtLeast(stamp, cachedGlobalScope?.stamp)) {
                    cachedGlobalScope = CachedScopeSnapshot(stamp, key.merges, key, snapshot)
                    cachedGlobal = CachedEpEntry(key, computed)
                }
                globalRecomputes += 1
                computed
            }
        }

    private suspend fun resolveLocalInternal(
        scopeCollectionId: String,
        comparisons: List<ComparisonEntity>,
        redirects: MergeRedirectIndex,
        stamp: EpScopeStamp?,
        dao: DiaryDao?,
        persistToSqlite: Boolean,
        countHit: Boolean = true,
    ): CachedEpScores {
        if (comparisons.isEmpty()) {
            clearLocalIfMonotonic(scopeCollectionId, stamp)
            return EMPTY_CACHED_EP_SCORES
        }
        val key = buildEpScoreKey(comparisons, redirects)
        tryHitLocalByKey(scopeCollectionId, key, stamp, countHit)?.let {
            return it
        }
        val snapshot = buildScopeSnapshot(comparisons, redirects)
        val computed = buildFullCachedScores(solver, snapshot, dao, persistToSqlite)
        return commitLocalResult(scopeCollectionId, key, stamp, snapshot, computed, countHit)
    }

    private fun commitLocalResult(
        scopeCollectionId: String,
        key: EpScoreKey,
        stamp: EpScopeStamp?,
        snapshot: ScopeOrderingsSnapshot,
        computed: CachedEpScores,
        countHit: Boolean = true,
    ): CachedEpScores =
        synchronized(lock) {
            val cur = cachedLocalByScope[scopeCollectionId]
            if (cur != null && cur.key == key) {
                if (countHit) localHits += 1
                cur.result
            } else {
                val existingStamp = cachedLocalScopes[scopeCollectionId]?.stamp
                if (stamp == null || isStampAtLeast(stamp, existingStamp)) {
                    cachedLocalScopes[scopeCollectionId] =
                        CachedScopeSnapshot(stamp, key.merges, key, snapshot)
                    cachedLocalByScope[scopeCollectionId] = CachedEpEntry(key, computed)
                }
                localRecomputes += 1
                localRecomputesByScope[scopeCollectionId] =
                    (localRecomputesByScope[scopeCollectionId] ?: 0) + 1
                computed
            }
        }
}

internal suspend fun buildFullCachedScores(
    solver: EpComponentSolver,
    snapshot: ScopeOrderingsSnapshot,
    dao: DiaryDao?,
    persistToSqlite: Boolean,
): CachedEpScores {
    if (snapshot.orderings.isEmpty()) return EMPTY_CACHED_EP_SCORES
    val scores = LinkedHashMap<String, EpRankingEngine.Score>(snapshot.comparedIds.size)
    for (id in snapshot.comparedIds) {
        scores[id] = EpRankingEngine.Score()
    }
    val resolved = solver.resolveComponents(snapshot.components, dao, persistToSqlite)
    for ((indexed, solve) in resolved) {
        val compScores = solve.scores
        if (compScores != null && compScores.size == indexed.component.items.size) {
            for (i in indexed.component.items.indices) {
                scores[indexed.component.items[i]] = compScores[i]
            }
        }
    }
    return CachedEpScores(orderings = snapshot.orderings, scores = scores)
}

internal suspend fun readScopeStamp(dao: RocheDao): EpScopeStamp {
    val stamp = dao.getCatalogStamp()
    return EpScopeStamp(
        comparisonsStamp = stamp.comparisonsStamp,
        entriesStamp = stamp.entriesStamp,
    )
}

internal suspend fun readStampAndRedirects(dao: RocheDao): Pair<EpScopeStamp, MergeRedirectIndex> =
    dao.executeInReadTransaction {
        readScopeStamp(dao) to MergeRedirectIndex.load(dao)
    }

internal suspend fun readGlobalConsistent(dao: RocheDao): ConsistentScopeRead =
    dao.executeInReadTransaction {
        val stamp = readScopeStamp(dao)
        val redirects = MergeRedirectIndex.load(dao)
        val comparisons = dao.getGlobalComparisons()
        ConsistentScopeRead(stamp, redirects, comparisons)
    }

internal suspend fun readLocalConsistent(
    dao: RocheDao,
    scopeCollectionId: String,
): ConsistentScopeRead = dao.executeInReadTransaction {
    val stamp = readScopeStamp(dao)
    val redirects = MergeRedirectIndex.load(dao)
    val comparisons = loadScopedComparisons(dao, scopeCollectionId, redirects)
    ConsistentScopeRead(stamp, redirects, comparisons)
}

internal fun isStampAtLeast(candidate: EpScopeStamp?, existing: EpScopeStamp?): Boolean {
    if (existing == null) return true
    if (candidate == null) return false
    return candidate.comparisonsStamp >= existing.comparisonsStamp &&
        candidate.entriesStamp >= existing.entriesStamp
}

internal fun selectMatchedComponents(
    snapshot: ScopeOrderingsSnapshot,
    targetIds: Collection<String>,
): List<IndexedEpComponent> {
    val indices = HashSet<Int>()
    for (id in targetIds) {
        snapshot.itemToComponent[id]?.let(indices::add)
    }
    return if (indices.isEmpty()) {
        emptyList()
    } else {
        indices.sorted().map { snapshot.components[it] }
    }
}

internal fun collectTargetScores(
    resolved: List<Pair<IndexedEpComponent, CachedComponentSolve>>,
    targetIds: Collection<String>,
): Map<String, EpRankingEngine.Score> {
    val targetSet = if (targetIds is Set<String>) targetIds else targetIds.toHashSet()
    val out = HashMap<String, EpRankingEngine.Score>(targetSet.size)
    for ((indexed, solve) in resolved) {
        val compScores = solve.scores
        if (compScores != null && compScores.size == indexed.component.items.size) {
            for (i in indexed.component.items.indices) {
                val id = indexed.component.items[i]
                if (id in targetSet) {
                    out[id] = compScores[i]
                }
            }
        }
    }
    return out
}

internal fun buildScopeSnapshot(
    comparisons: List<ComparisonEntity>,
    redirects: MergeRedirectIndex,
): ScopeOrderingsSnapshot {
    val orderings = decodeCanonicalOrderings(comparisons, redirects)
    if (orderings.isEmpty()) return ScopeOrderingsSnapshot.EMPTY
    val comparedIds = orderings.asSequence().flatten().flatten().distinct().toList()
    val rawComponents = EpRankingEngine.extractEpComponents(comparedIds, orderings)
    val hasher = EpDigestHasher()
    val indexed = ArrayList<IndexedEpComponent>(rawComponents.size)
    val itemToComp = HashMap<String, Int>(comparedIds.size)
    for (comp in rawComponents) {
        val compIdx = indexed.size
        val digest = hasher.digest(comp)
        for (item in comp.items) {
            itemToComp[item] = compIdx
        }
        indexed.add(IndexedEpComponent(digest = digest, component = comp))
    }
    return ScopeOrderingsSnapshot(
        orderings = orderings,
        comparedIds = comparedIds,
        components = indexed,
        itemToComponent = itemToComp,
    )
}

internal data class EpScoreCacheStats(
    val globalRecomputes: Int,
    val globalHits: Int,
    val localRecomputes: Int,
    val localHits: Int,
    val cachedScopeCount: Int,
    val localRecomputesByScope: Map<String, Int>,
    val componentSolves: Int = 0,
)

internal data class CachedEpScores(
    val orderings: List<List<List<String>>>,
    val scores: Map<String, EpRankingEngine.Score>,
)

internal data class ComparisonFingerprint(
    val id: String,
    val orderingJson: String,
    val hlc: String,
)

internal data class EpScoreKey(
    val comparisons: List<ComparisonFingerprint>,
    val merges: List<Pair<String, String>>,
)

internal data class CachedEpEntry(val key: EpScoreKey, val result: CachedEpScores)

internal val EMPTY_CACHED_EP_SCORES = CachedEpScores(emptyList(), emptyMap())

internal fun computeEpScoresCold(
    comparisons: List<ComparisonEntity>,
    redirects: MergeRedirectIndex,
): CachedEpScores {
    if (comparisons.isEmpty()) return EMPTY_CACHED_EP_SCORES
    val orderings = decodeCanonicalOrderings(comparisons, redirects)
    if (orderings.isEmpty()) return EMPTY_CACHED_EP_SCORES
    val comparedIds = orderings.asSequence().flatten().flatten().distinct().toList()
    return CachedEpScores(
        orderings = orderings,
        scores = EpRankingEngine.inferScores(comparedIds, orderings),
    )
}

internal fun decodeCanonicalOrderings(
    comparisons: List<ComparisonEntity>,
    redirects: MergeRedirectIndex,
): List<List<List<String>>> {
    if (comparisons.isEmpty()) return emptyList()
    val validRaw = ArrayList<List<List<String>>>(comparisons.size)
    for (comp in comparisons) {
        val parsed = decodeComparisonOrderingRaw(comp.orderingJson)
        if (parsed != null && isStructurallyValidOrdering(parsed)) {
            validRaw.add(parsed)
        }
    }
    if (validRaw.isEmpty()) return emptyList()
    return crdtCanonicalizeComparisonOrderingsBatch(
            orderings = validRaw,
            redirects = redirects.redirects,
        )
        .filter(::hasValidCanonicalOrderingWidth)
}

private fun hasValidCanonicalOrderingWidth(ordering: List<List<String>>): Boolean =
    ordering.all { it.isNotEmpty() } &&
        ordering.sumOf { it.size } in EpRankingEngine.MIN_K..EpRankingEngine.MAX_COMPARISON_WIDTH

internal fun canonicalMergeKeys(redirects: MergeRedirectIndex): List<Pair<String, String>> =
    if (redirects.isEmpty) {
        emptyList()
    } else {
        redirects.redirects.entries
            .map { it.key to it.value }
            .sortedWith(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
    }

internal fun buildEpScoreKey(
    comparisons: List<ComparisonEntity>,
    redirects: MergeRedirectIndex,
): EpScoreKey =
    EpScoreKey(
        comparisons =
            comparisons.map { comp ->
                ComparisonFingerprint(
                    id = comp.id,
                    orderingJson = comp.orderingJson,
                    hlc = comp.hlc,
                )
            },
        merges = canonicalMergeKeys(redirects),
    )

internal suspend fun loadScopedComparisons(
    dao: RocheDao,
    collectionId: String,
    mergeRedirects: MergeRedirectIndex,
): List<ComparisonEntity> {
    val aliasIds = buildList {
        add(collectionId)
        for ((src, dst) in mergeRedirects.redirects) {
            if (mergeRedirects.resolve(dst) == collectionId) {
                add(src)
            }
        }
    }
    return if (aliasIds.size <= CATALOG_SQL_BIND_CHUNK_SIZE) {
        dao.getScopedComparisonsIn(aliasIds)
    } else {
        aliasIds
            .chunked(CATALOG_SQL_BIND_CHUNK_SIZE)
            .flatMap { dao.getScopedComparisonsIn(it) }
            .sortedWith(compareBy<ComparisonEntity> { it.ts }.thenBy { it.id })
    }
}
