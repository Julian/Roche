@file:Suppress("TooManyFunctions", "LargeClass")

package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.PROTECTED_SYSTEM_COLLECTION_IDS
import com.grayvines.roche.core.RocheDispatchers
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_GENERATOR
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COMPARISON
import com.grayvines.roche.core.TOMBSTONE_ENTITY_CONSUMPTION_LOG
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.canonicalOrderingJson
import com.grayvines.roche.core.deriveCollectionIdentity
import com.grayvines.roche.core.deterministicComparisonId
import com.grayvines.roche.core.formatUtcMillisIso
import com.grayvines.roche.data.local.CatalogStampRow
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.deleteEntryCascade
import com.grayvines.roche.data.local.deleteMemberWithTombstoneInTx
import com.grayvines.roche.data.local.followMergedIdInDao
import com.grayvines.roche.data.local.immutableReason
import com.grayvines.roche.data.local.isDynamic
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.ListStatusFilter
import com.grayvines.roche.ranking.EpRankingEngine
import com.grayvines.roche.ranking.RankClusterCandidate
import java.time.Instant
import java.util.Locale
import kotlin.random.Random
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

    private val mutationMutex: DbWriteLock
        get() = database.writeLock

    private val snapshotCacheMutex = Mutex()
    private val globalTiersLock = Any()
    internal val epScoreCache = EpScoreCache(writeLock = database.writeLock)
    @Volatile private var cachedState: CachedCatalogState? = null
    @Volatile private var cachedGlobalTiers: CachedGlobalTiersState? = null
    private val _epWarmupRevision = kotlinx.coroutines.flow.MutableStateFlow(0L)
    internal val epWarmupRevision: kotlinx.coroutines.flow.StateFlow<Long> = _epWarmupRevision

    init {
        require(seeder.writeLock === database.writeLock) {
            "CatalogSeeder must share database.writeLock"
        }
    }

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
        withContext(dispatchers.default) { getOrBuildCatalogSnapshot() }

    suspend fun loadDiaryPage(
        status: ConsumptionStatus? = null,
        year: String? = null,
        kindFilter: DiaryKindFilter = DiaryKindFilter.DefaultNonSong,
        limit: Int = DEFAULT_DIARY_PAGE_SIZE,
        offset: Int = 0,
        globalTiers: GlobalTierIndex? = null,
    ): DiaryPageResult =
        withContext(dispatchers.default) {
            ensureSystemSeeded()
            val tiers = globalTiers ?: getOrBuildCatalogSnapshot().globalTiers
            val safeLimit = limit.coerceAtLeast(1)
            val safeOffset = offset.coerceAtLeast(0)
            dao.executeInReadTransaction {
                loadDiaryPageFromDao(
                    dao = dao,
                    status = status,
                    year = year,
                    kindFilter = kindFilter,
                    limit = safeLimit,
                    offset = safeOffset,
                    tiers = tiers,
                )
            }
        }

    suspend fun loadDiaryLogSlice(
        status: ConsumptionStatus? = null,
        year: String? = null,
        kindFilter: DiaryKindFilter = DiaryKindFilter.DefaultNonSong,
        limit: Int = DEFAULT_DIARY_PAGE_SIZE,
        offset: Int = 0,
        globalTiers: GlobalTierIndex? = null,
    ): List<DiaryEntryItem> =
        withContext(dispatchers.default) {
            ensureSystemSeeded()
            val tiers = globalTiers ?: getOrBuildCatalogSnapshot().globalTiers
            val safeLimit = limit.coerceAtLeast(1)
            val safeOffset = offset.coerceAtLeast(0)
            loadDiaryLogSliceFromDao(
                dao = dao,
                status = status,
                year = year,
                kindFilter = kindFilter,
                limit = safeLimit,
                offset = safeOffset,
                tiers = tiers,
            )
        }

    suspend fun loadEntryDiaryLogs(
        entryId: String,
        limit: Int = DEFAULT_ENTRY_DETAIL_LOGS_LIMIT,
        offset: Int = 0,
        globalTiers: GlobalTierIndex? = null,
    ): EntryDiaryLogsResult =
        withContext(dispatchers.default) {
            ensureSystemSeeded()
            val resolvedId = followMergedId(entryId) ?: entryId.trim()
            if (resolvedId.isEmpty()) {
                EntryDiaryLogsResult(entryId = resolvedId)
            } else {
                val tiers = globalTiers ?: getOrBuildCatalogSnapshot().globalTiers
                val safeLimit = limit.coerceAtLeast(1)
                val safeOffset = offset.coerceAtLeast(0)
                dao.executeInReadTransaction {
                    val totalCount = dao.countDiaryLogsForEntry(resolvedId)
                    val rows = dao.getDiaryLogsForEntry(resolvedId, safeLimit, safeOffset)
                    EntryDiaryLogsResult(
                        entryId = resolvedId,
                        logs = rows.map { toDiaryEntryItem(it, tiers) },
                        totalCount = totalCount,
                        hasMore = safeOffset + rows.size < totalCount,
                    )
                }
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
    ): CatalogCollectionPageResult =
        withContext(dispatchers.default) {
            ensureSystemSeeded()
            val spec = resolveCollectionSpec(collectionIdOrSlug)
            if (spec == null) {
                CatalogCollectionPageResult(collectionId = collectionIdOrSlug)
            } else {
                loadCollectionPageFromDao(
                    dao = dao,
                    spec = spec,
                    epScoreCache = epScoreCache,
                    statusFilter = statusFilter,
                    tierFilter = tierFilter,
                    kindFilter = kindFilter,
                    kindFilters = kindFilters,
                    limit = limit,
                    offset = offset,
                )
            }
        }

    suspend fun loadEntryDetail(
        entryId: String,
        previousEntryId: String? = null,
        globalTiers: GlobalTierIndex? = null,
    ): CatalogEntryDetailResult? =
        withContext(dispatchers.default) {
            ensureSystemSeeded()
            val tiers = globalTiers ?: getOrBuildCatalogSnapshot().globalTiers
            loadEntryDetailFromDao(
                dao = dao,
                entryId = entryId,
                previousEntryId = previousEntryId,
                globalTiers = tiers,
                epScoreCache = epScoreCache,
            )
        }

    suspend fun loadCatalogEntry(entryId: String): CatalogEntryItem? =
        withContext(dispatchers.default) {
            ensureSystemSeeded()
            loadCatalogEntryFromDao(dao, entryId)
        }

    suspend fun searchCatalogEntries(
        rawQuery: String,
        includeWhenBlank: Boolean = false,
        limit: Int = DEFAULT_COLLECTION_PAGE_SIZE,
        globalTiers: GlobalTierIndex? = null,
    ): CatalogSearchPageResult =
        withContext(dispatchers.default) {
            ensureSystemSeeded()
            val tiers = globalTiers ?: getOrBuildCatalogSnapshot().globalTiers
            searchCatalogEntriesFromDao(
                dao = dao,
                rawQuery = rawQuery,
                includeWhenBlank = includeWhenBlank,
                limit = limit,
                globalTiers = tiers,
            )
        }

    suspend fun isEntryStarred(entryId: String): Boolean =
        withContext(dispatchers.default) {
            ensureSystemSeeded()
            val resolved = followMergedId(entryId) ?: entryId.trim()
            resolved.isNotEmpty() &&
                dao.hasCollectionMembership(STARRED_COLLECTION_ID, resolved) > 0
        }

    suspend fun findWantCollectionsForEntry(entryId: String): List<String> =
        withContext(dispatchers.default) {
            ensureSystemSeeded()
            val resolved = followMergedId(entryId) ?: entryId.trim()
            val memberCols =
                if (resolved.isEmpty()) {
                    emptyList()
                } else {
                    dao.getCollectionEntriesForEntry(resolved).map { it.collectionId }.distinct()
                }
            if (memberCols.isEmpty()) {
                emptyList()
            } else {
                val specsById = dao.getAllCollectionSpecs().associateBy { it.collectionId }
                memberCols.filter { colId ->
                    colId == WANT_TO_READ_COLLECTION_ID ||
                        CollectionRole.fromWireValue(specsById[colId]?.role) == CollectionRole.WANT
                }
            }
        }

    suspend fun resolveProvisionalFocusRank(
        collectionIdOrSlug: String,
        focusEntryId: String,
    ): ProvisionalFocusRank? =
        withContext(dispatchers.default) {
            resolveEntrySettlement(
                    entryId = focusEntryId,
                    preferredCollectionIdOrSlug = collectionIdOrSlug,
                    includeNeighbors = false,
                )
                ?.takeIf { it.isCompared }
                ?.let { settlement ->
                    ProvisionalFocusRank(
                        rank = settlement.rank,
                        totalCount = settlement.totalCount,
                        tier = settlement.tier,
                        comparedCount = settlement.comparedCount,
                        isCompared = settlement.isCompared,
                    )
                }
        }

    internal suspend fun resolveLocalPeerId(): String =
        localPeerIdProvider().ifBlank { DEFAULT_LOCAL_HLC_NODE }

    override suspend fun ensureSystemSeeded() = seeder.ensureSystemSeeded()

    private suspend fun <T> runCatalogWrite(
        shouldNotify: (T) -> Boolean = { true },
        block: suspend () -> T,
    ): T =
        withContext(dispatchers.default) {
            val result = mutationMutex.withLock {
                ensureSystemSeeded()
                block()
            }
            if (shouldNotify(result)) {
                notifyLocalMutation()
            }
            result
        }

    private suspend fun <T> executeWriteTxLocked(block: suspend (CatalogWriteTxContext) -> T): T {
        val now = Instant.now()
        val ctx =
            CatalogWriteTxContext(
                now = now,
                nowIso = formatUtcMillisIso(now),
                nodeId = resolveLocalPeerId(),
            )
        return dao.executeInTransaction { block(ctx) }
    }

    private suspend fun <T> runCatalogWriteTx(
        shouldNotify: (T) -> Boolean = { true },
        block: suspend (CatalogWriteTxContext) -> T,
    ): T = runCatalogWrite(shouldNotify = shouldNotify) { executeWriteTxLocked(block) }

    private suspend fun upsertTombstoneInTx(
        entityType: String,
        naturalKey: String,
        nowIso: String,
        hlc: String,
    ) {
        dao.upsertTombstone(
            TombstoneEntity(
                entityType = entityType,
                naturalKey = naturalKey,
                deletedAt = nowIso,
                hlc = hlc,
                isLocalDirty = true,
            )
        )
    }

    private suspend fun addCollectionMemberInTx(
        spec: CollectionSpecEntity,
        entryId: String,
        ctx: CatalogWriteTxContext,
        position: Double? = null,
    ) {
        addCollectionMemberInDao(
            dao = dao,
            spec = spec,
            entryId = entryId,
            position = position,
            nowIso = ctx.nowIso,
            markDirty = true,
            nodeId = ctx.nodeId,
        )
    }

    private suspend fun appendConsumptionAndAdvanceDrawsInTx(
        entryId: String,
        status: ConsumptionStatus,
        notes: String?,
        ctx: CatalogWriteTxContext,
    ): String {
        val logId =
            appendConsumptionInDao(
                dao = dao,
                entryId = entryId,
                status = status,
                notes = notes,
                tsIso = ctx.nowIso,
                nowIso = ctx.nowIso,
                markDirty = true,
                nodeId = ctx.nodeId,
            )
        advanceActiveDrawsLocked(entryId, status, ctx.nowIso, ctx.nodeId)
        return logId
    }

    private suspend fun deleteMemberWithTombstoneInTx(
        collectionId: String,
        entryId: String,
        ctx: CatalogWriteTxContext,
    ) {
        val hlc = PersistedHlcClock.tickInTx(dao, ctx.nodeId)
        dao.deleteMemberWithTombstoneInTx(
            collectionId = collectionId,
            entryId = entryId,
            nowIso = ctx.nowIso,
            hlc = hlc,
        )
    }

    private suspend fun deleteEntityWithTombstone(
        rawId: String,
        entityType: String,
        exists: suspend (String) -> Boolean,
        deleteInTx: suspend (String) -> Unit,
    ): Boolean {
        val cleanId = rawId.trim()
        if (cleanId.isEmpty()) return false
        return runCatalogWrite(shouldNotify = { it }) {
            if (!exists(cleanId)) {
                false
            } else {
                executeWriteTxLocked { ctx ->
                    val hlc = PersistedHlcClock.tickInTx(dao, ctx.nodeId)
                    deleteInTx(cleanId)
                    upsertTombstoneInTx(entityType, cleanId, ctx.nowIso, hlc)
                }
                true
            }
        }
    }

    suspend fun setCollectionGeneratorEnabled(
        collectionIdOrSlug: String,
        enabled: Boolean,
    ): CollectionDrawSnapshot? = runCatalogWrite {
        val spec =
            resolveEligibleGeneratorSpec(collectionIdOrSlug)
                ?: error("Collection '$collectionIdOrSlug' cannot use a generator")
        val drawnActiveId = executeWriteTxLocked { ctx ->
            val current = dao.getCollectionGenerator(spec.collectionId)
            var activeId =
                current?.currentEntryId?.takeIf { it.isNotBlank() }?.let { followMergedId(it) }
            if (activeId != null && dao.countTerminalLogsForEntry(activeId) > 0) {
                activeId = null
            }
            val drawnAt =
                if (enabled && activeId == null) {
                    activeId = drawRandomRemainingId(spec.collectionId)
                    activeId?.let { ctx.nowIso }
                } else {
                    current?.drawnAt
                }
            val hlc = PersistedHlcClock.tickInTx(dao, ctx.nodeId)
            dao.deleteTombstone(TOMBSTONE_ENTITY_COLLECTION_GENERATOR, spec.collectionId)
            dao.upsertCollectionGenerator(
                CollectionGeneratorEntity(
                    collectionId = spec.collectionId,
                    enabled = enabled,
                    currentEntryId = activeId,
                    drawnAt = drawnAt,
                    updatedAt = ctx.nowIso,
                    hlc = hlc,
                    isLocalDirty = true,
                )
            )
            activeId
        }
        drawnActiveId?.takeIf { enabled }?.let { resolveDrawSnapshot(spec.collectionId, it) }
    }

    suspend fun finishActiveDraw(
        collectionIdOrSlug: String,
        notes: String? = null,
    ): CollectionDrawStepResult =
        completeActiveDraw(collectionIdOrSlug, status = ConsumptionStatus.CONSUMED, notes = notes)

    suspend fun abandonActiveDraw(
        collectionIdOrSlug: String,
        notes: String? = null,
    ): CollectionDrawStepResult =
        completeActiveDraw(collectionIdOrSlug, status = ConsumptionStatus.ABANDONED, notes = notes)

    private suspend fun completeActiveDraw(
        collectionIdOrSlug: String,
        status: ConsumptionStatus,
        notes: String?,
    ): CollectionDrawStepResult = runCatalogWrite {
        val spec =
            resolveEligibleGeneratorSpec(collectionIdOrSlug)
                ?: error("Collection '$collectionIdOrSlug' not found")
        val specTitle = lookupSpecTitle(spec)
        val gen =
            dao.getCollectionGenerator(spec.collectionId)
                ?: error("Generator not initialized for '$specTitle'")
        val verb = if (status == ConsumptionStatus.CONSUMED) "finish" else "abandon"
        val currentId =
            gen.currentEntryId?.takeIf { it.isNotBlank() }?.let { followMergedId(it) }
                ?: error("No active item to $verb in '$specTitle'")
        executeWriteTxLocked { ctx ->
            appendConsumptionAndAdvanceDrawsInTx(currentId, status, notes, ctx)
        }
        val nextId =
            dao.getCollectionGenerator(spec.collectionId)?.currentEntryId?.takeIf {
                it.isNotBlank()
            }
        CollectionDrawStepResult(
            entryId = currentId,
            collectionId = spec.collectionId,
            collectionTitle = specTitle,
            nextDraw = nextId?.let { resolveDrawSnapshot(spec.collectionId, it) },
        )
    }

    suspend fun upsertEntry(
        input: UpsertCatalogEntryInput,
        markDirty: Boolean = true,
    ): String =
        runCatalogWriteTx(shouldNotify = { markDirty }) { ctx ->
            upsertEntryInDao(
                dao = dao,
                input = input,
                nowIso = ctx.nowIso,
                markDirty = markDirty,
                nodeId = ctx.nodeId,
            )
        }

    suspend fun updateEntry(
        entryId: String,
        input: UpdateCatalogEntryInput,
    ): CatalogEntryItem = runCatalogWriteTx { ctx ->
        updateEntryInDao(
            dao = dao,
            entryId = entryId,
            input = input,
            nowIso = ctx.nowIso,
            nodeId = ctx.nodeId,
        )
    }

    suspend fun logEntry(
        input: UpsertCatalogEntryInput,
        status: ConsumptionStatus,
        notes: String? = null,
    ): String = runCatalogWriteTx { ctx ->
        val resolved =
            upsertEntryInDao(
                dao = dao,
                input = input,
                nowIso = ctx.nowIso,
                markDirty = true,
                nodeId = ctx.nodeId,
            )
        appendConsumptionAndAdvanceDrawsInTx(resolved, status, notes, ctx)
        resolved
    }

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
        runCatalogWrite(shouldNotify = { it != null }) {
            followMergedId(entryId)?.let { resolved ->
                executeWriteTxLocked { ctx ->
                    resolved to appendConsumptionAndAdvanceDrawsInTx(resolved, status, notes, ctx)
                }
            }
        }

    suspend fun updateConsumptionLog(
        logId: String,
        status: ConsumptionStatus? = null,
        notes: String? = null,
        clearNotes: Boolean = false,
        tsIso: String? = null,
    ): Boolean {
        val cleanId = logId.trim()
        if (cleanId.isEmpty()) return false
        return runCatalogWrite(shouldNotify = { it }) {
            val existing = dao.getConsumptionLogById(cleanId)
            if (existing == null) {
                false
            } else {
                val nextStatus = status ?: ConsumptionStatus.fromWireValue(existing.status)
                val nextNotes =
                    when {
                        clearNotes -> null
                        notes != null -> notes.trim().takeIf { it.isNotEmpty() }
                        else -> existing.notes
                    }
                val nextTs = tsIso?.trim()?.takeIf { it.isNotEmpty() } ?: existing.ts
                applyConsumptionLogUpdateLocked(existing, nextStatus, nextNotes, nextTs)
                true
            }
        }
    }

    private suspend fun applyConsumptionLogUpdateLocked(
        existing: ConsumptionLogEntity,
        nextStatus: ConsumptionStatus,
        nextNotes: String?,
        nextTs: String,
    ) {
        executeWriteTxLocked { ctx ->
            val hlc = PersistedHlcClock.tickInTx(dao, ctx.nodeId)
            dao.deleteTombstone(TOMBSTONE_ENTITY_CONSUMPTION_LOG, existing.id)
            dao.upsertConsumptionLog(
                existing.copy(
                    ts = nextTs,
                    status = nextStatus.wireValue,
                    notes = nextNotes,
                    hlc = hlc,
                    isLocalDirty = true,
                )
            )
            if (nextStatus == ConsumptionStatus.CONSUMED) {
                removeFromWantQueuesInDao(dao, existing.entryId, ctx.nowIso, ctx.nodeId)
                dao.getEntryStateById(existing.entryId)
                    ?.takeIf { it.readAt == null }
                    ?.let { st ->
                        dao.upsertEntryState(
                            st.copy(
                                readAt = nextTs,
                                interactionUpdatedAt = ctx.nowIso,
                                updatedAt = ctx.nowIso,
                                hlc = hlc,
                                isLocalDirty = true,
                            )
                        )
                    }
                engageParentArtistsInDao(
                    dao = dao,
                    entryId = existing.entryId,
                    tsIso = nextTs,
                    nowIso = ctx.nowIso,
                    markDirty = true,
                    nodeId = ctx.nodeId,
                )
            }
            if (
                nextStatus == ConsumptionStatus.CONSUMED ||
                    nextStatus == ConsumptionStatus.ABANDONED
            ) {
                advanceActiveDrawsLocked(existing.entryId, nextStatus, ctx.nowIso, ctx.nodeId)
            }
        }
    }

    suspend fun deleteConsumptionLog(logId: String): Boolean =
        deleteEntityWithTombstone(
            rawId = logId,
            entityType = TOMBSTONE_ENTITY_CONSUMPTION_LOG,
            exists = { dao.getConsumptionLogById(it) != null },
            deleteInTx = { dao.deleteConsumptionLogById(it) },
        )

    suspend fun wantEntry(
        input: UpsertCatalogEntryInput,
        targetQueueIdOrSlug: String? = null,
    ): String = runCatalogWriteTx { ctx ->
        val resolved =
            upsertEntryInDao(
                dao = dao,
                input = input,
                nowIso = ctx.nowIso,
                markDirty = true,
                nodeId = ctx.nodeId,
            )
        val queueSpec =
            ensureWantCollectionInDao(dao, input.kind, targetQueueIdOrSlug, ctx.nowIso, ctx.nodeId)
        addCollectionMemberInTx(queueSpec, resolved, ctx)
        resolved
    }

    suspend fun wantExistingEntry(
        entryId: String,
        overrideKind: EntryKind? = null,
    ): Pair<String, String>? =
        runCatalogWrite(shouldNotify = { it != null }) {
            val resolved = followMergedId(entryId) ?: entryId.trim()
            dao.getEntryById(resolved)?.let { existing ->
                val kind = overrideKind ?: EntryKind.fromWireValue(existing.kind)
                executeWriteTxLocked { ctx ->
                    val queueSpec =
                        ensureWantCollectionInDao(dao, kind, null, ctx.nowIso, ctx.nodeId)
                    addCollectionMemberInTx(queueSpec, resolved, ctx)
                    queueSpec.collectionId to lookupSpecTitle(queueSpec)
                }
            }
        }

    suspend fun createCustomList(
        title: String,
        role: CollectionRole = CollectionRole.LIST,
    ): String {
        var created = false
        return runCatalogWrite(shouldNotify = { created }) {
            val cleanTitle = title.trim()
            require(cleanTitle.isNotEmpty()) { "Collection title cannot be empty" }
            val derived =
                requireNotNull(deriveCollectionIdentity(cleanTitle, role.wireValue)) {
                    "Collection slug cannot be empty"
                }
            val existing = dao.getCollectionSpecBySlug(derived.slug)
            if (existing != null) {
                ensureReusableCustomCollectionLocked(existing, cleanTitle, role)
            } else {
                insertNewCustomCollectionLocked(
                    derived.collectionId,
                    cleanTitle,
                    derived.slug,
                    role,
                )
                created = true
                derived.collectionId
            }
        }
    }

    private suspend fun ensureReusableCustomCollectionLocked(
        existing: CollectionSpecEntity,
        cleanTitle: String,
        role: CollectionRole,
    ): String {
        require(
            !existing.isDynamic &&
                existing.role.equals(role.wireValue, ignoreCase = true) &&
                existing.collectionId != STARRED_COLLECTION_ID &&
                existing.collectionId != UP_NEXT_COLLECTION_ID
        ) {
            "\"$cleanTitle\" is a reserved list name"
        }
        if (dao.getEntryById(existing.collectionId) == null) {
            executeWriteTxLocked { ctx ->
                upsertCollectionEntryInTx(existing.collectionId, cleanTitle, ctx)
            }
        }
        return existing.collectionId
    }

    private suspend fun insertNewCustomCollectionLocked(
        newId: String,
        cleanTitle: String,
        slug: String,
        role: CollectionRole,
    ) {
        val newSpec = CollectionSpecEntity(collectionId = newId, slug = slug, role = role.wireValue)
        executeWriteTxLocked { ctx ->
            dao.deleteTombstone(TOMBSTONE_ENTITY_ENTRY, newId)
            upsertCollectionEntryInTx(newId, cleanTitle, ctx)
            dao.upsertCollectionSpec(newSpec)
            dao.insertEntryIdentifierIgnore(EntryIdentifierEntity("slug", slug, newId))
        }
    }

    private suspend fun upsertCollectionEntryInTx(
        collectionId: String,
        cleanTitle: String,
        ctx: CatalogWriteTxContext,
    ) {
        val hlc = PersistedHlcClock.tickInTx(dao, ctx.nodeId)
        dao.upsertEntry(
            EntryEntity(
                id = collectionId,
                kind = EntryKind.COLLECTION.wireValue,
                title = cleanTitle,
                createdAt = ctx.nowIso,
                updatedAt = ctx.nowIso,
                hlc = hlc,
                isLocalDirty = true,
            )
        )
    }

    suspend fun renameCustomList(collectionId: String, newTitle: String): String {
        val cleanTitle = newTitle.trim()
        require(cleanTitle.isNotEmpty()) { "List title cannot be empty" }
        return runCatalogWrite {
            val (spec, entry) = requireMutableCustomList(collectionId)
            executeWriteTxLocked { ctx ->
                val hlc = PersistedHlcClock.tickInTx(dao, ctx.nodeId)
                dao.upsertEntry(
                    entry.copy(
                        id = spec.collectionId,
                        title = cleanTitle,
                        updatedAt = ctx.nowIso,
                        hlc = hlc,
                        isLocalDirty = true,
                    )
                )
            }
            cleanTitle
        }
    }

    suspend fun deleteCustomList(collectionId: String): String = runCatalogWrite {
        val (spec, entry) = requireMutableCustomList(collectionId)
        executeWriteTxLocked { ctx ->
            val hlc = PersistedHlcClock.tickInTx(dao, ctx.nodeId)
            if (dao.getCollectionGenerator(spec.collectionId) != null) {
                dao.deleteCollectionGenerator(spec.collectionId)
                upsertTombstoneInTx(
                    TOMBSTONE_ENTITY_COLLECTION_GENERATOR,
                    spec.collectionId,
                    ctx.nowIso,
                    hlc,
                )
            }
            dao.deleteEntryCascade(spec.collectionId)
            upsertTombstoneInTx(TOMBSTONE_ENTITY_ENTRY, spec.collectionId, ctx.nowIso, hlc)
        }
        entry.title
    }

    private suspend fun requireMutableCustomList(
        collectionId: String
    ): Pair<CollectionSpecEntity, EntryEntity> {
        val spec = requireCollectionSpec(collectionId)
        require(
            spec.collectionId !in PROTECTED_SYSTEM_COLLECTION_IDS &&
                !spec.isDynamic &&
                spec.role.equals(CollectionRole.LIST.wireValue, ignoreCase = true)
        ) {
            "Built-in or dynamic lists cannot be modified"
        }
        val entry =
            requireNotNull(dao.getEntryById(spec.collectionId)) {
                "List not found: ${spec.collectionId}"
            }
        return spec to entry
    }

    suspend fun addCollectionEntry(
        collectionIdOrSlug: String,
        entryId: String,
        position: Double? = null,
    ) {
        runCatalogWrite {
            val spec = requireCollectionSpec(collectionIdOrSlug)
            val resolvedEntry = requireCatalogEntryId(entryId)
            addMembersToCollectionsLocked(listOf(spec), resolvedEntry, position)
        }
    }

    suspend fun addEntryToCollections(
        collectionIds: List<String>,
        entryId: String,
        ignoreMissingCollections: Boolean = false,
    ): List<String> {
        val distinctIds = collectionIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (distinctIds.isEmpty()) return emptyList()
        return runCatalogWrite(shouldNotify = { it.isNotEmpty() }) {
            val resolvedEntry = requireCatalogEntryId(entryId)
            val specs =
                distinctIds
                    .mapNotNull { colId ->
                        resolveCollectionSpec(colId)
                            ?: if (ignoreMissingCollections) {
                                null
                            } else {
                                error("Collection not found: $colId")
                            }
                    }
                    .distinctBy { it.collectionId }
            if (specs.isEmpty()) {
                emptyList()
            } else {
                addMembersToCollectionsLocked(specs, resolvedEntry)
                specs.map { it.collectionId }
            }
        }
    }

    private suspend fun addMembersToCollectionsLocked(
        specs: List<CollectionSpecEntity>,
        resolvedEntry: String,
        position: Double? = null,
    ) {
        executeWriteTxLocked { ctx ->
            for (spec in specs) {
                addCollectionMemberInTx(spec, resolvedEntry, ctx, position)
            }
        }
    }

    suspend fun removeCollectionEntry(
        collectionIdOrSlug: String,
        entryId: String,
    ): Boolean =
        runCatalogWrite(shouldNotify = { it }) {
            val spec = requireCollectionSpec(collectionIdOrSlug)
            val reason = spec.immutableReason()
            require(reason == null) {
                "Cannot manually modify entries of $reason collection '${lookupSpecTitle(spec)}'"
            }
            val resolvedEntry = followMergedId(entryId) ?: entryId.trim()
            removeMembersFromCollectionsLocked(listOf(spec), resolvedEntry).isNotEmpty()
        }

    private suspend fun resolveMutableSpecs(
        collectionIds: List<String>
    ): List<CollectionSpecEntity> = buildList {
        for (colId in collectionIds) {
            val spec = resolveCollectionSpec(colId) ?: continue
            require(spec.immutableReason() == null) {
                "Cannot manually modify entries of ${spec.immutableReason()} collection"
            }
            add(spec)
        }
    }

    suspend fun removeEntryFromCollections(
        collectionIds: List<String>,
        entryId: String,
    ): List<String> {
        val distinctIds = collectionIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (distinctIds.isEmpty()) return emptyList()
        return runCatalogWrite(shouldNotify = { it.isNotEmpty() }) {
            val resolvedEntry = followMergedId(entryId) ?: entryId.trim()
            val specs = resolveMutableSpecs(distinctIds)
            removeMembersFromCollectionsLocked(specs, resolvedEntry)
        }
    }

    private suspend fun removeMembersFromCollectionsLocked(
        specs: List<CollectionSpecEntity>,
        resolvedEntry: String,
    ): List<String> {
        val memberSpecs =
            specs
                .distinctBy { it.collectionId }
                .filter { dao.hasCollectionMembership(it.collectionId, resolvedEntry) > 0 }
        if (memberSpecs.isEmpty()) return emptyList()
        executeWriteTxLocked { ctx ->
            for (spec in memberSpecs) {
                deleteMemberWithTombstoneInTx(spec.collectionId, resolvedEntry, ctx)
            }
        }
        return memberSpecs.map { it.collectionId }
    }

    suspend fun findMemberCollectionIds(entryId: String): Set<String> =
        withContext(dispatchers.default) {
            ensureSystemSeeded()
            val resolved = followMergedId(entryId) ?: entryId.trim()
            if (resolved.isEmpty()) {
                emptySet()
            } else {
                dao.getCollectionEntriesForEntry(resolved).mapTo(HashSet()) { it.collectionId }
            }
        }

    suspend fun moveCollectionEntry(
        fromCollectionIdOrSlug: String,
        toCollectionIdOrSlug: String,
        entryId: String,
    ): MoveCollectionEntryResult =
        runCatalogWrite(shouldNotify = { it.removedFromSource || !it.alreadyInTarget }) {
            val specs = resolveMutableMoveSpecs(fromCollectionIdOrSlug, toCollectionIdOrSlug)
            val resolvedEntry = requireCatalogEntryId(entryId)
            executeMoveLocked(specs, resolvedEntry)
        }

    private suspend fun resolveMutableMoveSpecs(
        fromCollectionIdOrSlug: String,
        toCollectionIdOrSlug: String,
    ): MoveCollectionSpecs {
        val fromSpec = requireCollectionSpec(fromCollectionIdOrSlug)
        val toSpec = requireCollectionSpec(toCollectionIdOrSlug)
        val fromTitle = lookupSpecTitle(fromSpec)
        val toTitle = lookupSpecTitle(toSpec)
        require(fromSpec.collectionId != toSpec.collectionId) {
            "Source and destination lists must differ"
        }
        validateMovableListSpec(fromSpec, fromTitle)
        validateMovableListSpec(toSpec, toTitle)
        return MoveCollectionSpecs(fromSpec, fromTitle, toSpec, toTitle)
    }

    private suspend fun validateMovableListSpec(spec: CollectionSpecEntity, title: String) {
        val reason = spec.immutableReason()
        require(reason == null) {
            "Cannot manually modify entries of $reason collection '$title'"
        }
        require(
            spec.role.equals(CollectionRole.LIST.wireValue, ignoreCase = true) &&
                spec.collectionId != STARRED_COLLECTION_ID &&
                spec.collectionId != UP_NEXT_COLLECTION_ID
        ) {
            "Cannot move entries with reserved collection '$title'"
        }
        require(dao.getCollectionGenerator(spec.collectionId) == null) {
            "Cannot move entries with draw collection '$title'"
        }
    }

    private suspend fun executeMoveLocked(
        specs: MoveCollectionSpecs,
        resolvedEntry: String,
    ): MoveCollectionEntryResult = executeWriteTxLocked { ctx ->
        val hadSource = dao.hasCollectionMembership(specs.fromSpec.collectionId, resolvedEntry) > 0
        val hadTarget = dao.hasCollectionMembership(specs.toSpec.collectionId, resolvedEntry) > 0
        if (!hadTarget) {
            addCollectionMemberInTx(specs.toSpec, resolvedEntry, ctx)
        }
        if (hadSource) {
            deleteMemberWithTombstoneInTx(specs.fromSpec.collectionId, resolvedEntry, ctx)
        }
        MoveCollectionEntryResult(
            fromCollectionId = specs.fromSpec.collectionId,
            fromCollectionTitle = specs.fromTitle,
            toCollectionId = specs.toSpec.collectionId,
            toCollectionTitle = specs.toTitle,
            entryId = resolvedEntry,
            removedFromSource = hadSource,
            alreadyInTarget = hadTarget,
        )
    }

    suspend fun undoMoveCollectionEntry(
        fromCollectionId: String,
        toCollectionId: String,
        entryId: String,
        removeFromTarget: Boolean,
    ): Boolean =
        runCatalogWrite(shouldNotify = { it }) {
            val resolvedEntry = followMergedId(entryId)
            val fromSpec =
                resolveCollectionSpec(fromCollectionId)?.takeIf { it.immutableReason() == null }
            val toSpec =
                if (removeFromTarget) {
                    resolveCollectionSpec(toCollectionId)?.takeIf {
                        it.immutableReason() == null && it.collectionId != fromSpec?.collectionId
                    }
                } else {
                    null
                }
            if (fromSpec != null && resolvedEntry != null) {
                executeUndoMoveLocked(fromSpec, toSpec, resolvedEntry)
                true
            } else {
                false
            }
        }

    private suspend fun executeUndoMoveLocked(
        fromSpec: CollectionSpecEntity,
        toSpec: CollectionSpecEntity?,
        resolvedEntry: String,
    ) {
        executeWriteTxLocked { ctx ->
            if (dao.hasCollectionMembership(fromSpec.collectionId, resolvedEntry) == 0) {
                addCollectionMemberInTx(fromSpec, resolvedEntry, ctx)
            }
            if (
                toSpec != null &&
                    dao.hasCollectionMembership(toSpec.collectionId, resolvedEntry) > 0
            ) {
                deleteMemberWithTombstoneInTx(toSpec.collectionId, resolvedEntry, ctx)
            }
        }
    }

    suspend fun recordComparison(
        ordering: List<List<String>>,
        scopeCollectionId: String? = null,
    ): String = runCatalogWrite {
        EpRankingEngine.validateOrdering(ordering).getOrThrow()
        val resolvedGroups = ordering.map { group ->
            group.map { id -> followMergedId(id) ?: id.trim() }.distinct()
        }
        EpRankingEngine.validateOrdering(resolvedGroups).getOrThrow()
        val cleanScope = scopeCollectionId?.trim()?.takeIf { it.isNotEmpty() }
        executeWriteTxLocked { ctx ->
            val id =
                deterministicComparisonId(
                    scopeCollectionId = cleanScope,
                    tsMillis = ctx.now.toEpochMilli(),
                    ordering = resolvedGroups,
                )
            val hlc = PersistedHlcClock.tickInTx(dao, ctx.nodeId)
            dao.insertComparisonIgnore(
                ComparisonEntity(
                    id = id,
                    ts = ctx.nowIso,
                    scopeCollectionId = cleanScope,
                    orderingJson = canonicalOrderingJson(resolvedGroups),
                    createdAt = ctx.nowIso,
                    hlc = hlc,
                    isLocalDirty = true,
                )
            )
            id
        }
    }

    suspend fun deleteComparison(comparisonId: String): Boolean =
        deleteEntityWithTombstone(
            rawId = comparisonId,
            entityType = TOMBSTONE_ENTITY_COMPARISON,
            exists = { dao.getComparisonById(it) != null },
            deleteInTx = { dao.deleteComparisonById(it) },
        )

    internal suspend fun loadRankCandidatePoolSnapshot(
        collectionIdOrSlug: String,
        focusEntryId: String? = null,
        excludedSamplePadding: Int = 0,
    ): RankCandidatePoolSnapshot? =
        withContext(dispatchers.default) {
            ensureSystemSeeded()
            resolveCollectionSpec(collectionIdOrSlug)?.let { spec ->
                loadRankCandidatePoolSnapshot(
                    dao = dao,
                    spec = spec,
                    epScoreCache = epScoreCache,
                    focusEntryId = focusEntryId,
                    excludedSamplePadding = excludedSamplePadding,
                )
            }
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
            hydrateRankCandidates(
                dao = dao,
                winningIds = winningIds,
                priorityIds = priorityIds,
                scores = scores,
            )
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
    ): RankClusterSelection =
        withContext(dispatchers.default) {
            ensureSystemSeeded()
            val spec = resolveCollectionSpec(collectionIdOrSlug)
            if (spec == null) {
                RankClusterSelection(emptyList(), null)
            } else {
                selectNextRankClusterFromDao(
                    dao = dao,
                    spec = spec,
                    epScoreCache = epScoreCache,
                    query =
                        RankClusterQuery(
                            focusEntryId = focusEntryId,
                            roundIndex = roundIndex,
                            forceRandomNext = forceRandomNext,
                            maxK = maxK,
                            excludedOpponentIds = excludedOpponentIds,
                            minConfusability = minConfusability,
                            unrestrictedRandomSeed = unrestrictedRandomSeed,
                            focused = focused,
                        ),
                    random = seeder.random,
                )
            }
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
            )
            .candidates

    suspend fun resolveCollectionRankMeta(
        collectionIdOrSlug: String,
        includeMemberCount: Boolean = true,
    ): CollectionRankMeta? =
        withContext(dispatchers.default) {
            ensureSystemSeeded()
            resolveCollectionSpec(collectionIdOrSlug)?.let { spec ->
                val role = CollectionRole.fromWireValue(spec.role)
                val isPriorityScoped =
                    role == CollectionRole.WANT || spec.collectionId == UP_NEXT_COLLECTION_ID
                val memberCount =
                    if (includeMemberCount) {
                        resolveCollectionMemberCount(dao, spec, epScoreCache)
                    } else {
                        0
                    }
                CollectionRankMeta(
                    collectionId = spec.collectionId,
                    slug = spec.slug ?: spec.collectionId,
                    title = lookupSpecTitle(spec),
                    scopeCollectionId = spec.collectionId.takeIf { isPriorityScoped },
                    memberCount = memberCount,
                )
            }
        }

    suspend fun resolveEntrySystemListSlug(entryId: String): String? =
        withContext(dispatchers.default) {
            ensureSystemSeeded()
            val resolved = followMergedId(entryId) ?: entryId.trim()
            dao.getEntryById(resolved)?.let { EntryKind.fromWireValue(it.kind).systemListSlug }
        }

    suspend fun resolveEntrySettlement(
        entryId: String,
        preferredCollectionIdOrSlug: String? = null,
        includeNeighbors: Boolean = true,
    ): RankSettlementSummary? =
        withContext(dispatchers.default) {
            ensureSystemSeeded()
            val resolved = followMergedId(entryId) ?: entryId
            val preferredSpec = preferredCollectionIdOrSlug?.let { resolveCollectionSpec(it) }
            val rawEntry = dao.getEntryById(resolved)
            val fallbackSpec = rawEntry?.let {
                dao.getCollectionSpecBySlug(EntryKind.fromWireValue(it.kind).systemListSlug)
            }
            val targetSpec = preferredSpec ?: fallbackSpec
            targetSpec?.let { spec ->
                val specTitle = lookupSpecTitle(spec)
                resolveEntrySettlementFromDao(
                    dao = dao,
                    entryId = resolved,
                    targetSpec = spec,
                    specTitle = specTitle,
                    epScoreCache = epScoreCache,
                    includeNeighbors = includeNeighbors,
                )
            }
        }

    internal suspend fun logFeedItemCompletionInTx(
        itemId: String,
        nowIso: String,
        nodeId: String,
    ): String {
        val id =
            logFeedItemConsumedInDao(
                dao = dao,
                itemId = itemId,
                nowIso = nowIso,
                nodeId = nodeId,
            )
        advanceActiveDrawsLocked(id, ConsumptionStatus.CONSUMED, nowIso, nodeId)
        return id
    }

    internal suspend fun logCompletionIfUnloggedInTx(
        itemId: String,
        nowIso: String,
        nodeId: String,
    ): String? {
        val targetId = followMergedId(itemId) ?: itemId
        return if (dao.countTerminalLogsForEntry(targetId) > 0) {
            null
        } else {
            logFeedItemCompletionInTx(itemId = itemId, nowIso = nowIso, nodeId = nodeId)
        }
    }

    internal fun notifyLocalMutation() {
        mutationNotifier.notifyLocalMutation()
    }

    internal suspend fun <T> withLockedDao(block: suspend (RocheDao) -> T): T =
        withContext(dispatchers.default) {
            mutationMutex.withLock {
                ensureSystemSeeded()
                block(dao)
            }
        }

    private suspend fun lookupSpecTitle(spec: CollectionSpecEntity): String =
        dao.getEntryById(spec.collectionId)?.title?.takeIf { it.isNotBlank() }
            ?: spec.slug
            ?: spec.collectionId

    private suspend fun resolveEligibleGeneratorSpec(idOrSlug: String): CollectionSpecEntity? {
        val spec = resolveCollectionSpec(idOrSlug) ?: return null
        return spec.takeIf(::isGeneratorEligible)
    }

    private suspend fun advanceActiveDrawsLocked(
        entryId: String,
        status: ConsumptionStatus,
        nowIso: String,
        nodeId: String,
    ) {
        if (status != ConsumptionStatus.CONSUMED && status != ConsumptionStatus.ABANDONED) return
        for (gen in dao.getAllCollectionGenerators()) {
            val canonCur =
                gen.currentEntryId?.takeIf { it.isNotBlank() }?.let { followMergedId(it) }
            if (canonCur == entryId) {
                advanceSingleGeneratorLocked(
                    collectionId = gen.collectionId,
                    enabled = gen.enabled,
                    nowIso = nowIso,
                    markDirty = true,
                    nodeId = nodeId,
                )
            }
        }
    }

    private suspend fun advanceSingleGeneratorLocked(
        collectionId: String,
        enabled: Boolean,
        nowIso: String,
        markDirty: Boolean,
        nodeId: String,
    ): String? {
        val nextId = if (enabled) drawRandomRemainingId(collectionId) else null
        val hlc =
            if (markDirty) {
                PersistedHlcClock.tickInTx(dao, nodeId)
            } else {
                HlcTimestamp.fromIsoOrEpoch(nowIso, nodeId).encode()
            }
        if (markDirty) {
            dao.deleteTombstone(TOMBSTONE_ENTITY_COLLECTION_GENERATOR, collectionId)
        }
        dao.upsertCollectionGenerator(
            CollectionGeneratorEntity(
                collectionId = collectionId,
                enabled = enabled,
                currentEntryId = nextId,
                drawnAt = nextId?.let { nowIso },
                updatedAt = nowIso,
                hlc = hlc,
                isLocalDirty = markDirty,
            )
        )
        return nextId
    }

    override suspend fun drawRandomRemainingId(collectionId: String): String? =
        seeder.drawRandomRemainingId(collectionId)

    internal suspend fun resolveCollectionSpec(idOrSlug: String): CollectionSpecEntity? {
        val clean = idOrSlug.trim()
        if (clean.isEmpty()) return null
        val direct = dao.getCollectionSpecById(clean) ?: dao.getCollectionSpecBySlug(clean)
        if (direct != null) return direct
        val normalizedSlug =
            if (clean.startsWith(WANT_SLUG_PREFIX, ignoreCase = true)) {
                val base = clean.substringAfter(':')
                EntryKind.fromFlexibleAlias(base)?.let { "$WANT_SLUG_PREFIX${it.systemListSlug}" }
            } else {
                EntryKind.fromFlexibleAlias(clean)?.systemListSlug
            }
        return normalizedSlug?.let { dao.getCollectionSpecBySlug(it) }
    }

    private suspend fun requireCollectionSpec(idOrSlug: String): CollectionSpecEntity =
        resolveCollectionSpec(idOrSlug) ?: error("Collection not found: $idOrSlug")

    private suspend fun requireCatalogEntryId(entryId: String): String =
        followMergedId(entryId) ?: error("Catalog entry not found: $entryId")

    internal suspend fun followMergedId(entryId: String): String? =
        followMergedIdInDao(dao, entryId)

    internal suspend fun resolveDrawSnapshot(
        collectionId: String,
        entryId: String,
    ): CollectionDrawSnapshot? {
        val snap = getOrBuildCatalogSnapshot()
        return snap.generatorFor(collectionId)?.currentDraw?.takeIf { it.entryId == entryId }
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

    internal suspend fun getOrBuildCatalogSnapshot(): CatalogSnapshot {
        ensureSystemSeeded()
        return snapshotCacheMutex.withLock {
            prewarmGlobalEpIfNeededLocked()
            commitOverviewSnapshotLocked(
                dao.executeInReadTransaction { resolveOverviewInTxLocked(dao.getCatalogStamp()) }
            )
        }
    }
}

private data class CatalogWriteTxContext(
    val now: Instant,
    val nowIso: String,
    val nodeId: String,
)

private data class MoveCollectionSpecs(
    val fromSpec: CollectionSpecEntity,
    val fromTitle: String,
    val toSpec: CollectionSpecEntity,
    val toTitle: String,
)

private data class ResolvedOverviewSnapshot(
    val stamp: CatalogStampRow,
    val snapshot: CatalogSnapshot,
    val rebuilt: Boolean,
)

internal fun resolveDiaryYearBounds(year: String?): Pair<String, String> {
    val yr = year?.trim()?.toIntOrNull()?.takeIf { it in MIN_DIARY_YEAR..MAX_DIARY_YEAR }
    return if (yr != null) {
        val next = yr + 1
        "${"%04d".format(Locale.US, yr)}-01-01" to "${"%04d".format(Locale.US, next)}-01-01"
    } else {
        "" to MAX_ISO_TS_BOUND
    }
}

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

internal fun CatalogEntryItem.toRankCandidate(
    score: EpRankingEngine.Score,
    selectionPriority: Int = 0,
): RankClusterCandidate =
    RankClusterCandidate(
        entryId = id,
        title = title,
        subtitle = subtitleLine,
        thumbnailUrl = thumbnailUrl,
        mean = score.mean,
        variance = score.variance,
        selectionPriority = selectionPriority,
        musicLaunchSnapshot =
            takeIf { kind == EntryKind.ALBUM || kind == EntryKind.SONG }?.toMusicLaunchSnapshot(),
        url = url,
    )

internal fun RankedCatalogEntry.toRankCandidate(selectionPriority: Int = 0): RankClusterCandidate =
    entry.toRankCandidate(
        score = EpRankingEngine.Score(mean = mean, variance = variance),
        selectionPriority = selectionPriority,
    )

private const val WANT_SLUG_PREFIX = "want:"
internal const val DEFAULT_DIARY_PAGE_SIZE = 100
internal const val DEFAULT_ENTRY_DETAIL_LOGS_LIMIT = 50
internal const val RECENT_DIARY_PREVIEW_LIMIT = 12
private const val MAX_ISO_TS_BOUND = "\uFFFF"
private const val MIN_DIARY_YEAR = 1
private const val MAX_DIARY_YEAR = 9_998
