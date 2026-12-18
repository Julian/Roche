package com.grayvines.roche.data.sync

import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.canonicalizeUrlMatchKey
import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.core.normalizeConsecutiveFailures
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.resolveOrSynthesizeHlc
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TombstoneEntity
import java.util.Locale
import uniffi.roche_core_ffi.FfiPollTelemetrySnapshot
import uniffi.roche_core_ffi.crdtResolveMergedPollTelemetry
import uniffi.roche_core_ffi.crdtTombstoneBeatsRecord

internal const val SYNC_BIND_CHUNK_SIZE = 450
internal const val MAX_MERGE_REDIRECT_HOPS = 16
private const val SQLITE_IGNORE_ROW_ID = -1L

/**
 * Per-transaction shared cache and helper context for incoming peer-sync reconciliation.
 *
 * Loads tombstones, feed sources, and collection specs at most once across tombstones, entries,
 * graph edges, and boards, keeping all in-memory indexes coherent as rows mutate within the tx.
 */
@Suppress("TooManyFunctions")
internal class SyncTransactionContext(
    val dao: RocheDao,
    val serverNode: String,
    val localPeerId: String,
    val nowIso: String,
    val nowMs: Long,
) {
    private var tombstonesByType: MutableMap<String, MutableMap<String, TombstoneEntity>>? = null
    private val pendingTombstoneUpserts = LinkedHashMap<Pair<String, String>, TombstoneEntity>()
    private var feedsById: MutableMap<String, FeedSourceEntity>? = null
    private var feedIdByCanonUrl: MutableMap<String, String>? = null
    private var specsById: MutableMap<String, CollectionSpecEntity>? = null
    private val verifiedKnownIds = HashSet<String>()
    private val verifiedMissingIds = HashSet<String>()
    private var nullUrlMatchKeyLoaded = false
    private var nullUrlMatchKeyIdsByKey: Map<String, List<String>> = emptyMap()

    fun resolveHlc(rawHlc: String?, fallbackIso: String?): String =
        resolveOrSynthesizeHlc(rawHlc, fallbackIso, nowIso, serverNode, nowMs)

    suspend fun nextLocalHlc(): String = PersistedHlcClock.tickInTx(dao, localPeerId)

    suspend fun tombstonesFor(entityType: String): MutableMap<String, TombstoneEntity> {
        val grouped = ensureTombstonesLoaded()
        return grouped.getOrPut(entityType.lowercase(Locale.ROOT)) { HashMap() }
    }

    suspend fun upsertCleanTombstone(
        entityType: String,
        naturalKey: String,
        deletedAt: String,
        hlc: String,
    ) {
        val map = tombstonesFor(entityType)
        val current = map[naturalKey]
        if (current != null && compareHlc(current.hlc, hlc) > 0) return
        val entity =
            TombstoneEntity(
                entityType = entityType,
                naturalKey = naturalKey,
                deletedAt = deletedAt,
                hlc = hlc,
                isLocalDirty = false,
            )
        if (current != entity) {
            map[naturalKey] = entity
            pendingTombstoneUpserts[entityType.lowercase(Locale.ROOT) to naturalKey] = entity
        }
    }

    suspend fun flushPendingTombstones() {
        if (pendingTombstoneUpserts.isEmpty()) return
        val rows = pendingTombstoneUpserts.values.toList()
        pendingTombstoneUpserts.clear()
        for (chunk in rows.chunked(SYNC_BIND_CHUNK_SIZE)) {
            dao.upsertTombstones(chunk)
        }
    }

    suspend fun deleteTombstone(entityType: String, naturalKey: String) {
        pendingTombstoneUpserts.remove(entityType.lowercase(Locale.ROOT) to naturalKey)
        dao.deleteTombstone(entityType, naturalKey)
        tombstonesByType?.get(entityType.lowercase(Locale.ROOT))?.remove(naturalKey)
    }

    fun registerTombstones(rows: List<TombstoneEntity>) {
        if (rows.isEmpty()) return
        val grouped = tombstonesByType ?: return
        for (tomb in rows) {
            grouped
                .getOrPut(tomb.entityType.lowercase(Locale.ROOT)) { HashMap() }[tomb.naturalKey] =
                tomb
        }
    }

    suspend fun isSuppressedByTombstone(
        entityType: String,
        naturalKey: String,
        incomingHlc: String,
    ): Boolean {
        val tomb = tombstonesFor(entityType)[naturalKey] ?: return false
        if (crdtTombstoneBeatsRecord(tomb.hlc, incomingHlc)) return true
        deleteTombstone(entityType, naturalKey)
        return false
    }

    suspend fun isSuppressedByAnyTombstone(
        entityType: String,
        naturalKeys: Collection<String>,
        incomingHlc: String,
    ): Boolean {
        val map = tombstonesFor(entityType)
        val staleKeys = ArrayList<String>(naturalKeys.size)
        for (key in naturalKeys) {
            val tomb = map[key] ?: continue
            if (crdtTombstoneBeatsRecord(tomb.hlc, incomingHlc)) return true
            staleKeys.add(key)
        }
        for (staleKey in staleKeys) {
            deleteTombstone(entityType, staleKey)
        }
        return false
    }

    suspend fun feedSources(): Collection<FeedSourceEntity> = ensureFeedsLoaded().values

    suspend fun feedSourcesById(): Map<String, FeedSourceEntity> = ensureFeedsLoaded()

    suspend fun feedIdByCanonUrl(): Map<String, String> {
        ensureFeedsLoaded()
        return checkNotNull(feedIdByCanonUrl)
    }

    suspend fun findFeedByKeyOrId(canonKey: String, rawKey: String): FeedSourceEntity? {
        val byId = ensureFeedsLoaded()
        val byCanon = checkNotNull(feedIdByCanonUrl)
        return byId[rawKey] ?: byCanon[canonKey]?.let { byId[it] }
    }

    fun onFeedUpserted(feed: FeedSourceEntity, previousFeedUrl: String? = null) {
        val byId = feedsById ?: return
        val byCanon = checkNotNull(feedIdByCanonUrl)
        byId[feed.collectionId] = feed
        if (previousFeedUrl != null && previousFeedUrl != feed.feedUrl) {
            releaseCanonicalFeedUrl(
                canonicalizeSyncUrl(previousFeedUrl),
                feed.collectionId,
                byId,
                byCanon,
            )
        }
        val newCanon = canonicalizeSyncUrl(feed.feedUrl)
        if (newCanon.isNotEmpty()) {
            byCanon[newCanon] = feed.collectionId
        }
    }

    fun onFeedDeleted(feedId: String, canonKey: String, matchedFeedUrl: String? = null) {
        val byId = feedsById
        val byCanon = feedIdByCanonUrl
        byId?.remove(feedId)
        if (byId != null && byCanon != null) {
            val urlsToCheck =
                listOfNotNull(
                        canonicalizeSyncUrl(canonKey).takeIf { it.isNotEmpty() },
                        matchedFeedUrl?.let(::canonicalizeSyncUrl)?.takeIf { it.isNotEmpty() },
                    )
                    .distinct()
            for (url in urlsToCheck) {
                releaseCanonicalFeedUrl(url, feedId, byId, byCanon)
            }
        }
        specsById?.remove(feedId)
        invalidateKnownEntry(feedId)
    }

    private fun releaseCanonicalFeedUrl(
        oldCanon: String,
        removedFeedId: String,
        byId: Map<String, FeedSourceEntity>,
        byCanon: MutableMap<String, String>,
    ) {
        if (oldCanon.isEmpty() || byCanon[oldCanon] != removedFeedId) return
        val replacement =
            byId.values.firstOrNull { canonicalizeSyncUrl(it.feedUrl) == oldCanon }?.collectionId
        if (replacement != null) {
            byCanon[oldCanon] = replacement
        } else {
            byCanon.remove(oldCanon)
        }
    }

    suspend fun specsById(): Map<String, CollectionSpecEntity> =
        specsById
            ?: dao.getAllCollectionSpecs()
                .associateByTo(HashMap()) { it.collectionId }
                .also { specsById = it }

    fun onSpecUpserted(spec: CollectionSpecEntity) {
        specsById?.set(spec.collectionId, spec)
    }

    fun onSpecDeleted(collectionId: String) {
        specsById?.remove(collectionId)
    }

    suspend fun refreshSpecIfLoaded(collectionId: String) {
        val map = specsById ?: return
        val current = dao.getCollectionSpecById(collectionId)
        if (current != null) {
            map[collectionId] = current
        } else {
            map.remove(collectionId)
        }
    }

    fun onEntryUpserted(entryId: String) {
        verifiedKnownIds.add(entryId)
        verifiedMissingIds.remove(entryId)
    }

    fun invalidateKnownEntry(entryId: String) {
        verifiedKnownIds.remove(entryId)
        verifiedMissingIds.remove(entryId)
    }

    suspend fun followMergedId(entryId: String): String? {
        var current = entryId.trim()
        if (current.isEmpty()) return null
        val visited = HashSet<String>()
        var result: String? = null
        var hops = 0
        while (result == null && hops < MAX_MERGE_REDIRECT_HOPS && visited.add(current)) {
            val row = dao.getEntryById(current) ?: break
            val next = row.mergedIntoId?.trim()?.takeIf { it.isNotEmpty() }
            if (next == null) {
                result = row.id
            } else {
                current = next
                hops++
            }
        }
        return result
    }

    suspend fun resolveRedirectOrSelf(redirects: MergeRedirectIndex, rawId: String): String {
        val clean = rawId.trim()
        if (clean.isEmpty()) return ""
        val remapped = redirects.resolve(clean).ifBlank { clean }
        return followMergedId(remapped) ?: remapped
    }

    suspend fun resolveKnownEntryIds(candidates: Collection<String>): Set<String> {
        val toQuery =
            candidates
                .asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && it !in verifiedKnownIds && it !in verifiedMissingIds }
                .distinct()
                .toList()
        for (chunk in toQuery.chunked(SYNC_BIND_CHUNK_SIZE)) {
            val found = dao.getExistingEntryIdsIn(chunk).toHashSet()
            verifiedKnownIds.addAll(found)
            for (id in chunk) {
                if (id !in found) verifiedMissingIds.add(id)
            }
        }
        return verifiedKnownIds
    }

    suspend fun addNullUrlMatchKeyEntries(
        matchKeys: Set<String>,
        out: MutableMap<String, EntryEntity>,
    ) {
        if (matchKeys.isEmpty()) return
        if (!nullUrlMatchKeyLoaded) {
            loadNullUrlMatchKeyIndex(matchKeys, out)
        } else {
            val candidateIds = collectCachedNullUrlMatchKeyIds(matchKeys, out)
            if (candidateIds.isNotEmpty()) {
                addCachedNullUrlMatchKeyEntries(candidateIds, matchKeys, out)
            }
        }
    }

    private suspend fun addCachedNullUrlMatchKeyEntries(
        candidateIds: Set<String>,
        matchKeys: Set<String>,
        out: MutableMap<String, EntryEntity>,
    ) {
        for (chunk in candidateIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
            for (entry in dao.getInboxStateEntriesByIds(chunk)) {
                val key = entry.url?.let(::canonicalizeUrlMatchKey)
                if (key != null && key in matchKeys) {
                    out.putIfAbsent(entry.id, entry)
                }
            }
        }
    }

    private suspend fun loadNullUrlMatchKeyIndex(
        matchKeys: Set<String>,
        out: MutableMap<String, EntryEntity>,
    ) {
        val rows = dao.getInboxStateEntriesWithNullUrlMatchKey()
        val byKey = HashMap<String, ArrayList<String>>()
        for (entry in rows) {
            val key = entry.url?.let(::canonicalizeUrlMatchKey) ?: continue
            byKey.getOrPut(key) { ArrayList() }.add(entry.id)
            if (key in matchKeys) {
                out.putIfAbsent(entry.id, entry)
            }
        }
        nullUrlMatchKeyIdsByKey = if (byKey.isEmpty()) emptyMap() else byKey
        nullUrlMatchKeyLoaded = true
    }

    private fun collectCachedNullUrlMatchKeyIds(
        matchKeys: Set<String>,
        out: Map<String, EntryEntity>,
    ): Set<String> {
        if (nullUrlMatchKeyIdsByKey.isEmpty()) return emptySet()
        val candidateIds = LinkedHashSet<String>()
        for (key in matchKeys) {
            nullUrlMatchKeyIdsByKey[key]?.filterTo(candidateIds) { it !in out }
        }
        return candidateIds
    }

    private suspend fun ensureTombstonesLoaded():
        MutableMap<String, MutableMap<String, TombstoneEntity>> {
        val existing = tombstonesByType
        if (existing != null) return existing
        val grouped = HashMap<String, MutableMap<String, TombstoneEntity>>()
        for (tomb in dao.getAllTombstones()) {
            grouped
                .getOrPut(tomb.entityType.lowercase(Locale.ROOT)) { HashMap() }[tomb.naturalKey] =
                tomb
        }
        tombstonesByType = grouped
        return grouped
    }

    private suspend fun ensureFeedsLoaded(): MutableMap<String, FeedSourceEntity> {
        val existing = feedsById
        if (existing != null) return existing
        val allFeeds = dao.getAllFeedSources()
        val byId = HashMap<String, FeedSourceEntity>(allFeeds.size)
        val byCanon = HashMap<String, String>(allFeeds.size)
        for (src in allFeeds) {
            byId[src.collectionId] = src
            val canonUrl = canonicalizeSyncUrl(src.feedUrl)
            if (canonUrl.isNotEmpty()) {
                byCanon.putIfAbsent(canonUrl, src.collectionId)
            }
        }
        feedsById = byId
        feedIdByCanonUrl = byCanon
        return byId
    }
}

internal data class PollTelemetrySnapshot(
    val lastPolledAt: String?,
    val lastPolledBy: String?,
    val lastError: String?,
    val lastErrorBy: String?,
    val consecutiveFailures: Int,
)

internal fun normalizePollTelemetry(
    lastPolledAt: String?,
    lastPolledBy: String?,
    lastError: String?,
    lastErrorBy: String?,
    consecutiveFailures: Int,
): PollTelemetrySnapshot {
    val cleanError = lastError?.trim()?.takeIf { it.isNotEmpty() }
    val cleanErrorBy = cleanError?.let { lastErrorBy?.trim()?.takeIf { s -> s.isNotEmpty() } }
    return PollTelemetrySnapshot(
        lastPolledAt = lastPolledAt?.trim()?.takeIf { it.isNotEmpty() },
        lastPolledBy = lastPolledBy?.trim()?.takeIf { it.isNotEmpty() },
        lastError = cleanError,
        lastErrorBy = cleanErrorBy,
        consecutiveFailures = normalizeConsecutiveFailures(cleanError, consecutiveFailures),
    )
}

internal fun PollTelemetrySnapshot.normalized(): PollTelemetrySnapshot =
    normalizePollTelemetry(
        lastPolledAt = lastPolledAt,
        lastPolledBy = lastPolledBy,
        lastError = lastError,
        lastErrorBy = lastErrorBy,
        consecutiveFailures = consecutiveFailures,
    )

internal fun PollTelemetrySnapshot.toFfiPollTelemetrySnapshot(): FfiPollTelemetrySnapshot =
    FfiPollTelemetrySnapshot(
        lastPolledAt = lastPolledAt,
        lastPolledBy = lastPolledBy,
        lastError = lastError,
        lastErrorBy = lastErrorBy,
        consecutiveFailures = consecutiveFailures,
    )

internal fun FfiPollTelemetrySnapshot.toDomainPollTelemetry(): PollTelemetrySnapshot =
    PollTelemetrySnapshot(
        lastPolledAt = lastPolledAt,
        lastPolledBy = lastPolledBy,
        lastError = lastError,
        lastErrorBy = lastErrorBy,
        consecutiveFailures = consecutiveFailures,
    )

internal fun mergeSameSourcePollTelemetry(
    existing: PollTelemetrySnapshot,
    incoming: PollTelemetrySnapshot,
    configWins: Boolean,
    existingIsActive: Boolean,
    incomingIsActive: Boolean,
    nowMs: Long = System.currentTimeMillis(),
): PollTelemetrySnapshot =
    crdtResolveMergedPollTelemetry(
            existing = existing.toFfiPollTelemetrySnapshot(),
            incoming = incoming.toFfiPollTelemetrySnapshot(),
            nowMs = nowMs,
            configWins = configWins,
            urlChanged = false,
            unarchived = !existingIsActive && incomingIsActive,
        )
        .toDomainPollTelemetry()

internal fun sameOptionalTimestamp(a: String?, b: String?): Boolean {
    val cleanA = a?.trim()?.takeIf { it.isNotEmpty() }
    val cleanB = b?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanA == cleanB) return true
    if (cleanA == null || cleanB == null) return false
    val instA = parseIsoInstant(cleanA)
    val instB = parseIsoInstant(cleanB)
    return instA != null && instB != null && instA == instB
}

private fun EntryEntity.withNormalizedUrlMatchKey(): EntryEntity {
    val normalizedKey = url?.let(::canonicalizeUrlMatchKey)
    return if (urlMatchKey == normalizedKey) this else copy(urlMatchKey = normalizedKey)
}

internal suspend fun upsertEntryDirect(
    dao: RocheDao,
    entity: EntryEntity,
    existing: EntryEntity? = null,
) {
    val normalized = entity.withNormalizedUrlMatchKey()
    if (existing != null && normalized == existing) return
    if (existing == null) {
        if (dao.insertEntryIgnore(normalized) == SQLITE_IGNORE_ROW_ID) {
            dao.updateEntry(normalized)
        }
    } else {
        dao.updateEntry(normalized)
    }
}

internal suspend fun upsertEntryContentDirect(
    dao: RocheDao,
    content: EntryContentEntity,
    existing: EntryContentEntity? = null,
) {
    if (existing != null && content == existing) return
    if (existing == null) {
        if (dao.insertEntryContentIgnore(content) == SQLITE_IGNORE_ROW_ID) {
            dao.updateEntryContent(content)
        }
    } else {
        dao.updateEntryContent(content)
    }
}

internal suspend fun upsertEntryStateDirect(
    dao: RocheDao,
    state: EntryStateEntity,
    existing: EntryStateEntity? = null,
) {
    if (existing != null && state == existing) return
    val single = listOf(state)
    if (existing == null) {
        if (dao.insertEntryStatesIgnore(single).firstOrNull() == SQLITE_IGNORE_ROW_ID) {
            dao.updateEntryStates(single)
        }
    } else {
        dao.updateEntryStates(single)
    }
}

internal suspend fun upsertCollectionSpecDirect(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    existing: CollectionSpecEntity? = null,
): CollectionSpecEntity {
    val cleanSlug = spec.slug?.trim()?.takeIf { it.isNotEmpty() }
    val cleanRule = spec.ruleJson?.trim()?.takeIf { it.isNotEmpty() }
    val hasConflictingOwner =
        cleanSlug != null && dao.findOtherCollectionIdBySlug(cleanSlug, spec.collectionId) != null
    val safeSlug = if (hasConflictingOwner) null else cleanSlug
    val safeSpec = spec.copy(slug = safeSlug, ruleJson = cleanRule)
    if (existing == null) {
        if (dao.insertCollectionSpecIgnore(safeSpec) == SQLITE_IGNORE_ROW_ID) {
            dao.updateCollectionSpec(safeSpec)
        }
    } else if (safeSpec != existing) {
        dao.updateCollectionSpec(safeSpec)
    }
    return safeSpec
}

internal suspend fun flushEntriesBatch(
    dao: RocheDao,
    toInsert: List<EntryEntity>,
    toUpdate: List<EntryEntity>,
) {
    flushInsertAndUpdateBatch(
        toInsert = toInsert.map(EntryEntity::withNormalizedUrlMatchKey),
        toUpdate = toUpdate.map(EntryEntity::withNormalizedUrlMatchKey),
        insertIgnore = dao::insertEntriesIgnore,
        update = dao::updateEntries,
    )
}

internal suspend fun flushEntryContentsBatch(
    dao: RocheDao,
    toInsert: List<EntryContentEntity>,
    toUpdate: List<EntryContentEntity>,
) {
    flushInsertAndUpdateBatch(
        toInsert = toInsert,
        toUpdate = toUpdate,
        insertIgnore = dao::insertEntryContentsIgnore,
        update = dao::updateEntryContents,
    )
}

internal suspend fun flushEntryStatesBatch(
    dao: RocheDao,
    toInsert: List<EntryStateEntity>,
    toUpdate: List<EntryStateEntity>,
) {
    flushInsertAndUpdateBatch(
        toInsert = toInsert,
        toUpdate = toUpdate,
        insertIgnore = dao::insertEntryStatesIgnore,
        update = dao::updateEntryStates,
    )
}

internal suspend fun flushBoardsBatch(
    dao: RocheDao,
    toInsert: List<BoardEntity>,
    toUpdate: List<BoardEntity>,
) {
    flushInsertAndUpdateBatch(
        toInsert = toInsert,
        toUpdate = toUpdate,
        insertIgnore = dao::insertBoardsIgnore,
        update = dao::updateBoards,
    )
}

internal fun <K, V> partitionChangedRows(
    touchedKeys: Set<K>,
    originalByKey: Map<K, V>,
    workingByKey: Map<K, V>,
): Pair<List<V>, List<V>> {
    val toInsert = ArrayList<V>()
    val toUpdate = ArrayList<V>()
    for (key in touchedKeys) {
        val current = workingByKey[key] ?: continue
        val original = originalByKey[key]
        if (original == null) {
            toInsert.add(current)
        } else if (current != original) {
            toUpdate.add(current)
        }
    }
    return toInsert to toUpdate
}

private suspend fun <T> flushInsertAndUpdateBatch(
    toInsert: List<T>,
    toUpdate: List<T>,
    insertIgnore: suspend (List<T>) -> List<Long>,
    update: suspend (List<T>) -> Unit,
) {
    val fallbackUpdates = ArrayList<T>()
    for (chunk in toInsert.chunked(SYNC_BIND_CHUNK_SIZE)) {
        val rowIds = insertIgnore(chunk)
        for (idx in chunk.indices) {
            if (rowIds[idx] == SQLITE_IGNORE_ROW_ID) {
                fallbackUpdates.add(chunk[idx])
            }
        }
    }
    val allUpdates = if (fallbackUpdates.isEmpty()) toUpdate else toUpdate + fallbackUpdates
    for (chunk in allUpdates.chunked(SYNC_BIND_CHUNK_SIZE)) {
        update(chunk)
    }
}

internal data class TargetedInboxUrlLookup(
    val entriesById: Map<String, EntryEntity>,
    val urlIdentOwnerByCanonUrl: Map<String, String>,
)

internal suspend fun loadTargetedInboxEntriesByUrls(
    dao: RocheDao,
    canonUrls: Set<String>,
    extraEntryIds: Set<String> = emptySet(),
    txCtx: SyncTransactionContext? = null,
): TargetedInboxUrlLookup {
    val nonEmptyUrls = canonUrls.filter { it.isNotEmpty() }
    val matchKeys = LinkedHashSet<String>(nonEmptyUrls.size)
    val unindexedUrls = LinkedHashSet<String>()
    for (url in nonEmptyUrls) {
        val matchKey = canonicalizeUrlMatchKey(url)
        if (matchKey != null) matchKeys.add(matchKey) else unindexedUrls.add(url)
    }
    val urlIdentOwnerByCanonUrl = HashMap<String, String>()
    val lookupIds = LinkedHashSet<String>(extraEntryIds)
    for (chunk in nonEmptyUrls.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (ident in dao.getIdentifiersBySchemeValues(IDENT_SCHEME_URL, chunk)) {
            urlIdentOwnerByCanonUrl[ident.value] = ident.entryId
            lookupIds.add(ident.entryId)
        }
    }
    val entriesById = fetchTargetedInboxEntries(dao, lookupIds, matchKeys, unindexedUrls, txCtx)
    return TargetedInboxUrlLookup(entriesById, urlIdentOwnerByCanonUrl)
}

private suspend fun fetchTargetedInboxEntries(
    dao: RocheDao,
    lookupIds: Set<String>,
    matchKeys: Set<String>,
    unindexedUrls: Set<String>,
    txCtx: SyncTransactionContext?,
): Map<String, EntryEntity> {
    val entriesById = LinkedHashMap<String, EntryEntity>()
    addInboxEntriesByIds(dao, lookupIds, entriesById)
    addInboxEntriesByMatchKeys(dao, matchKeys, entriesById, txCtx)
    addUnindexedInboxEntries(dao, unindexedUrls, entriesById)
    return entriesById
}

private suspend fun addInboxEntriesByIds(
    dao: RocheDao,
    lookupIds: Set<String>,
    out: MutableMap<String, EntryEntity>,
) {
    for (chunk in lookupIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (entry in dao.getInboxStateEntriesByIds(chunk)) {
            out[entry.id] = entry
        }
    }
}

private suspend fun addInboxEntriesByMatchKeys(
    dao: RocheDao,
    matchKeys: Set<String>,
    out: MutableMap<String, EntryEntity>,
    txCtx: SyncTransactionContext?,
) {
    if (matchKeys.isEmpty()) return
    for (chunk in matchKeys.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (entry in dao.getInboxStateEntriesByUrlMatchKeys(chunk)) {
            out[entry.id] = entry
        }
    }
    if (txCtx != null) {
        txCtx.addNullUrlMatchKeyEntries(matchKeys, out)
    } else {
        for (entry in dao.getInboxStateEntriesWithNullUrlMatchKey()) {
            val key = entry.url?.let(::canonicalizeUrlMatchKey)
            if (key != null && key in matchKeys) {
                out.putIfAbsent(entry.id, entry)
            }
        }
    }
}

private suspend fun addUnindexedInboxEntries(
    dao: RocheDao,
    unindexedUrls: Set<String>,
    out: MutableMap<String, EntryEntity>,
) {
    if (unindexedUrls.isEmpty()) return
    for (entry in dao.getInboxStateEntriesWithUrl()) {
        if (canonicalizeSyncUrl(entry.url.orEmpty()) in unindexedUrls) {
            out.putIfAbsent(entry.id, entry)
        }
    }
}
