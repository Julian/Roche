@file:Suppress("TooManyFunctions", "LargeClass")

package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.PROTECTED_SYSTEM_COLLECTION_IDS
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
import com.grayvines.roche.core.nowUtcIso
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

class CatalogStore
internal constructor(
    internal val database: RocheDatabase,
    private val seeder: CatalogSeeder,
    private val dao: RocheDao = database.dao(),
    private val mutationNotifier: LocalMutationNotifier = LocalMutationNotifier.NO_OP,
    private val localPeerIdProvider: suspend () -> String = { DEFAULT_LOCAL_HLC_NODE },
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

    suspend fun getSnapshot(): CatalogSnapshot = getOrBuildCatalogSnapshot()

    suspend fun loadDiaryPage(
        status: ConsumptionStatus? = null,
        year: String? = null,
        kindFilter: DiaryKindFilter = DiaryKindFilter.DefaultNonSong,
        limit: Int = DEFAULT_DIARY_PAGE_SIZE,
        offset: Int = 0,
        globalTiers: GlobalTierIndex? = null,
    ): DiaryPageResult {
        ensureSystemSeeded()
        val tiers = globalTiers ?: getOrBuildCatalogSnapshot().globalTiers
        val safeLimit = limit.coerceAtLeast(1)
        val safeOffset = offset.coerceAtLeast(0)
        return dao.executeInReadTransaction {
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
    ): List<DiaryEntryItem> {
        ensureSystemSeeded()
        val tiers = globalTiers ?: getOrBuildCatalogSnapshot().globalTiers
        val safeLimit = limit.coerceAtLeast(1)
        val safeOffset = offset.coerceAtLeast(0)
        return loadDiaryLogSliceFromDao(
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
    ): EntryDiaryLogsResult {
        ensureSystemSeeded()
        val resolvedId = followMergedId(entryId) ?: entryId.trim()
        if (resolvedId.isEmpty()) return EntryDiaryLogsResult(entryId = resolvedId)
        val tiers = globalTiers ?: getOrBuildCatalogSnapshot().globalTiers
        val safeLimit = limit.coerceAtLeast(1)
        val safeOffset = offset.coerceAtLeast(0)
        return dao.executeInReadTransaction {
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

    suspend fun loadCollectionPage(
        collectionIdOrSlug: String,
        statusFilter: ListStatusFilter? = null,
        tierFilter: Char? = null,
        kindFilter: EntryKind? = null,
        kindFilters: Set<EntryKind> = emptySet(),
        limit: Int = DEFAULT_COLLECTION_PAGE_SIZE,
        offset: Int = 0,
    ): CatalogCollectionPageResult {
        ensureSystemSeeded()
        val spec =
            resolveCollectionSpec(collectionIdOrSlug)
                ?: return CatalogCollectionPageResult(collectionId = collectionIdOrSlug)
        return loadCollectionPageFromDao(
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

    suspend fun loadEntryDetail(
        entryId: String,
        previousEntryId: String? = null,
        globalTiers: GlobalTierIndex? = null,
    ): CatalogEntryDetailResult? {
        ensureSystemSeeded()
        val tiers = globalTiers ?: getOrBuildCatalogSnapshot().globalTiers
        return loadEntryDetailFromDao(
            dao = dao,
            entryId = entryId,
            previousEntryId = previousEntryId,
            globalTiers = tiers,
            epScoreCache = epScoreCache,
        )
    }

    suspend fun loadCatalogEntry(entryId: String): CatalogEntryItem? {
        ensureSystemSeeded()
        return loadCatalogEntryFromDao(dao, entryId)
    }

    suspend fun searchCatalogEntries(
        rawQuery: String,
        includeWhenBlank: Boolean = false,
        limit: Int = DEFAULT_COLLECTION_PAGE_SIZE,
        globalTiers: GlobalTierIndex? = null,
    ): CatalogSearchPageResult {
        ensureSystemSeeded()
        val tiers = globalTiers ?: getOrBuildCatalogSnapshot().globalTiers
        return searchCatalogEntriesFromDao(
            dao = dao,
            rawQuery = rawQuery,
            includeWhenBlank = includeWhenBlank,
            limit = limit,
            globalTiers = tiers,
        )
    }

    suspend fun isEntryStarred(entryId: String): Boolean {
        ensureSystemSeeded()
        val resolved = followMergedId(entryId) ?: entryId.trim()
        return resolved.isNotEmpty() &&
            dao.hasCollectionMembership(STARRED_COLLECTION_ID, resolved) > 0
    }

    suspend fun findWantCollectionsForEntry(entryId: String): List<String> {
        ensureSystemSeeded()
        val resolved = followMergedId(entryId) ?: entryId.trim()
        val memberCols =
            if (resolved.isEmpty()) {
                emptyList()
            } else {
                dao.getCollectionEntriesForEntry(resolved).map { it.collectionId }.distinct()
            }
        if (memberCols.isEmpty()) return emptyList()
        val specsById = dao.getAllCollectionSpecs().associateBy { it.collectionId }
        return memberCols.filter { colId ->
            colId == WANT_TO_READ_COLLECTION_ID ||
                CollectionRole.fromWireValue(specsById[colId]?.role) == CollectionRole.WANT
        }
    }

    suspend fun resolveProvisionalFocusRank(
        collectionIdOrSlug: String,
        focusEntryId: String,
    ): ProvisionalFocusRank? {
        val settlement =
            resolveEntrySettlement(
                entryId = focusEntryId,
                preferredCollectionIdOrSlug = collectionIdOrSlug,
                includeNeighbors = false,
            ) ?: return null
        return ProvisionalFocusRank(
            rank = settlement.rank,
            totalCount = settlement.totalCount,
            tier = settlement.tier,
        )
    }

    internal suspend fun resolveLocalPeerId(): String =
        localPeerIdProvider().ifBlank { DEFAULT_LOCAL_HLC_NODE }

    override suspend fun ensureSystemSeeded() = seeder.ensureSystemSeeded()

    suspend fun setCollectionGeneratorEnabled(
        collectionIdOrSlug: String,
        enabled: Boolean,
    ): CollectionDrawSnapshot? {
        val result = mutationMutex.withLock {
            ensureSystemSeeded()
            val spec =
                resolveEligibleGeneratorSpec(collectionIdOrSlug)
                    ?: error("Collection '$collectionIdOrSlug' cannot use a generator")
            val nowIso = nowUtcIso()
            val drawnActiveId = dao.executeInTransaction {
                val current = dao.getCollectionGenerator(spec.collectionId)
                var activeId =
                    current
                        ?.currentEntryId
                        ?.takeIf { it.isNotBlank() }
                        ?.let {
                            followMergedId(it)
                        }
                if (activeId != null && dao.countTerminalLogsForEntry(activeId) > 0) {
                    activeId = null
                }
                val drawnAt =
                    if (enabled && activeId == null) {
                        activeId = drawRandomRemainingId(spec.collectionId)
                        activeId?.let { nowIso }
                    } else {
                        current?.drawnAt
                    }
                val nodeId = resolveLocalPeerId()
                val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
                dao.deleteTombstone(TOMBSTONE_ENTITY_COLLECTION_GENERATOR, spec.collectionId)
                dao.upsertCollectionGenerator(
                    CollectionGeneratorEntity(
                        collectionId = spec.collectionId,
                        enabled = enabled,
                        currentEntryId = activeId,
                        drawnAt = drawnAt,
                        updatedAt = nowIso,
                        hlc = hlc,
                        isLocalDirty = true,
                    )
                )
                activeId
            }
            drawnActiveId?.takeIf { enabled }?.let { resolveDrawSnapshot(spec.collectionId, it) }
        }
        notifyLocalMutation()
        return result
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
    ): CollectionDrawStepResult {
        val result = mutationMutex.withLock {
            ensureSystemSeeded()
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
            val nowIso = nowUtcIso()
            val nodeId = resolveLocalPeerId()
            dao.executeInTransaction {
                appendConsumptionInDao(
                    dao = dao,
                    entryId = currentId,
                    status = status,
                    notes = notes,
                    tsIso = nowIso,
                    nowIso = nowIso,
                    markDirty = true,
                    nodeId = nodeId,
                )
                advanceActiveDrawsLocked(currentId, status, nowIso, nodeId)
            }
            val updatedGen = dao.getCollectionGenerator(spec.collectionId)
            val nextId = updatedGen?.currentEntryId?.takeIf { it.isNotBlank() }
            CollectionDrawStepResult(
                entryId = currentId,
                collectionId = spec.collectionId,
                collectionTitle = specTitle,
                nextDraw = nextId?.let { resolveDrawSnapshot(spec.collectionId, it) },
            )
        }
        notifyLocalMutation()
        return result
    }

    suspend fun upsertEntry(
        input: UpsertCatalogEntryInput,
        markDirty: Boolean = true,
    ): String {
        val entryId = mutationMutex.withLock {
            ensureSystemSeeded()
            val nodeId = resolveLocalPeerId()
            dao.executeInTransaction {
                upsertEntryInDao(
                    dao = dao,
                    input = input,
                    nowIso = nowUtcIso(),
                    markDirty = markDirty,
                    nodeId = nodeId,
                )
            }
        }
        if (markDirty) {
            notifyLocalMutation()
        }
        return entryId
    }

    suspend fun updateEntry(
        entryId: String,
        input: UpdateCatalogEntryInput,
    ): CatalogEntryItem {
        val updated = mutationMutex.withLock {
            ensureSystemSeeded()
            val nodeId = resolveLocalPeerId()
            dao.executeInTransaction {
                updateEntryInDao(
                    dao = dao,
                    entryId = entryId,
                    input = input,
                    nowIso = nowUtcIso(),
                    nodeId = nodeId,
                )
            }
        }
        notifyLocalMutation()
        return updated
    }

    suspend fun logEntry(
        input: UpsertCatalogEntryInput,
        status: ConsumptionStatus,
        notes: String? = null,
    ): String {
        val entryId = mutationMutex.withLock {
            ensureSystemSeeded()
            val nowIso = nowUtcIso()
            val nodeId = resolveLocalPeerId()
            dao.executeInTransaction {
                val resolved =
                    upsertEntryInDao(
                        dao = dao,
                        input = input,
                        nowIso = nowIso,
                        markDirty = true,
                        nodeId = nodeId,
                    )
                appendConsumptionInDao(
                    dao = dao,
                    entryId = resolved,
                    status = status,
                    notes = notes,
                    tsIso = nowIso,
                    nowIso = nowIso,
                    markDirty = true,
                    nodeId = nodeId,
                )
                advanceActiveDrawsLocked(resolved, status, nowIso, nodeId)
                resolved
            }
        }
        notifyLocalMutation()
        return entryId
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
    ): Pair<String, String>? {
        val logged = mutationMutex.withLock {
            ensureSystemSeeded()
            followMergedId(entryId)?.let { resolved ->
                val nowIso = nowUtcIso()
                val nodeId = resolveLocalPeerId()
                var createdLogId = ""
                dao.executeInTransaction {
                    createdLogId =
                        appendConsumptionInDao(
                            dao = dao,
                            entryId = resolved,
                            status = status,
                            notes = notes,
                            tsIso = nowIso,
                            nowIso = nowIso,
                            markDirty = true,
                            nodeId = nodeId,
                        )
                    advanceActiveDrawsLocked(resolved, status, nowIso, nodeId)
                }
                resolved to createdLogId
            }
        }
        if (logged != null) {
            notifyLocalMutation()
        }
        return logged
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
        val updated = mutationMutex.withLock {
            ensureSystemSeeded()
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
                applyConsumptionLogUpdateInTx(
                    existing = existing,
                    nextStatus = nextStatus,
                    nextNotes = nextNotes,
                    nextTs = nextTs,
                )
                true
            }
        }
        if (updated) {
            notifyLocalMutation()
        }
        return updated
    }

    private suspend fun applyConsumptionLogUpdateInTx(
        existing: ConsumptionLogEntity,
        nextStatus: ConsumptionStatus,
        nextNotes: String?,
        nextTs: String,
    ) {
        val nowIso = nowUtcIso()
        val nodeId = resolveLocalPeerId()
        dao.executeInTransaction {
            val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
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
                removeFromWantQueuesInDao(dao, existing.entryId, nowIso, nodeId)
                dao.getEntryStateById(existing.entryId)?.let { st ->
                    if (st.readAt == null) {
                        dao.upsertEntryState(
                            st.copy(
                                readAt = nextTs,
                                interactionUpdatedAt = nowIso,
                                updatedAt = nowIso,
                                hlc = hlc,
                                isLocalDirty = true,
                            )
                        )
                    }
                }
                engageParentArtistsInDao(
                    dao = dao,
                    entryId = existing.entryId,
                    tsIso = nextTs,
                    nowIso = nowIso,
                    markDirty = true,
                    nodeId = nodeId,
                )
            }
            if (
                nextStatus == ConsumptionStatus.CONSUMED ||
                    nextStatus == ConsumptionStatus.ABANDONED
            ) {
                advanceActiveDrawsLocked(existing.entryId, nextStatus, nowIso, nodeId)
            }
        }
    }

    suspend fun deleteConsumptionLog(logId: String): Boolean {
        val cleanId = logId.trim()
        if (cleanId.isEmpty()) return false
        val deleted = mutationMutex.withLock {
            ensureSystemSeeded()
            if (dao.getConsumptionLogById(cleanId) == null) {
                false
            } else {
                val nowIso = nowUtcIso()
                val nodeId = resolveLocalPeerId()
                dao.executeInTransaction {
                    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
                    dao.deleteConsumptionLogById(cleanId)
                    dao.upsertTombstone(
                        TombstoneEntity(
                            entityType = TOMBSTONE_ENTITY_CONSUMPTION_LOG,
                            naturalKey = cleanId,
                            deletedAt = nowIso,
                            hlc = hlc,
                            isLocalDirty = true,
                        )
                    )
                }
                true
            }
        }
        if (deleted) {
            notifyLocalMutation()
        }
        return deleted
    }

    suspend fun wantEntry(
        input: UpsertCatalogEntryInput,
        targetQueueIdOrSlug: String? = null,
    ): String {
        val entryId = mutationMutex.withLock {
            ensureSystemSeeded()
            val nowIso = nowUtcIso()
            val nodeId = resolveLocalPeerId()
            dao.executeInTransaction {
                val resolved =
                    upsertEntryInDao(
                        dao = dao,
                        input = input,
                        nowIso = nowIso,
                        markDirty = true,
                        nodeId = nodeId,
                    )
                val queueSpec =
                    ensureWantCollectionInDao(dao, input.kind, targetQueueIdOrSlug, nowIso, nodeId)
                addCollectionMemberInDao(
                    dao = dao,
                    spec = queueSpec,
                    entryId = resolved,
                    position = null,
                    nowIso = nowIso,
                    markDirty = true,
                    nodeId = nodeId,
                )
                resolved
            }
        }
        notifyLocalMutation()
        return entryId
    }

    suspend fun wantExistingEntry(
        entryId: String,
        overrideKind: EntryKind? = null,
    ): Pair<String, String>? {
        val result = mutationMutex.withLock {
            ensureSystemSeeded()
            val resolved = followMergedId(entryId) ?: entryId.trim()
            dao.getEntryById(resolved)?.let { existing ->
                val nowIso = nowUtcIso()
                val nodeId = resolveLocalPeerId()
                val kind = overrideKind ?: EntryKind.fromWireValue(existing.kind)
                dao.executeInTransaction {
                    val queueSpec = ensureWantCollectionInDao(dao, kind, null, nowIso, nodeId)
                    addCollectionMemberInDao(
                        dao = dao,
                        spec = queueSpec,
                        entryId = resolved,
                        position = null,
                        nowIso = nowIso,
                        markDirty = true,
                        nodeId = nodeId,
                    )
                    queueSpec.collectionId to lookupSpecTitle(queueSpec)
                }
            }
        }
        if (result != null) {
            notifyLocalMutation()
        }
        return result
    }

    suspend fun createCustomList(
        title: String,
        role: CollectionRole = CollectionRole.LIST,
    ): String {
        var created = false
        val id = mutationMutex.withLock {
            ensureSystemSeeded()
            val cleanTitle = title.trim()
            require(cleanTitle.isNotEmpty()) { "Collection title cannot be empty" }
            val derived =
                requireNotNull(deriveCollectionIdentity(cleanTitle, role.wireValue)) {
                    "Collection slug cannot be empty"
                }
            val existing = dao.getCollectionSpecBySlug(derived.slug)
            if (existing != null) {
                require(
                    !existing.isDynamic &&
                        existing.role.equals(role.wireValue, ignoreCase = true) &&
                        existing.collectionId != STARRED_COLLECTION_ID &&
                        existing.collectionId != UP_NEXT_COLLECTION_ID
                ) {
                    "\"$cleanTitle\" is a reserved list name"
                }
                ensureCollectionEntryRow(existing.collectionId, cleanTitle)
                existing.collectionId
            } else {
                insertNewCustomCollectionInTx(derived.collectionId, cleanTitle, derived.slug, role)
                created = true
                derived.collectionId
            }
        }
        if (created) {
            notifyLocalMutation()
        }
        return id
    }

    private suspend fun ensureCollectionEntryRow(collectionId: String, cleanTitle: String) {
        if (dao.getEntryById(collectionId) != null) return
        val nowIso = nowUtcIso()
        val nodeId = resolveLocalPeerId()
        dao.executeInTransaction {
            val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
            dao.upsertEntry(
                EntryEntity(
                    id = collectionId,
                    kind = EntryKind.COLLECTION.wireValue,
                    title = cleanTitle,
                    createdAt = nowIso,
                    updatedAt = nowIso,
                    hlc = hlc,
                    isLocalDirty = true,
                )
            )
        }
    }

    private suspend fun insertNewCustomCollectionInTx(
        newId: String,
        cleanTitle: String,
        slug: String,
        role: CollectionRole,
    ) {
        val nowIso = nowUtcIso()
        val nodeId = resolveLocalPeerId()
        val newSpec =
            CollectionSpecEntity(
                collectionId = newId,
                slug = slug,
                role = role.wireValue,
            )
        dao.executeInTransaction {
            val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
            dao.deleteTombstone(TOMBSTONE_ENTITY_ENTRY, newId)
            dao.upsertEntry(
                EntryEntity(
                    id = newId,
                    kind = EntryKind.COLLECTION.wireValue,
                    title = cleanTitle,
                    createdAt = nowIso,
                    updatedAt = nowIso,
                    hlc = hlc,
                    isLocalDirty = true,
                )
            )
            dao.upsertCollectionSpec(newSpec)
            dao.insertEntryIdentifierIgnore(EntryIdentifierEntity("slug", slug, newId))
        }
    }

    suspend fun renameCustomList(collectionId: String, newTitle: String): String {
        val cleanTitle = newTitle.trim()
        require(cleanTitle.isNotEmpty()) { "List title cannot be empty" }
        mutationMutex.withLock {
            ensureSystemSeeded()
            val (spec, entry) = requireMutableCustomList(collectionId)
            val nowIso = nowUtcIso()
            val nodeId = resolveLocalPeerId()
            dao.executeInTransaction {
                val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
                dao.upsertEntry(
                    entry.copy(
                        id = spec.collectionId,
                        title = cleanTitle,
                        updatedAt = nowIso,
                        hlc = hlc,
                        isLocalDirty = true,
                    )
                )
            }
        }
        notifyLocalMutation()
        return cleanTitle
    }

    suspend fun deleteCustomList(collectionId: String): String {
        val deletedTitle = mutationMutex.withLock {
            ensureSystemSeeded()
            val (spec, entry) = requireMutableCustomList(collectionId)
            val nowIso = nowUtcIso()
            val nodeId = resolveLocalPeerId()
            dao.executeInTransaction {
                val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
                if (dao.getCollectionGenerator(spec.collectionId) != null) {
                    dao.deleteCollectionGenerator(spec.collectionId)
                    dao.upsertTombstone(
                        TombstoneEntity(
                            entityType = TOMBSTONE_ENTITY_COLLECTION_GENERATOR,
                            naturalKey = spec.collectionId,
                            deletedAt = nowIso,
                            hlc = hlc,
                            isLocalDirty = true,
                        )
                    )
                }
                dao.deleteEntryCascade(spec.collectionId)
                dao.upsertTombstone(
                    TombstoneEntity(
                        entityType = TOMBSTONE_ENTITY_ENTRY,
                        naturalKey = spec.collectionId,
                        deletedAt = nowIso,
                        hlc = hlc,
                        isLocalDirty = true,
                    )
                )
            }
            entry.title
        }
        notifyLocalMutation()
        return deletedTitle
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
        mutationMutex.withLock {
            ensureSystemSeeded()
            val spec = requireCollectionSpec(collectionIdOrSlug)
            val resolvedEntry = requireCatalogEntryId(entryId)
            val nodeId = resolveLocalPeerId()
            dao.executeInTransaction {
                addCollectionMemberInDao(
                    dao = dao,
                    spec = spec,
                    entryId = resolvedEntry,
                    position = position,
                    nowIso = nowUtcIso(),
                    markDirty = true,
                    nodeId = nodeId,
                )
            }
        }
        notifyLocalMutation()
    }

    suspend fun addEntryToCollections(
        collectionIds: List<String>,
        entryId: String,
        ignoreMissingCollections: Boolean = false,
    ): List<String> {
        val distinctIds = collectionIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (distinctIds.isEmpty()) return emptyList()
        val addedIds = mutationMutex.withLock {
            ensureSystemSeeded()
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
                val nowIso = nowUtcIso()
                val nodeId = resolveLocalPeerId()
                dao.executeInTransaction {
                    for (spec in specs) {
                        addCollectionMemberInDao(
                            dao = dao,
                            spec = spec,
                            entryId = resolvedEntry,
                            position = null,
                            nowIso = nowIso,
                            markDirty = true,
                            nodeId = nodeId,
                        )
                    }
                }
                specs.map { it.collectionId }
            }
        }
        if (addedIds.isNotEmpty()) {
            notifyLocalMutation()
        }
        return addedIds
    }

    suspend fun removeCollectionEntry(
        collectionIdOrSlug: String,
        entryId: String,
    ): Boolean {
        val removed = mutationMutex.withLock {
            ensureSystemSeeded()
            val spec = requireCollectionSpec(collectionIdOrSlug)
            val specTitle = lookupSpecTitle(spec)
            val reason = spec.immutableReason()
            require(reason == null) {
                "Cannot manually modify entries of $reason collection '$specTitle'"
            }
            val resolvedEntry = followMergedId(entryId) ?: entryId.trim()
            val existing = dao.hasCollectionMembership(spec.collectionId, resolvedEntry) > 0
            if (existing) {
                val nowIso = nowUtcIso()
                val nodeId = resolveLocalPeerId()
                dao.executeInTransaction {
                    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
                    dao.deleteMemberWithTombstoneInTx(
                        collectionId = spec.collectionId,
                        entryId = resolvedEntry,
                        nowIso = nowIso,
                        hlc = hlc,
                    )
                }
            }
            existing
        }
        if (removed) {
            notifyLocalMutation()
        }
        return removed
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
        val removedIds = mutationMutex.withLock {
            ensureSystemSeeded()
            val resolvedEntry = followMergedId(entryId) ?: entryId.trim()
            val specs = resolveMutableSpecs(distinctIds)
            val nowIso = nowUtcIso()
            val nodeId = resolveLocalPeerId()
            dao.executeInTransaction {
                val removed = mutableListOf<String>()
                for (spec in specs) {
                    val exists = dao.hasCollectionMembership(spec.collectionId, resolvedEntry) > 0
                    if (!exists) continue
                    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
                    dao.deleteMemberWithTombstoneInTx(
                        collectionId = spec.collectionId,
                        entryId = resolvedEntry,
                        nowIso = nowIso,
                        hlc = hlc,
                    )
                    removed.add(spec.collectionId)
                }
                removed
            }
        }
        if (removedIds.isNotEmpty()) {
            notifyLocalMutation()
        }
        return removedIds
    }

    suspend fun findMemberCollectionIds(entryId: String): Set<String> {
        ensureSystemSeeded()
        val resolved = followMergedId(entryId) ?: entryId.trim()
        if (resolved.isEmpty()) return emptySet()
        return dao.getCollectionEntriesForEntry(resolved).mapTo(HashSet()) { it.collectionId }
    }

    suspend fun moveCollectionEntry(
        fromCollectionIdOrSlug: String,
        toCollectionIdOrSlug: String,
        entryId: String,
    ): MoveCollectionEntryResult {
        val result = mutationMutex.withLock {
            ensureSystemSeeded()
            val specs = resolveMutableMoveSpecs(fromCollectionIdOrSlug, toCollectionIdOrSlug)
            val resolvedEntry = requireCatalogEntryId(entryId)
            executeMoveInTx(specs, resolvedEntry)
        }
        if (result.removedFromSource || !result.alreadyInTarget) {
            notifyLocalMutation()
        }
        return result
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

    private suspend fun executeMoveInTx(
        specs: MoveCollectionSpecs,
        resolvedEntry: String,
    ): MoveCollectionEntryResult {
        val nowIso = nowUtcIso()
        val nodeId = resolveLocalPeerId()
        return dao.executeInTransaction {
            val hadSource =
                dao.hasCollectionMembership(specs.fromSpec.collectionId, resolvedEntry) > 0
            val hadTarget =
                dao.hasCollectionMembership(specs.toSpec.collectionId, resolvedEntry) > 0
            if (!hadTarget) {
                addCollectionMemberInDao(
                    dao = dao,
                    spec = specs.toSpec,
                    entryId = resolvedEntry,
                    position = null,
                    nowIso = nowIso,
                    markDirty = true,
                    nodeId = nodeId,
                )
            }
            if (hadSource) {
                val removeHlc = PersistedHlcClock.tickInTx(dao, nodeId)
                dao.deleteMemberWithTombstoneInTx(
                    collectionId = specs.fromSpec.collectionId,
                    entryId = resolvedEntry,
                    nowIso = nowIso,
                    hlc = removeHlc,
                )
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
    }

    suspend fun undoMoveCollectionEntry(
        fromCollectionId: String,
        toCollectionId: String,
        entryId: String,
        removeFromTarget: Boolean,
    ): Boolean {
        val restored = mutationMutex.withLock {
            ensureSystemSeeded()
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
            val canRestore = fromSpec != null && resolvedEntry != null
            if (canRestore) {
                executeUndoMoveInTx(fromSpec, toSpec, resolvedEntry)
                true
            } else {
                false
            }
        }
        if (restored) {
            notifyLocalMutation()
        }
        return restored
    }

    private suspend fun executeUndoMoveInTx(
        fromSpec: CollectionSpecEntity,
        toSpec: CollectionSpecEntity?,
        resolvedEntry: String,
    ) {
        val nowIso = nowUtcIso()
        val nodeId = resolveLocalPeerId()
        dao.executeInTransaction {
            if (dao.hasCollectionMembership(fromSpec.collectionId, resolvedEntry) == 0) {
                addCollectionMemberInDao(
                    dao = dao,
                    spec = fromSpec,
                    entryId = resolvedEntry,
                    position = null,
                    nowIso = nowIso,
                    markDirty = true,
                    nodeId = nodeId,
                )
            }
            if (
                toSpec != null &&
                    dao.hasCollectionMembership(toSpec.collectionId, resolvedEntry) > 0
            ) {
                val removeHlc = PersistedHlcClock.tickInTx(dao, nodeId)
                dao.deleteMemberWithTombstoneInTx(
                    collectionId = toSpec.collectionId,
                    entryId = resolvedEntry,
                    nowIso = nowIso,
                    hlc = removeHlc,
                )
            }
        }
    }

    suspend fun recordComparison(
        ordering: List<List<String>>,
        scopeCollectionId: String? = null,
    ): String {
        val compId = mutationMutex.withLock {
            ensureSystemSeeded()
            EpRankingEngine.validateOrdering(ordering).getOrThrow()
            val resolvedGroups = ordering.map { group ->
                group.map { id -> followMergedId(id) ?: id.trim() }.distinct()
            }
            EpRankingEngine.validateOrdering(resolvedGroups).getOrThrow()
            val cleanScope = scopeCollectionId?.trim()?.takeIf { it.isNotEmpty() }
            val now = Instant.now()
            val nowIso = formatUtcMillisIso(now)
            val nodeId = resolveLocalPeerId()
            val id =
                deterministicComparisonId(
                    scopeCollectionId = cleanScope,
                    tsMillis = now.toEpochMilli(),
                    ordering = resolvedGroups,
                )
            dao.executeInTransaction {
                val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
                dao.insertComparisonIgnore(
                    ComparisonEntity(
                        id = id,
                        ts = nowIso,
                        scopeCollectionId = cleanScope,
                        orderingJson = canonicalOrderingJson(resolvedGroups),
                        createdAt = nowIso,
                        hlc = hlc,
                        isLocalDirty = true,
                    )
                )
            }
            id
        }
        notifyLocalMutation()
        return compId
    }

    suspend fun deleteComparison(comparisonId: String): Boolean {
        val cleanId = comparisonId.trim()
        if (cleanId.isEmpty()) return false
        val deleted = mutationMutex.withLock {
            ensureSystemSeeded()
            if (dao.getComparisonById(cleanId) == null) {
                false
            } else {
                val nowIso = nowUtcIso()
                val nodeId = resolveLocalPeerId()
                dao.executeInTransaction {
                    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
                    dao.deleteComparisonById(cleanId)
                    dao.upsertTombstone(
                        TombstoneEntity(
                            entityType = TOMBSTONE_ENTITY_COMPARISON,
                            naturalKey = cleanId,
                            deletedAt = nowIso,
                            hlc = hlc,
                            isLocalDirty = true,
                        )
                    )
                }
                true
            }
        }
        if (deleted) {
            notifyLocalMutation()
        }
        return deleted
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
    ): List<RankClusterCandidate> {
        ensureSystemSeeded()
        val spec = resolveCollectionSpec(collectionIdOrSlug) ?: return emptyList()
        return selectNextRankClusterFromDao(
            dao = dao,
            spec = spec,
            epScoreCache = epScoreCache,
            focusEntryId = focusEntryId,
            roundIndex = roundIndex,
            forceRandomNext = forceRandomNext,
            maxK = maxK,
            excludedOpponentIds = excludedOpponentIds,
            random = seeder.random,
            minConfusability = minConfusability,
            unrestrictedRandomSeed = unrestrictedRandomSeed,
        )
    }

    suspend fun resolveCollectionRankMeta(
        collectionIdOrSlug: String,
        includeMemberCount: Boolean = true,
    ): CollectionRankMeta? {
        ensureSystemSeeded()
        return resolveCollectionSpec(collectionIdOrSlug)?.let { spec ->
            val role = CollectionRole.fromWireValue(spec.role)
            val isPriorityScoped =
                role == CollectionRole.WANT || spec.collectionId == UP_NEXT_COLLECTION_ID
            val memberCount =
                if (includeMemberCount) resolveCollectionMemberCount(dao, spec, epScoreCache) else 0
            CollectionRankMeta(
                collectionId = spec.collectionId,
                slug = spec.slug ?: spec.collectionId,
                title = lookupSpecTitle(spec),
                scopeCollectionId = spec.collectionId.takeIf { isPriorityScoped },
                memberCount = memberCount,
            )
        }
    }

    suspend fun resolveEntrySystemListSlug(entryId: String): String? {
        ensureSystemSeeded()
        val resolved = followMergedId(entryId) ?: entryId.trim()
        return dao.getEntryById(resolved)?.let { EntryKind.fromWireValue(it.kind).systemListSlug }
    }

    suspend fun resolveEntrySettlement(
        entryId: String,
        preferredCollectionIdOrSlug: String? = null,
        includeNeighbors: Boolean = true,
    ): RankSettlementSummary? {
        ensureSystemSeeded()
        val resolved = followMergedId(entryId) ?: entryId
        val preferredSpec = preferredCollectionIdOrSlug?.let { resolveCollectionSpec(it) }
        val rawEntry = dao.getEntryById(resolved)
        val fallbackSpec = rawEntry?.let {
            dao.getCollectionSpecBySlug(EntryKind.fromWireValue(it.kind).systemListSlug)
        }
        val targetSpec = preferredSpec ?: fallbackSpec
        return targetSpec?.let { spec ->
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
        mutationMutex.withLock {
            ensureSystemSeeded()
            block(dao)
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

    internal suspend fun <T> withSnapshotCacheLock(block: suspend () -> T): T =
        snapshotCacheMutex.withLock {
            block()
        }

    internal fun hitCachedOverviewLocked(observedStamp: CatalogStampRow): CatalogSnapshot? {
        val existing = cachedState
        return if (existing != null && existing.stamp == observedStamp) {
            catalogSnapshotCacheHits += 1
            existing.snapshot
        } else {
            null
        }
    }

    internal suspend fun resolveOverviewInTxLocked(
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

    internal fun commitOverviewSnapshotLocked(resolved: ResolvedOverviewSnapshot): CatalogSnapshot {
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

    internal suspend fun prewarmGlobalEpIfNeededLocked() {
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

private data class MoveCollectionSpecs(
    val fromSpec: CollectionSpecEntity,
    val fromTitle: String,
    val toSpec: CollectionSpecEntity,
    val toTitle: String,
)

internal data class ResolvedOverviewSnapshot(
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

internal fun RankedCatalogEntry.toRankCandidate(selectionPriority: Int = 0): RankClusterCandidate =
    RankClusterCandidate(
        entryId = entry.id,
        title = entry.title,
        subtitle = entry.subtitleLine,
        thumbnailUrl = entry.thumbnailUrl,
        mean = mean,
        variance = variance,
        selectionPriority = selectionPriority,
        musicLaunchSnapshot =
            entry
                .takeIf { it.kind == EntryKind.ALBUM || it.kind == EntryKind.SONG }
                ?.toMusicLaunchSnapshot(),
    )

private const val WANT_SLUG_PREFIX = "want:"
internal const val DEFAULT_DIARY_PAGE_SIZE = 100
internal const val DEFAULT_ENTRY_DETAIL_LOGS_LIMIT = 50
internal const val RECENT_DIARY_PREVIEW_LIMIT = 12
private const val MAX_ISO_TS_BOUND = "\uFFFF"
private const val MIN_DIARY_YEAR = 1
private const val MAX_DIARY_YEAR = 9_998
