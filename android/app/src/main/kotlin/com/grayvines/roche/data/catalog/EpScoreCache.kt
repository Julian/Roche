@file:Suppress("MagicNumber")

package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.formatUtcMillisIso
import com.grayvines.roche.core.parseIsoInstant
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

internal data class CachedScopeSnapshot(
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

internal class EpScopeCacheSlot {
    var scope: CachedScopeSnapshot? = null
        private set

    private var entry: CachedEpEntry? = null
    private var emptyStamp: EpScopeStamp? = null
    private var emptyMergeKeys: List<Pair<String, String>> = emptyList()

    val hasEntry: Boolean
        get() = entry != null

    fun validEntryForStamp(stamp: EpScopeStamp): CachedEpScores? {
        val curScope = scope ?: return null
        val curEntry = entry ?: return null
        return if (curScope.matchesStamp(stamp) && curEntry.key == curScope.key) {
            curEntry.result
        } else {
            null
        }
    }

    fun isEmptyForStamp(stamp: EpScopeStamp): Boolean = emptyStamp == stamp

    fun peekForStamp(stamp: EpScopeStamp): CachedEpScores? =
        validEntryForStamp(stamp) ?: if (isEmptyForStamp(stamp)) EMPTY_CACHED_EP_SCORES else null

    fun hasWarmForStamp(stamp: EpScopeStamp): Boolean =
        validEntryForStamp(stamp) != null || isEmptyForStamp(stamp)

    fun validEntryForCompStamp(
        stamp: EpScopeStamp,
        mergeKeys: List<Pair<String, String>>,
    ): CachedEpEntry? {
        val curScope = scope ?: return null
        val curEntry = entry ?: return null
        val matched =
            curScope.matchesCompStampAndMerges(stamp, mergeKeys) && curEntry.key == curScope.key
        if (!matched) return null
        if (isStampAtLeast(stamp, curScope.stamp)) {
            scope = curScope.copy(stamp = stamp)
        }
        return curEntry
    }

    fun matchesAndAdvanceEmpty(
        stamp: EpScopeStamp,
        mergeKeys: List<Pair<String, String>>,
    ): Boolean {
        val curEmpty = emptyStamp ?: return false
        val sameCompAndMerges =
            curEmpty.comparisonsStamp == stamp.comparisonsStamp && emptyMergeKeys == mergeKeys
        if (!sameCompAndMerges) return false
        if (isStampAtLeast(stamp, curEmpty)) {
            emptyStamp = stamp
        }
        return true
    }

    fun peekOrAdvanceWarm(
        stamp: EpScopeStamp,
        mergeKeys: List<Pair<String, String>>,
    ): CachedEpScores? =
        validEntryForCompStamp(stamp, mergeKeys)?.result
            ?: if (matchesAndAdvanceEmpty(stamp, mergeKeys)) EMPTY_CACHED_EP_SCORES else null

    fun refreshWarmStamp(
        stamp: EpScopeStamp,
        mergeKeys: List<Pair<String, String>>,
    ): Boolean = peekOrAdvanceWarm(stamp, mergeKeys) != null

    fun updateScopeStamp(expected: CachedScopeSnapshot, stamp: EpScopeStamp) {
        if (scope === expected && isStampAtLeast(stamp, expected.stamp)) {
            scope = expected.copy(stamp = stamp)
        }
    }

    fun commitScopeMonotonic(
        stamp: EpScopeStamp?,
        key: EpScoreKey,
        snapshot: ScopeOrderingsSnapshot,
    ) {
        if (isStampAtLeast(stamp, currentStamp())) {
            scope = CachedScopeSnapshot(stamp, key.merges, key, snapshot)
            emptyStamp = null
            emptyMergeKeys = emptyList()
        }
    }

    fun clearIfMonotonic(stamp: EpScopeStamp?, mergeKeys: List<Pair<String, String>>) {
        if (stamp == null || isStampAtLeast(stamp, currentStamp())) {
            scope = null
            entry = null
            emptyStamp = stamp
            emptyMergeKeys = if (stamp != null) mergeKeys else emptyList()
        }
    }

    fun tryHitByKey(key: EpScoreKey, stamp: EpScopeStamp?): CachedEpScores? {
        val cur = entry
        return if (cur != null && cur.key == key) {
            val curScope = scope
            if (curScope != null && curScope.canAdvanceStamp(stamp, key)) {
                scope = curScope.copy(stamp = stamp, mergeKeys = key.merges)
            }
            cur.result
        } else {
            null
        }
    }

    fun commitResult(
        key: EpScoreKey,
        stamp: EpScopeStamp?,
        snapshot: ScopeOrderingsSnapshot,
        computed: CachedEpScores,
    ): Pair<CachedEpScores, Boolean> {
        val cur = entry
        if (cur != null && cur.key == key) {
            val curScope = scope
            if (curScope != null && curScope.canAdvanceStamp(stamp, key)) {
                scope = curScope.copy(stamp = stamp, mergeKeys = key.merges)
            }
            return cur.result to true
        }
        val curScope = scope
        if (cur == null && curScope != null && curScope.key == key) {
            if (curScope.canAdvanceStamp(stamp, key)) {
                scope = curScope.copy(stamp = stamp, mergeKeys = key.merges)
            }
            entry = CachedEpEntry(key, computed)
            emptyStamp = null
            emptyMergeKeys = emptyList()
            return computed to false
        }
        if (stamp == null || isStampAtLeast(stamp, currentStamp())) {
            scope = CachedScopeSnapshot(stamp, key.merges, key, snapshot)
            entry = CachedEpEntry(key, computed)
            emptyStamp = null
            emptyMergeKeys = emptyList()
        }
        return computed to false
    }

    private fun currentStamp(): EpScopeStamp? = scope?.stamp ?: emptyStamp
}

internal class EpScoreCache(
    maxCachedComponents: Int = MAX_CACHED_EP_COMPONENTS,
    writeLock: DbWriteLock? = null,
    solveComponentFn: (EpRankingEngine.EpComponent) -> List<EpRankingEngine.Score>? =
        EpRankingEngine::solveEpComponent,
) {
    private val lock = Any()
    private val solver = EpComponentSolver(maxCachedComponents, writeLock, solveComponentFn)
    private val globalSlot = EpScopeCacheSlot()
    private val localSlots =
        object : LinkedHashMap<String, EpScopeCacheSlot>(INITIAL_SCOPE_MAP_CAP, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, EpScopeCacheSlot>?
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
                    cachedScopeCount = localSlots.values.count { it.hasEntry },
                    localRecomputesByScope = HashMap(localRecomputesByScope),
                    componentSolves = solver.componentSolves,
                )
            }

    fun peekCachedGlobalForStamp(stamp: EpScopeStamp): CachedEpScores? =
        synchronized(lock) { globalSlot.peekForStamp(stamp) }

    fun peekCachedLocalForStamp(
        scopeCollectionId: String,
        stamp: EpScopeStamp,
    ): CachedEpScores? = synchronized(lock) { localSlots[scopeCollectionId]?.peekForStamp(stamp) }

    fun tryAdvanceWarmGlobalStamp(
        stamp: EpScopeStamp,
        mergeKeys: List<Pair<String, String>>,
    ): CachedEpScores? = synchronized(lock) { globalSlot.peekOrAdvanceWarm(stamp, mergeKeys) }

    fun tryAdvanceWarmLocalStamp(
        scopeCollectionId: String,
        stamp: EpScopeStamp,
        mergeKeys: List<Pair<String, String>>,
    ): CachedEpScores? =
        synchronized(lock) { localSlots[scopeCollectionId]?.peekOrAdvanceWarm(stamp, mergeKeys) }

    /**
     * Pre-warms global EP scores outside any open Room transaction so cold launches solve on
     * [kotlinx.coroutines.Dispatchers.Default] and persist to `ep_component_cache` without holding
     * a SQLite transaction.
     */
    suspend fun prewarmGlobalFromDao(dao: RocheDao): Boolean {
        val quickStamp = readScopeStamp(dao)
        if (synchronized(lock) { globalSlot.hasWarmForStamp(quickStamp) }) return false
        val (txStamp, redirects) = readStampAndRedirects(dao)
        val mergeKeys = canonicalMergeKeys(redirects)
        if (synchronized(lock) { globalSlot.refreshWarmStamp(txStamp, mergeKeys) }) return false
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
        val warm =
            synchronized(lock) {
                localSlots[scopeCollectionId]?.hasWarmForStamp(quickStamp) == true
            }
        if (warm) return false
        val (txStamp, redirects) = readStampAndRedirects(dao)
        val mergeKeys = canonicalMergeKeys(redirects)
        val refreshed =
            synchronized(lock) {
                localSlots[scopeCollectionId]?.refreshWarmStamp(txStamp, mergeKeys) == true
            }
        if (refreshed) return false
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
        val existing = synchronized(lock) { globalSlot.scope }
        if (existing != null && existing.matchesStamp(quickStamp)) {
            return existing.snapshot
        }
        val (txStamp, redirects) =
            if (inTxRedirects != null) quickStamp to inTxRedirects else readStampAndRedirects(dao)
        val mergeKeys = canonicalMergeKeys(redirects)
        return if (existing != null && existing.matchesCompStampAndMerges(txStamp, mergeKeys)) {
            synchronized(lock) { globalSlot.updateScopeStamp(existing, txStamp) }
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
        val existing = synchronized(lock) { localSlots[scopeCollectionId]?.scope }
        if (existing != null && existing.matchesStamp(quickStamp)) {
            return existing.snapshot
        }
        val (txStamp, redirects) =
            if (inTxRedirects != null) quickStamp to inTxRedirects else readStampAndRedirects(dao)
        val mergeKeys = canonicalMergeKeys(redirects)
        return if (existing != null && existing.matchesCompStampAndMerges(txStamp, mergeKeys)) {
            synchronized(lock) {
                localSlots[scopeCollectionId]?.updateScopeStamp(existing, txStamp)
            }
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
        synchronized(lock) { localSlots.keys.retainAll(activeScopeIds) }
    }

    private fun getOrCreateLocalSlotLocked(scopeCollectionId: String): EpScopeCacheSlot =
        localSlots.getOrPut(scopeCollectionId) { EpScopeCacheSlot() }

    private fun rebuildGlobalScope(
        existing: CachedScopeSnapshot?,
        consistent: ConsistentScopeRead,
    ): ScopeOrderingsSnapshot {
        if (consistent.comparisons.isEmpty()) {
            val mergeKeys = canonicalMergeKeys(consistent.redirects)
            synchronized(lock) { globalSlot.clearIfMonotonic(consistent.stamp, mergeKeys) }
            return ScopeOrderingsSnapshot.EMPTY
        }
        val key = buildEpScoreKey(consistent.comparisons, consistent.redirects)
        val snapshot =
            if (existing != null && existing.key == key) {
                existing.snapshot
            } else {
                buildScopeSnapshot(consistent.comparisons, consistent.redirects)
            }
        synchronized(lock) { globalSlot.commitScopeMonotonic(consistent.stamp, key, snapshot) }
        return snapshot
    }

    private fun rebuildLocalScope(
        scopeCollectionId: String,
        existing: CachedScopeSnapshot?,
        consistent: ConsistentScopeRead,
    ): ScopeOrderingsSnapshot {
        if (consistent.comparisons.isEmpty()) {
            val mergeKeys = canonicalMergeKeys(consistent.redirects)
            clearLocalIfMonotonic(scopeCollectionId, consistent.stamp, mergeKeys)
            return ScopeOrderingsSnapshot.EMPTY
        }
        val key = buildEpScoreKey(consistent.comparisons, consistent.redirects)
        val snapshot =
            if (existing != null && existing.key == key) {
                existing.snapshot
            } else {
                buildScopeSnapshot(consistent.comparisons, consistent.redirects)
            }
        synchronized(lock) {
            getOrCreateLocalSlotLocked(scopeCollectionId)
                .commitScopeMonotonic(consistent.stamp, key, snapshot)
        }
        return snapshot
    }

    private fun clearLocalIfMonotonic(
        scopeCollectionId: String,
        stamp: EpScopeStamp?,
        mergeKeys: List<Pair<String, String>>,
    ) {
        synchronized(lock) {
            if (stamp == null) {
                localSlots.remove(scopeCollectionId)
            } else {
                getOrCreateLocalSlotLocked(scopeCollectionId).clearIfMonotonic(stamp, mergeKeys)
            }
        }
    }

    private fun tryHitGlobalByStamp(stamp: EpScopeStamp): CachedEpScores? =
        synchronized(lock) {
            globalSlot.validEntryForStamp(stamp)?.also { globalHits += 1 }
                ?: if (globalSlot.isEmptyForStamp(stamp)) EMPTY_CACHED_EP_SCORES else null
        }

    private fun tryHitGlobalByComparisonsStamp(
        stamp: EpScopeStamp,
        mergeKeys: List<Pair<String, String>>,
    ): CachedEpScores? =
        synchronized(lock) {
            globalSlot.validEntryForCompStamp(stamp, mergeKeys)?.result?.also { globalHits += 1 }
                ?: if (globalSlot.matchesAndAdvanceEmpty(stamp, mergeKeys)) {
                    EMPTY_CACHED_EP_SCORES
                } else {
                    null
                }
        }

    private fun tryHitLocalByStamp(
        scopeCollectionId: String,
        stamp: EpScopeStamp,
    ): CachedEpScores? =
        synchronized(lock) {
            val slot = localSlots[scopeCollectionId] ?: return null
            slot.validEntryForStamp(stamp)?.also { localHits += 1 }
                ?: if (slot.isEmptyForStamp(stamp)) EMPTY_CACHED_EP_SCORES else null
        }

    private fun tryHitLocalByComparisonsStamp(
        scopeCollectionId: String,
        stamp: EpScopeStamp,
        mergeKeys: List<Pair<String, String>>,
    ): CachedEpScores? =
        synchronized(lock) {
            val slot = localSlots[scopeCollectionId] ?: return null
            slot.validEntryForCompStamp(stamp, mergeKeys)?.result?.also { localHits += 1 }
                ?: if (slot.matchesAndAdvanceEmpty(stamp, mergeKeys)) {
                    EMPTY_CACHED_EP_SCORES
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
            globalSlot.tryHitByKey(key, stamp)?.also {
                if (countHit) globalHits += 1
            }
        }

    private fun tryHitLocalByKey(
        scopeCollectionId: String,
        key: EpScoreKey,
        stamp: EpScopeStamp?,
        countHit: Boolean = true,
    ): CachedEpScores? =
        synchronized(lock) {
            localSlots[scopeCollectionId]?.tryHitByKey(key, stamp)?.also {
                if (countHit) localHits += 1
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
            val mergeKeys = canonicalMergeKeys(redirects)
            synchronized(lock) { globalSlot.clearIfMonotonic(stamp, mergeKeys) }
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
            val (scores, wasHit) = globalSlot.commitResult(key, stamp, snapshot, computed)
            if (wasHit) {
                if (countHit) globalHits += 1
            } else {
                globalRecomputes += 1
            }
            scores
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
            clearLocalIfMonotonic(scopeCollectionId, stamp, canonicalMergeKeys(redirects))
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
            val slot = getOrCreateLocalSlotLocked(scopeCollectionId)
            val (scores, wasHit) = slot.commitResult(key, stamp, snapshot, computed)
            if (wasHit) {
                if (countHit) localHits += 1
            } else {
                localRecomputes += 1
                localRecomputesByScope[scopeCollectionId] =
                    (localRecomputesByScope[scopeCollectionId] ?: 0) + 1
            }
            scores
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

internal fun normalizeComparisonTsForSort(ts: String): String =
    parseIsoInstant(ts)?.let(::formatUtcMillisIso) ?: ts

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
            .sortedWith(
                compareBy<ComparisonEntity> { normalizeComparisonTsForSort(it.ts) }.thenBy { it.id }
            )
    }
}
