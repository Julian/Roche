package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.data.local.CatalogStampRow
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.model.EntryKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class CatalogSnapshotCache(
    private val dao: RocheDao,
    private val epScoreCache: EpScoreCache,
    private val ensureSystemSeeded: suspend () -> Unit,
) {
    private val snapshotCacheMutex = Mutex()
    private val globalTiersLock = Any()
    @Volatile private var cachedState: CachedCatalogState? = null
    @Volatile private var cachedGlobalTiers: CachedGlobalTiersState? = null
    private val _epWarmupRevision = MutableStateFlow(0L)
    internal val epWarmupRevision: StateFlow<Long> = _epWarmupRevision

    internal val epCacheStats: EpScoreCacheStats
        get() = epScoreCache.stats

    @Volatile
    internal var catalogSnapshotBuilds: Int = 0
        private set

    @Volatile
    internal var catalogTableReloads: Int = 0
        private set

    @Volatile
    internal var catalogSnapshotCacheHits: Int = 0
        private set

    internal fun hasWarmEpCache(): Boolean =
        _epWarmupRevision.value > 0L || cachedGlobalTiers != null || cachedState != null

    internal fun peekCachedGlobalTiers(catalogStamp: CatalogStampRow): GlobalTierIndex? {
        val fromOverview = cachedState?.takeIf { it.stamp == catalogStamp }?.snapshot?.globalTiers
        return fromOverview
            ?: cachedGlobalTiers?.takeIf { it.stamp == catalogStamp.toGlobalTiersStamp() }?.tiers
    }

    internal fun peekCachedLocalEp(
        scopeCollectionId: String,
        catalogStamp: CatalogStampRow,
    ): CachedEpScores? =
        epScoreCache.peekCachedLocalForStamp(
            scopeCollectionId = scopeCollectionId,
            stamp =
                EpScopeStamp(
                    comparisonsStamp = catalogStamp.comparisonsStamp,
                    entriesStamp = catalogStamp.entriesStamp,
                ),
        )

    internal suspend fun prewarmEpInBackgroundIfNeeded(): Boolean {
        ensureSystemSeeded()
        val globalWarmed = epScoreCache.prewarmGlobalFromDao(dao)
        var wantWarmed = epScoreCache.prewarmLocalFromDao(dao, WANT_TO_READ_COLLECTION_ID)
        val stamp = dao.getCatalogStamp()
        if (peekCachedLocalEp(WANT_TO_READ_COLLECTION_ID, stamp) == null) {
            wantWarmed =
                epScoreCache.prewarmLocalFromDao(dao, WANT_TO_READ_COLLECTION_ID) || wantWarmed
        }
        val tiersUpdated =
            if (peekCachedGlobalTiers(stamp) == null) {
                resolveAndCacheGlobalTiers()
                true
            } else {
                false
            }
        val updated = globalWarmed || wantWarmed || tiersUpdated
        if (updated) {
            _epWarmupRevision.update { it + 1L }
        }
        return updated
    }

    internal suspend fun refreshWarmEpIfStale(includeWtr: Boolean) {
        if (!hasWarmEpCache()) return
        val stamp = dao.getCatalogStamp()
        val needsTiers = peekCachedGlobalTiers(stamp) == null
        val needsWtr = includeWtr && peekCachedLocalEp(WANT_TO_READ_COLLECTION_ID, stamp) == null
        if (!needsTiers && !needsWtr) return
        val globalSolved = if (needsTiers) epScoreCache.prewarmGlobalFromDao(dao) else false
        val wantSolved =
            if (needsWtr) {
                epScoreCache.prewarmLocalFromDao(dao, WANT_TO_READ_COLLECTION_ID)
            } else {
                false
            }
        val postStamp = dao.getCatalogStamp()
        if (peekCachedGlobalTiers(postStamp) == null) {
            resolveAndCacheGlobalTiers()
        }
        if (globalSolved || wantSolved) {
            _epWarmupRevision.update { it + 1L }
        }
    }

    internal suspend fun resolveWarmEpInTx(
        dao: RocheDao,
        catalogStamp: CatalogStampRow,
        includeWtr: Boolean,
    ): WarmEpTxResolution {
        val initialTiers = peekCachedGlobalTiers(catalogStamp)
        val initialWtr =
            if (includeWtr) peekCachedLocalEp(WANT_TO_READ_COLLECTION_ID, catalogStamp) else null
        val missingTiers = initialTiers == null
        val missingWtr = includeWtr && initialWtr == null
        if (!missingTiers && !missingWtr || !hasWarmEpCache()) {
            return WarmEpTxResolution(
                globalTiers = initialTiers ?: GlobalTierIndex(),
                wtrEp = initialWtr,
                needsOutOfTxRefresh = false,
            )
        }
        val epStamp =
            EpScopeStamp(
                comparisonsStamp = catalogStamp.comparisonsStamp,
                entriesStamp = catalogStamp.entriesStamp,
            )
        val mergeKeys = canonicalMergeKeys(MergeRedirectIndex.load(dao))
        val wtrEp =
            if (missingWtr) {
                epScoreCache.tryAdvanceWarmLocalStamp(
                    WANT_TO_READ_COLLECTION_ID,
                    epStamp,
                    mergeKeys,
                )
            } else {
                initialWtr
            }
        val tiers =
            if (missingTiers) {
                resolveWarmGlobalTiersInTx(dao, catalogStamp, epStamp, mergeKeys)
            } else {
                initialTiers
            }
        val stillMissing = tiers == null || includeWtr && wtrEp == null
        return WarmEpTxResolution(
            globalTiers = tiers ?: GlobalTierIndex(),
            wtrEp = wtrEp,
            needsOutOfTxRefresh = stillMissing,
        )
    }

    internal fun commitGlobalTiersMonotonic(stamp: GlobalTiersStamp, tiers: GlobalTierIndex) {
        synchronized(globalTiersLock) {
            val existing = cachedGlobalTiers?.stamp
            if (isGlobalTiersStampAtLeast(stamp, existing)) {
                cachedGlobalTiers = CachedGlobalTiersState(stamp, tiers)
            }
        }
    }

    internal suspend fun loadGlobalTiersFast(): GlobalTierIndex {
        val currentStamp = dao.getCatalogStamp()
        return peekCachedGlobalTiers(currentStamp) ?: resolveAndCacheGlobalTiers()
    }

    internal suspend fun resolveDrawSnapshot(
        collectionId: String,
        entryId: String,
    ): CollectionDrawSnapshot? {
        val snap = getOrBuildCatalogSnapshot()
        return snap.generatorFor(collectionId)?.currentDraw?.takeIf { it.entryId == entryId }
    }

    internal suspend fun getOrBuildCatalogSnapshot(): CatalogSnapshot {
        ensureSystemSeeded()
        return snapshotCacheMutex.withLock {
            prewarmGlobalEpIfNeededLocked()
            commitOverviewSnapshotLocked(
                dao.executeInReadTransaction { resolveOverviewInTxLocked(dao.getCatalogStamp()) }
            )
        }
    }

    private suspend fun resolveOverviewInTxLocked(
        currentStamp: CatalogStampRow
    ): ResolvedOverviewSnapshot {
        val existing = cachedState
        return if (existing != null && existing.stamp == currentStamp) {
            ResolvedOverviewSnapshot(
                stamp = currentStamp,
                snapshot = existing.snapshot,
                rebuilt = false,
            )
        } else {
            ResolvedOverviewSnapshot(
                stamp = currentStamp,
                snapshot = loadCatalogOverviewSnapshot(dao, epScoreCache),
                rebuilt = true,
            )
        }
    }

    private fun commitOverviewSnapshotLocked(resolved: ResolvedOverviewSnapshot): CatalogSnapshot {
        if (resolved.rebuilt) {
            catalogTableReloads += 1
            catalogSnapshotBuilds += 1
            cachedState = CachedCatalogState(resolved.stamp, resolved.snapshot)
            commitGlobalTiersMonotonic(
                resolved.stamp.toGlobalTiersStamp(),
                resolved.snapshot.globalTiers,
            )
        } else {
            catalogSnapshotCacheHits += 1
        }
        return resolved.snapshot
    }

    private suspend fun resolveWarmGlobalTiersInTx(
        dao: RocheDao,
        catalogStamp: CatalogStampRow,
        epStamp: EpScopeStamp,
        mergeKeys: List<Pair<String, String>>,
    ): GlobalTierIndex? {
        val globalScores = epScoreCache.tryAdvanceWarmGlobalStamp(epStamp, mergeKeys) ?: return null
        val computed = computeGlobalTiersFromScores(dao, globalScores)
        commitGlobalTiersMonotonic(catalogStamp.toGlobalTiersStamp(), computed)
        return computed
    }

    private suspend fun resolveAndCacheGlobalTiers(): GlobalTierIndex {
        val resolved = epScoreCache.resolveGlobalFromDao(dao, persistToSqlite = true)
        val (txStamp, tiers, aligned) =
            dao.executeInReadTransaction {
                val txStamp = dao.getCatalogStamp()
                val txEpStamp =
                    EpScopeStamp(
                        comparisonsStamp = txStamp.comparisonsStamp,
                        entriesStamp = txStamp.entriesStamp,
                    )
                val validScores =
                    epScoreCache.peekCachedGlobalForStamp(txEpStamp)
                        ?: epScoreCache.tryAdvanceWarmGlobalStamp(
                            txEpStamp,
                            canonicalMergeKeys(MergeRedirectIndex.load(dao)),
                        )
                val computed = computeGlobalTiersFromScores(dao, validScores ?: resolved)
                Triple(txStamp, computed, validScores != null)
            }
        if (aligned) {
            commitGlobalTiersMonotonic(txStamp.toGlobalTiersStamp(), tiers)
        }
        return tiers
    }

    private suspend fun prewarmGlobalEpIfNeededLocked() {
        val currentStamp = dao.getCatalogStamp()
        val existing = cachedState
        if (existing != null && existing.stamp == currentStamp) return
        val globalWarmed = epScoreCache.prewarmGlobalFromDao(dao)
        val wantWarmed = epScoreCache.prewarmLocalFromDao(dao, WANT_TO_READ_COLLECTION_ID)
        if (globalWarmed || wantWarmed) {
            _epWarmupRevision.update { it + 1L }
        }
    }
}

private data class ResolvedOverviewSnapshot(
    val stamp: CatalogStampRow,
    val snapshot: CatalogSnapshot,
    val rebuilt: Boolean,
)

internal data class CachedCatalogState(
    val stamp: CatalogStampRow,
    val snapshot: CatalogSnapshot,
)

internal data class GlobalTiersStamp(
    val entriesStamp: Long,
    val logsStamp: Long,
    val membersStamp: Long,
    val comparisonsStamp: Long,
)

internal data class WarmEpTxResolution(
    val globalTiers: GlobalTierIndex,
    val wtrEp: CachedEpScores?,
    val needsOutOfTxRefresh: Boolean,
)

internal data class CachedGlobalTiersState(
    val stamp: GlobalTiersStamp,
    val tiers: GlobalTierIndex,
)

internal fun isGlobalTiersStampAtLeast(
    candidate: GlobalTiersStamp,
    existing: GlobalTiersStamp?,
): Boolean =
    existing == null ||
        candidate.entriesStamp >= existing.entriesStamp &&
            candidate.logsStamp >= existing.logsStamp &&
            candidate.membersStamp >= existing.membersStamp &&
            candidate.comparisonsStamp >= existing.comparisonsStamp

internal fun CatalogStampRow.toGlobalTiersStamp(): GlobalTiersStamp =
    GlobalTiersStamp(
        entriesStamp = entriesStamp,
        logsStamp = logsStamp,
        membersStamp = membersStamp,
        comparisonsStamp = comparisonsStamp,
    )

internal suspend fun computeGlobalTiersFromScores(
    dao: RocheDao,
    resolved: CachedEpScores,
): GlobalTierIndex {
    if (resolved.scores.isEmpty()) return GlobalTierIndex()
    val globalComparedJson = encodeOptionalSqlJsonArray(resolved.scores.keys.toList())
    val engagedCountByKind = buildMap {
        for (row in dao.getEngagedEntryCountsByKind(globalComparedJson)) {
            val kind = EntryKind.fromWireValue(row.kind)
            put(kind, (this[kind] ?: 0) + row.count)
        }
    }
    val comparedByKind = loadComparedEntriesByKind(dao, resolved.scores.keys)
    return computeGlobalTierIndex(
        consumedCountByKind = engagedCountByKind,
        comparedConsumedByKind = comparedByKind,
        globalScores = resolved.scores,
        globalOrderings = resolved.orderings,
    )
}
