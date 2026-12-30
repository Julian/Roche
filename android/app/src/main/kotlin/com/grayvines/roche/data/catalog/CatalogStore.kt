@file:Suppress("TooManyFunctions")

package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.RocheDispatchers
import com.grayvines.roche.data.local.CatalogStampRow
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.followMergedIdInDao
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.ListStatusFilter
import com.grayvines.roche.ranking.EpRankingEngine
import com.grayvines.roche.ranking.RankClusterCandidate
import kotlin.random.Random
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

class CatalogStore
internal constructor(
    internal val database: RocheDatabase,
    private val seeder: CatalogSeeder,
    private val dao: RocheDao = database.dao(),
    private val mutationNotifier: LocalMutationNotifier = LocalMutationNotifier.NO_OP,
    private val localPeerIdProvider: suspend () -> String = { DEFAULT_LOCAL_HLC_NODE },
    private val dispatchers: RocheDispatchers = RocheDispatchers.Default,
) : CatalogSyncPort {
    override val writeLock: DbWriteLock
        get() = database.writeLock

    internal val epScoreCache = EpScoreCache(writeLock = database.writeLock)

    private val snapshotCache =
        CatalogSnapshotCache(
            dao = dao,
            epScoreCache = epScoreCache,
            ensureSystemSeeded = ::ensureSystemSeeded,
        )

    private val writeExecutor =
        CatalogWriteExecutor(
            dao = dao,
            writeLock = database.writeLock,
            ensureSystemSeeded = ::ensureSystemSeeded,
            resolveLocalPeerId = ::resolveLocalPeerId,
            notifyLocalMutation = ::notifyLocalMutation,
            dispatchers = dispatchers,
            drawRandomRemaining = ::drawRandomRemainingId,
        )

    internal val epWarmupRevision: StateFlow<Long>
        get() = snapshotCache.epWarmupRevision

    init {
        require(seeder.writeLock === database.writeLock) {
            "CatalogSeeder must share database.writeLock"
        }
    }

    internal val epCacheStats: EpScoreCacheStats
        get() = snapshotCache.epCacheStats

    internal val catalogSnapshotBuilds: Int
        get() = snapshotCache.catalogSnapshotBuilds

    internal val catalogTableReloads: Int
        get() = snapshotCache.catalogTableReloads

    internal val catalogSnapshotCacheHits: Int
        get() = snapshotCache.catalogSnapshotCacheHits

    constructor(
        database: RocheDatabase,
        random: Random = Random.Default,
        mutationNotifier: LocalMutationNotifier = LocalMutationNotifier.NO_OP,
        localPeerIdProvider: suspend () -> String = { DEFAULT_LOCAL_HLC_NODE },
    ) : this(
        database = database,
        dao = database.dao(),
        random = random,
        mutationNotifier = mutationNotifier,
        localPeerIdProvider = localPeerIdProvider,
    )

    internal constructor(
        database: RocheDatabase,
        dao: RocheDao,
        random: Random = Random.Default,
        mutationNotifier: LocalMutationNotifier = LocalMutationNotifier.NO_OP,
        localPeerIdProvider: suspend () -> String = { DEFAULT_LOCAL_HLC_NODE },
    ) : this(
        database = database,
        seeder =
            CatalogSeeder(
                dao = dao,
                writeLock = database.writeLock,
                localPeerIdProvider = { localPeerIdProvider().ifBlank { DEFAULT_LOCAL_HLC_NODE } },
                random = random,
            ),
        dao = dao,
        mutationNotifier = mutationNotifier,
        localPeerIdProvider = localPeerIdProvider,
    )

    suspend fun getSnapshot(): CatalogSnapshot =
        withContext(dispatchers.default) { snapshotCache.getOrBuildCatalogSnapshot() }

    suspend fun loadDiaryPage(
        status: ConsumptionStatus? = null,
        year: String? = null,
        kindFilter: DiaryKindFilter = DiaryKindFilter.DefaultNonSong,
        limit: Int = DEFAULT_DIARY_PAGE_SIZE,
        offset: Int = 0,
        globalTiers: GlobalTierIndex? = null,
    ): DiaryPageResult = runSeededRead {
        val tiers = globalTiers ?: snapshotCache.getOrBuildCatalogSnapshot().globalTiers
        loadDiaryPageInStoreDao(dao, status, year, kindFilter, limit, offset, tiers)
    }

    suspend fun loadDiaryLogSlice(
        status: ConsumptionStatus? = null,
        year: String? = null,
        kindFilter: DiaryKindFilter = DiaryKindFilter.DefaultNonSong,
        limit: Int = DEFAULT_DIARY_PAGE_SIZE,
        offset: Int = 0,
        globalTiers: GlobalTierIndex? = null,
    ): List<DiaryEntryItem> = runSeededRead {
        val tiers = globalTiers ?: snapshotCache.getOrBuildCatalogSnapshot().globalTiers
        loadDiaryLogSliceInStoreDao(dao, status, year, kindFilter, limit, offset, tiers)
    }

    suspend fun loadEntryDiaryLogs(
        entryId: String,
        limit: Int = DEFAULT_ENTRY_DETAIL_LOGS_LIMIT,
        offset: Int = 0,
        globalTiers: GlobalTierIndex? = null,
    ): EntryDiaryLogsResult = runSeededRead {
        loadEntryDiaryLogsInDao(dao, entryId, limit, offset) {
            globalTiers ?: snapshotCache.getOrBuildCatalogSnapshot().globalTiers
        }
    }

    suspend fun loadCollectionPage(
        collectionIdOrSlug: String,
        statusFilter: ListStatusFilter? = null,
        tierFilter: Char? = null,
        kindFilter: EntryKind? = null,
        kindFilters: Set<EntryKind> = emptySet(),
        limit: Int = DEFAULT_COLLECTION_PAGE_SIZE,
        offset: Int = 0,
    ): CatalogCollectionPageResult = runSeededRead {
        loadCollectionPageInStoreDao(
            dao = dao,
            epScoreCache = epScoreCache,
            collectionIdOrSlug = collectionIdOrSlug,
            statusFilter = statusFilter,
            tierFilter = tierFilter,
            kindFilter = kindFilter,
            kindFilters = kindFilters,
            limit = limit,
            offset = offset,
        )
    }

    suspend fun loadEntryDetail(
        entryId: String,
        previousEntryId: String? = null,
        globalTiers: GlobalTierIndex? = null,
    ): CatalogEntryDetailResult? = runSeededRead {
        val tiers = globalTiers ?: snapshotCache.getOrBuildCatalogSnapshot().globalTiers
        loadEntryDetailFromDao(dao, entryId, previousEntryId, tiers, epScoreCache)
    }

    suspend fun loadCatalogEntry(entryId: String): CatalogEntryItem? = runSeededRead {
        loadCatalogEntryFromDao(dao, entryId)
    }

    suspend fun searchCatalogEntries(
        rawQuery: String,
        includeWhenBlank: Boolean = false,
        limit: Int = DEFAULT_COLLECTION_PAGE_SIZE,
        globalTiers: GlobalTierIndex? = null,
    ): CatalogSearchPageResult = runSeededRead {
        val tiers = globalTiers ?: snapshotCache.getOrBuildCatalogSnapshot().globalTiers
        searchCatalogEntriesFromDao(dao, rawQuery, includeWhenBlank, limit, tiers)
    }

    suspend fun isEntryStarred(entryId: String): Boolean = runSeededRead {
        isEntryStarredInDao(dao, entryId)
    }

    suspend fun findWantCollectionsForEntry(entryId: String): List<String> = runSeededRead {
        findWantCollectionsForEntryInDao(dao, entryId)
    }

    suspend fun findMemberCollectionIds(entryId: String): Set<String> = runSeededRead {
        findMemberCollectionIdsInDao(dao, entryId)
    }

    suspend fun resolveProvisionalFocusRank(
        collectionIdOrSlug: String,
        focusEntryId: String,
        kindFilter: EntryKind? = null,
    ): ProvisionalFocusRank? = runSeededRead {
        resolveProvisionalFocusRankInStoreDao(
            dao,
            epScoreCache,
            collectionIdOrSlug,
            focusEntryId,
            kindFilter,
        )
    }

    suspend fun setCollectionGeneratorEnabled(
        collectionIdOrSlug: String,
        enabled: Boolean,
    ): CollectionDrawSnapshot? =
        setCollectionGeneratorEnabledInStore(
            writeExecutor,
            snapshotCache,
            collectionIdOrSlug,
            enabled,
        )

    suspend fun finishActiveDraw(
        collectionIdOrSlug: String,
        notes: String? = null,
    ): CollectionDrawStepResult =
        completeActiveDrawInStore(
            writeExecutor,
            snapshotCache,
            collectionIdOrSlug,
            ConsumptionStatus.CONSUMED,
            notes,
        )

    suspend fun abandonActiveDraw(
        collectionIdOrSlug: String,
        notes: String? = null,
    ): CollectionDrawStepResult =
        completeActiveDrawInStore(
            writeExecutor,
            snapshotCache,
            collectionIdOrSlug,
            ConsumptionStatus.ABANDONED,
            notes,
        )

    suspend fun upsertEntry(input: UpsertCatalogEntryInput, markDirty: Boolean = true): String =
        upsertEntryInStore(writeExecutor, input, markDirty)

    suspend fun updateEntry(entryId: String, input: UpdateCatalogEntryInput): CatalogEntryItem =
        updateEntryInStore(writeExecutor, entryId, input)

    suspend fun logEntry(
        input: UpsertCatalogEntryInput,
        status: ConsumptionStatus,
        notes: String? = null,
    ): String = logEntryInStore(writeExecutor, input, status, notes)

    suspend fun logExistingEntry(
        entryId: String,
        status: ConsumptionStatus,
        notes: String? = null,
    ): String? = logExistingEntryWithLogId(entryId, status, notes)?.first

    suspend fun logExistingEntryWithLogId(
        entryId: String,
        status: ConsumptionStatus,
        notes: String? = null,
    ): Pair<String, String>? =
        logExistingEntryWithLogIdInStore(writeExecutor, entryId, status, notes)

    suspend fun updateConsumptionLog(
        logId: String,
        status: ConsumptionStatus? = null,
        notes: String? = null,
        clearNotes: Boolean = false,
        tsIso: String? = null,
    ): Boolean = updateConsumptionLogInStore(writeExecutor, logId, status, notes, clearNotes, tsIso)

    suspend fun deleteConsumptionLog(logId: String): Boolean =
        deleteConsumptionLogInStore(writeExecutor, logId)

    suspend fun wantEntry(input: UpsertCatalogEntryInput): String =
        wantEntryInStore(writeExecutor, input)

    suspend fun wantExistingEntry(entryId: String): Pair<String, String>? =
        wantExistingEntryInStore(writeExecutor, entryId)

    suspend fun createCustomList(
        title: String,
        role: CollectionRole = CollectionRole.LIST,
    ): String = createCustomListInStore(writeExecutor, title, role)

    suspend fun renameCustomList(collectionId: String, newTitle: String): String =
        renameCustomListInStore(writeExecutor, collectionId, newTitle)

    suspend fun deleteCustomList(collectionId: String): String =
        deleteCustomListInStore(writeExecutor, collectionId)

    suspend fun addCollectionEntry(
        collectionIdOrSlug: String,
        entryId: String,
        position: Double? = null,
    ) = addCollectionEntryInStore(writeExecutor, collectionIdOrSlug, entryId, position)

    suspend fun addEntryToCollections(
        collectionIds: List<String>,
        entryId: String,
        ignoreMissingCollections: Boolean = false,
    ): List<String> =
        addEntryToCollectionsInStore(
            writeExecutor,
            collectionIds,
            entryId,
            ignoreMissingCollections,
        )

    suspend fun removeCollectionEntry(collectionIdOrSlug: String, entryId: String): Boolean =
        removeCollectionEntryInStore(writeExecutor, collectionIdOrSlug, entryId)

    suspend fun removeEntryFromCollections(
        collectionIds: List<String>,
        entryId: String,
    ): List<String> = removeEntryFromCollectionsInStore(writeExecutor, collectionIds, entryId)

    suspend fun moveCollectionEntry(
        fromCollectionIdOrSlug: String,
        toCollectionIdOrSlug: String,
        entryId: String,
    ): MoveCollectionEntryResult =
        moveCollectionEntryInStore(
            writeExecutor,
            fromCollectionIdOrSlug,
            toCollectionIdOrSlug,
            entryId,
        )

    suspend fun undoMoveCollectionEntry(
        fromCollectionId: String,
        toCollectionId: String,
        entryId: String,
        removeFromTarget: Boolean,
    ): Boolean =
        undoMoveCollectionEntryInStore(
            writeExecutor,
            fromCollectionId,
            toCollectionId,
            entryId,
            removeFromTarget,
        )

    suspend fun recordComparison(
        ordering: List<List<String>>,
        scopeCollectionId: String? = null,
    ): String = recordComparisonInStore(writeExecutor, ordering, scopeCollectionId)

    suspend fun deleteComparison(comparisonId: String): Boolean =
        deleteComparisonInStore(writeExecutor, comparisonId)

    internal suspend fun loadRankCandidatePoolSnapshot(
        collectionIdOrSlug: String,
        focusEntryId: String? = null,
        excludedSamplePadding: Int = 0,
        kindFilter: EntryKind? = null,
    ): RankCandidatePoolSnapshot? = runSeededRead {
        loadRankCandidatePoolSnapshotInStoreDao(
            dao,
            epScoreCache,
            collectionIdOrSlug,
            focusEntryId,
            excludedSamplePadding,
            kindFilter,
        )
    }

    internal fun selectClusterIdsFromSnapshot(
        snapshot: RankCandidatePoolSnapshot,
        query: RankClusterQuery,
    ): EpRankingEngine.SelectedCluster =
        selectClusterIdsFromSnapshot(snapshot = snapshot, query = query, random = seeder.random)

    internal suspend fun hydrateRankCandidates(
        winningIds: List<String>,
        priorityIds: List<String>,
        scores: Map<String, EpRankingEngine.Score>,
    ): List<RankClusterCandidate> =
        withContext(dispatchers.default) {
            hydrateRankCandidates(dao, winningIds, priorityIds, scores)
        }

    internal suspend fun refreshRankCandidates(
        candidates: List<RankClusterCandidate>
    ): List<RankClusterCandidate> {
        if (candidates.isEmpty()) return candidates
        val winningIds = candidates.map { it.entryId }
        val priorityIds = candidates.sortedBy { it.selectionPriority }.map { it.entryId }
        val scores = candidates.associate {
            it.entryId to EpRankingEngine.Score(mean = it.mean, variance = it.variance)
        }
        val refreshed = hydrateRankCandidates(winningIds, priorityIds, scores)
        return refreshed.ifEmpty { candidates }
    }

    suspend fun selectNextRankClusterWithReason(
        collectionIdOrSlug: String,
        focusEntryId: String? = null,
        roundIndex: Int = 0,
        forceRandomNext: Boolean = false,
        maxK: Int = EpRankingEngine.MAX_K_DEFAULT,
        excludedOpponentIds: Set<String> = emptySet(),
        minConfusability: Double = EpRankingEngine.MIN_CONFUSABILITY,
        unrestrictedRandomSeed: Boolean = false,
        focused: FocusedRankSessionConfig = FocusedRankSessionConfig(),
        kindFilter: EntryKind? = null,
    ): RankClusterSelection = runSeededRead {
        val query =
            RankClusterQuery(
                focusEntryId = focusEntryId,
                roundIndex = roundIndex,
                forceRandomNext = forceRandomNext,
                maxK = maxK,
                excludedOpponentIds = excludedOpponentIds,
                minConfusability = minConfusability,
                unrestrictedRandomSeed = unrestrictedRandomSeed,
                focused = focused,
                kindFilter = kindFilter,
            )
        selectNextRankClusterInStoreDao(dao, epScoreCache, collectionIdOrSlug, query, seeder.random)
    }

    suspend fun selectNextRankCluster(
        collectionIdOrSlug: String,
        focusEntryId: String? = null,
        roundIndex: Int = 0,
        forceRandomNext: Boolean = false,
        maxK: Int = EpRankingEngine.MAX_K_DEFAULT,
        excludedOpponentIds: Set<String> = emptySet(),
        minConfusability: Double = EpRankingEngine.MIN_CONFUSABILITY,
        unrestrictedRandomSeed: Boolean = false,
        focused: FocusedRankSessionConfig = FocusedRankSessionConfig(),
        kindFilter: EntryKind? = null,
    ): List<RankClusterCandidate> =
        selectNextRankClusterWithReason(
                collectionIdOrSlug = collectionIdOrSlug,
                focusEntryId = focusEntryId,
                roundIndex = roundIndex,
                forceRandomNext = forceRandomNext,
                maxK = maxK,
                excludedOpponentIds = excludedOpponentIds,
                minConfusability = minConfusability,
                unrestrictedRandomSeed = unrestrictedRandomSeed,
                focused = focused,
                kindFilter = kindFilter,
            )
            .candidates

    suspend fun resolveCollectionRankMeta(
        collectionIdOrSlug: String,
        includeMemberCount: Boolean = true,
        kindFilter: EntryKind? = null,
    ): CollectionRankMeta? = runSeededRead {
        resolveCollectionRankMetaInDao(
            dao,
            epScoreCache,
            collectionIdOrSlug,
            includeMemberCount,
            kindFilter,
        )
    }

    suspend fun resolveEntryKind(entryId: String): EntryKind? = runSeededRead {
        resolveEntryKindInDao(dao, entryId)
    }

    suspend fun resolveEntrySystemListSlug(entryId: String): String? = runSeededRead {
        resolveEntrySystemListSlugInDao(dao, entryId)
    }

    suspend fun resolveEntrySettlement(
        entryId: String,
        preferredCollectionIdOrSlug: String? = null,
        includeNeighbors: Boolean = true,
        kindFilter: EntryKind? = null,
    ): RankSettlementSummary? = runSeededRead {
        resolveEntrySettlementInStoreDao(
            dao,
            epScoreCache,
            entryId,
            preferredCollectionIdOrSlug,
            includeNeighbors,
            kindFilter,
        )
    }

    internal suspend fun resolveLocalPeerId(): String =
        localPeerIdProvider().ifBlank { DEFAULT_LOCAL_HLC_NODE }

    override suspend fun ensureSystemSeeded() = seeder.ensureSystemSeeded()

    override suspend fun drawRandomRemainingId(collectionId: String): String? =
        seeder.drawRandomRemainingId(collectionId)

    internal suspend fun logFeedItemCompletionInTx(
        itemId: String,
        nowIso: String,
        nodeId: String,
    ): String = logFeedItemCompletionInStoreTx(writeExecutor, itemId, nowIso, nodeId)

    internal suspend fun logCompletionIfUnloggedInTx(
        itemId: String,
        nowIso: String,
        nodeId: String,
    ): String? = logCompletionIfUnloggedInStoreTx(writeExecutor, itemId, nowIso, nodeId)

    internal fun notifyLocalMutation() {
        mutationNotifier.notifyLocalMutation()
    }

    internal suspend fun <T> withLockedDao(block: suspend (RocheDao) -> T): T =
        withContext(dispatchers.default) {
            writeLock.withLock {
                ensureSystemSeeded()
                block(dao)
            }
        }

    internal suspend fun followMergedId(entryId: String): String? =
        followMergedIdInDao(dao, entryId)

    internal suspend fun resolveDrawSnapshot(
        collectionId: String,
        entryId: String,
    ): CollectionDrawSnapshot? = snapshotCache.resolveDrawSnapshot(collectionId, entryId)

    internal fun hasWarmEpCache(): Boolean = snapshotCache.hasWarmEpCache()

    internal fun peekCachedGlobalTiers(catalogStamp: CatalogStampRow): GlobalTierIndex? =
        snapshotCache.peekCachedGlobalTiers(catalogStamp)

    internal suspend fun prewarmEpInBackgroundIfNeeded(): Boolean =
        snapshotCache.prewarmEpInBackgroundIfNeeded()

    internal suspend fun refreshWarmEpIfStale(includeWtr: Boolean) =
        snapshotCache.refreshWarmEpIfStale(includeWtr)

    internal suspend fun resolveWarmEpInTx(
        dao: RocheDao,
        catalogStamp: CatalogStampRow,
        includeWtr: Boolean,
    ): WarmEpTxResolution = snapshotCache.resolveWarmEpInTx(dao, catalogStamp, includeWtr)

    internal fun commitGlobalTiersMonotonic(stamp: GlobalTiersStamp, tiers: GlobalTierIndex) =
        snapshotCache.commitGlobalTiersMonotonic(stamp, tiers)

    internal suspend fun loadGlobalTiersFast(): GlobalTierIndex =
        snapshotCache.loadGlobalTiersFast()

    internal suspend fun getOrBuildCatalogSnapshot(): CatalogSnapshot =
        snapshotCache.getOrBuildCatalogSnapshot()

    private suspend inline fun <T> runSeededRead(crossinline block: suspend () -> T): T =
        withContext(dispatchers.default) {
            ensureSystemSeeded()
            block()
        }
}
