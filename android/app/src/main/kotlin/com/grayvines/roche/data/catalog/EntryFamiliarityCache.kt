@file:Suppress("TooManyFunctions")

package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.parseSqliteOrRfc3339Instant
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.toSafeEpochMilli
import com.grayvines.roche.data.local.AlbumCompletionMetaRow
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.EntryFamiliarityCacheEntity
import com.grayvines.roche.data.local.EntryFamiliarityCacheMetaEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.followMergedIdInDao
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.ListStatusFilter
import com.grayvines.roche.ranking.EpRankingEngine
import uniffi.roche_core.AlbumTrackPlay
import uniffi.roche_core_ffi.FfiAlbumCompletionInput
import uniffi.roche_core_ffi.FfiAlbumConsumptionSummary
import uniffi.roche_core_ffi.albumInferCompletions
import uniffi.roche_core_ffi.albumInferCompletionsBatch

private const val FAMILIARITY_MEMBER_IN_THRESHOLD = 1_000
private const val FAMILIARITY_UPSERT_CHUNK_SIZE = 200
private const val MILLIS_PER_SECOND = 1_000L
private const val TABLE_CONSUMPTION_LOG = "consumption_log"
private const val TABLE_ENTRIES = "entries"
private const val TABLE_COLLECTION_ENTRIES = "collection_entries"

internal data class FamiliarityScopeRefreshResult(
    val inMemoryByKind: Map<EntryKind, Map<String, EpRankingEngine.EntryFamiliarity>>,
    val cachedOnlyKinds: List<EntryKind>,
    val unpersistedKinds: Set<EntryKind>,
)

private data class ScopeRefreshOutcome(
    val inMemoryMap: Map<String, EpRankingEngine.EntryFamiliarity>?,
    val persisted: Boolean,
)

private data class AlbumRawActivitySnapshot(
    val inputs: List<FfiAlbumCompletionInput>,
    val undatedDirectByAlbum: Map<String, Int>,
)

private data class SingleAlbumSnapshot(
    val canonId: String,
    val meta: AlbumCompletionMetaRow?,
    val directMs: List<Long>,
    val trackPlays: List<AlbumTrackPlay>,
)

/**
 * Infers direct + imputed completion events for a single album entry using the shared Rust
 * heuristic (`roche_core::album_completion`). Reusable beyond ranking familiarity (e.g. future
 * diary/UI features).
 */
internal suspend fun inferAlbumConsumptionSummary(
    dao: RocheDao,
    albumId: String,
): FfiAlbumConsumptionSummary {
    val snapshot = dao.executeInReadTransaction {
        val canonId = followMergedIdInDao(dao, albumId) ?: albumId
        val meta = dao.getAlbumMetadataById(canonId)
        if (meta == null) {
            SingleAlbumSnapshot(canonId, null, emptyList(), emptyList())
        } else {
            val directMs =
                dao.getDirectConsumedTimestampsForEntry(canonId).mapNotNull(::parseTsStringToMillis)
            val trackPlays =
                dao.getChildSongConsumedPlaysForAlbum(canonId).mapNotNull { row ->
                    parseTsStringToMillis(row.ts)?.let { tsMs ->
                        AlbumTrackPlay(trackId = row.trackId, tsMs = tsMs)
                    }
                }
            SingleAlbumSnapshot(canonId, meta, directMs, trackPlays)
        }
    }
    val meta =
        snapshot.meta
            ?: return FfiAlbumConsumptionSummary(
                albumId = snapshot.canonId,
                completionCount = 0u,
                lastCompletionMs = null,
                completions = emptyList(),
            )
    return albumInferCompletions(
        FfiAlbumCompletionInput(
            albumId = meta.albumId,
            title = meta.title,
            metadataJson = meta.metadataJson,
            linkedChildSongCount = meta.linkedChildSongCount.coerceAtLeast(0).toUInt(),
            trackPlays = snapshot.trackPlays,
            directCompletionTsMs = snapshot.directMs,
        )
    )
}

internal suspend fun loadFamiliaritySignalsForCollection(
    dao: RocheDao,
    memberIds: List<String>,
    knownKinds: List<EntryKind>,
    writeLock: DbWriteLock?,
): Map<String, EpRankingEngine.EntryFamiliarity> {
    if (memberIds.isEmpty()) return emptyMap()
    val kinds = resolveCollectionKindsForFamiliarity(dao, memberIds, knownKinds)
    if (kinds.isEmpty()) return emptyMap()
    val refresh = refreshFamiliarityScopes(dao, kinds, writeLock)
    return readFamiliaritySignalsForMembers(dao, memberIds, refresh)
}

internal suspend fun loadTopFamiliarUncomparedForKind(
    dao: RocheDao,
    kind: EntryKind,
    statusMode: String,
    comparedIds: Set<String>,
    comparedJson: String?,
    limit: Int,
    writeLock: DbWriteLock?,
): Pair<List<String>, FamiliarityScopeRefreshResult> {
    val refresh = refreshFamiliarityScopes(dao, listOf(kind), writeLock)
    if (limit <= 0) return emptyList<String>() to refresh
    val candidates =
        if (kind in refresh.unpersistedKinds) {
            val rawMap = refresh.inMemoryByKind[kind].orEmpty()
            val allowed =
                filterKindFallbackCandidates(
                    dao,
                    kind,
                    statusMode,
                    comparedIds,
                    comparedJson,
                    rawMap,
                )
            selectTopIdsFromMap(allowed, limit)
        } else {
            val byCount =
                dao.getTopFamiliarIdsByKind(kind.wireValue, statusMode, comparedJson, limit)
            val byRecent =
                dao.getTopRecentFamiliarIdsByKind(kind.wireValue, statusMode, comparedJson, limit)
            mergeTopIds(byCount, byRecent, limit)
        }
    return candidates to refresh
}

internal suspend fun loadTopFamiliarUncomparedForManualCollection(
    dao: RocheDao,
    collectionId: String,
    kinds: List<EntryKind>,
    statusMode: String,
    comparedIds: Set<String>,
    comparedJson: String?,
    limit: Int,
    writeLock: DbWriteLock?,
): Pair<List<String>, FamiliarityScopeRefreshResult> {
    val dedupKinds = kinds.distinct()
    if (dedupKinds.isEmpty()) {
        return emptyList<String>() to
            FamiliarityScopeRefreshResult(emptyMap(), emptyList(), emptySet())
    }
    val refresh = refreshFamiliarityScopes(dao, dedupKinds, writeLock)
    if (limit <= 0) return emptyList<String>() to refresh
    val candidates =
        if (refresh.unpersistedKinds.isNotEmpty()) {
            val allowedMembers =
                dao.getColMemberIdsByStatus(collectionId, statusMode, comparedJson).toHashSet()
            val filtered =
                collectManualFallbackCandidates(dao, refresh, allowedMembers, comparedIds)
            selectTopIdsFromMap(filtered, limit)
        } else {
            val kindWires = dedupKinds.map { it.wireValue }
            val byCount =
                dao.getTopFamiliarIdsInCollection(
                    collectionId = collectionId,
                    kinds = kindWires,
                    statusMode = statusMode,
                    comparedJson = comparedJson,
                    limit = limit,
                )
            val byRecent =
                dao.getTopRecentFamiliarIdsInCollection(
                    collectionId = collectionId,
                    kinds = kindWires,
                    statusMode = statusMode,
                    comparedJson = comparedJson,
                    limit = limit,
                )
            mergeTopIds(byCount, byRecent, limit)
        }
    return candidates to refresh
}

internal suspend fun readFamiliaritySignalsForMembers(
    dao: RocheDao,
    memberIds: List<String>,
    refresh: FamiliarityScopeRefreshResult,
): Map<String, EpRankingEngine.EntryFamiliarity> {
    if (memberIds.isEmpty()) return emptyMap()
    val memberSet = memberIds.toHashSet()
    val out = HashMap<String, EpRankingEngine.EntryFamiliarity>(memberIds.size)
    collectInMemorySignalsForMembers(refresh.inMemoryByKind, memberSet, out)
    if (refresh.cachedOnlyKinds.isEmpty()) return out

    val kindWires = refresh.cachedOnlyKinds.map { it.wireValue }
    val rows =
        if (memberIds.size <= FAMILIARITY_MEMBER_IN_THRESHOLD) {
            loadFamiliarityEntitiesByIdsChunked(dao, memberIds, kindWires)
        } else {
            dao.getFamiliarityByKinds(kindWires)
        }
    mergeCachedFamiliarityRows(rows, memberSet, out)
    return out
}

private suspend fun filterKindFallbackCandidates(
    dao: RocheDao,
    kind: EntryKind,
    statusMode: String,
    comparedIds: Set<String>,
    comparedJson: String?,
    rawMap: Map<String, EpRankingEngine.EntryFamiliarity>,
): Map<String, EpRankingEngine.EntryFamiliarity> {
    val uncomparedKeys = rawMap.keys.filter { it !in comparedIds }
    if (uncomparedKeys.isEmpty()) return emptyMap()
    val needsStatusFilter =
        statusMode != ListStatusFilter.ALL.wireValue &&
            (kind == EntryKind.ALBUM || statusMode != ListStatusFilter.ENGAGED.wireValue)
    val allowedSet =
        if (!needsStatusFilter) {
            uncomparedKeys.toHashSet()
        } else {
            val matched = HashSet<String>(uncomparedKeys.size)
            for (chunk in uncomparedKeys.chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
                matched.addAll(dao.filterEntryIdsByStatus(chunk, statusMode, comparedJson))
            }
            matched
        }
    return rawMap.filterKeys { it in allowedSet }
}

private suspend fun collectManualFallbackCandidates(
    dao: RocheDao,
    refresh: FamiliarityScopeRefreshResult,
    allowedMembers: Set<String>,
    comparedIds: Set<String>,
): Map<String, EpRankingEngine.EntryFamiliarity> {
    val eligibleMembers =
        if (comparedIds.isEmpty()) allowedMembers else allowedMembers - comparedIds
    if (eligibleMembers.isEmpty()) return emptyMap()
    val out = HashMap<String, EpRankingEngine.EntryFamiliarity>()
    collectInMemorySignalsForMembers(refresh.inMemoryByKind, eligibleMembers, out)
    if (refresh.cachedOnlyKinds.isNotEmpty()) {
        val rows = dao.getFamiliarityByKinds(refresh.cachedOnlyKinds.map { it.wireValue })
        mergeCachedFamiliarityRows(rows, eligibleMembers, out)
    }
    return out
}

private fun collectInMemorySignalsForMembers(
    inMemoryByKind: Map<EntryKind, Map<String, EpRankingEngine.EntryFamiliarity>>,
    memberSet: Set<String>,
    out: MutableMap<String, EpRankingEngine.EntryFamiliarity>,
) {
    for (map in inMemoryByKind.values) {
        for ((id, sig) in map) {
            if (id in memberSet && sig.playCount > 0) out[id] = sig
        }
    }
}

private fun mergeCachedFamiliarityRows(
    rows: List<EntryFamiliarityCacheEntity>,
    memberSet: Set<String>,
    out: MutableMap<String, EpRankingEngine.EntryFamiliarity>,
) {
    for (row in rows) {
        if (row.entryId in memberSet && row.entryId !in out && row.playCount > 0) {
            out[row.entryId] =
                EpRankingEngine.EntryFamiliarity(
                    playCount = row.playCount,
                    lastConsumedMs = row.lastConsumedMs,
                )
        }
    }
}

private suspend fun resolveCollectionKindsForFamiliarity(
    dao: RocheDao,
    memberIds: List<String>,
    knownKinds: List<EntryKind>,
): List<EntryKind> {
    if (knownKinds.isNotEmpty()) return knownKinds.distinct()
    val kinds = LinkedHashSet<EntryKind>()
    for (chunk in memberIds.chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
        for (row in dao.getActiveEntryKindsByIds(chunk)) {
            kinds.add(EntryKind.fromWireValue(row.kind))
        }
    }
    return kinds.toList()
}

private suspend fun refreshFamiliarityScopes(
    dao: RocheDao,
    kinds: List<EntryKind>,
    writeLock: DbWriteLock?,
): FamiliarityScopeRefreshResult {
    val inMemoryByKind = HashMap<EntryKind, Map<String, EpRankingEngine.EntryFamiliarity>>()
    val cachedOnlyKinds = ArrayList<EntryKind>(kinds.size)
    val unpersistedKinds = HashSet<EntryKind>()
    for (kind in kinds) {
        val outcome = ensureFamiliarityScopeFresh(dao, kind, writeLock)
        if (outcome.inMemoryMap != null) {
            inMemoryByKind[kind] = outcome.inMemoryMap
            if (!outcome.persisted) {
                unpersistedKinds.add(kind)
            }
        } else {
            cachedOnlyKinds.add(kind)
        }
    }
    return FamiliarityScopeRefreshResult(
        inMemoryByKind = inMemoryByKind,
        cachedOnlyKinds = cachedOnlyKinds,
        unpersistedKinds = unpersistedKinds,
    )
}

private suspend fun ensureFamiliarityScopeFresh(
    dao: RocheDao,
    kind: EntryKind,
    writeLock: DbWriteLock?,
): ScopeRefreshOutcome {
    val scope = familiarityScopeForKind(kind)
    val includeMemberships = kind == EntryKind.ALBUM
    val expectedVersion = EpRankingEngine.FAMILIARITY_CACHE_VERSION

    // Perform revision check and raw DB snapshot inside a single consistent read transaction,
    // releasing the transaction before CPU-bound Rust FFI album clustering.
    var snapshotRevision = ""
    var directResult: Map<String, EpRankingEngine.EntryFamiliarity>? = null
    var albumSnapshot: AlbumRawActivitySnapshot? = null
    val cacheHit = dao.executeInReadTransaction {
        val currentRev = computeFamiliaritySourceRevision(dao, includeMemberships)
        snapshotRevision = currentRev
        val meta = dao.getFamiliarityMeta(scope)
        val isHit =
            meta != null &&
                meta.cacheVersion == expectedVersion &&
                meta.sourceRevision == currentRev
        if (!isHit) {
            if (kind == EntryKind.ALBUM) {
                albumSnapshot = loadAlbumRawActivityInReadTx(dao)
            } else {
                directResult = computeDirectFamiliarityFromDao(dao, kind)
            }
        }
        isHit
    }
    if (cacheHit) {
        return ScopeRefreshOutcome(inMemoryMap = null, persisted = true)
    }

    val computed =
        if (kind == EntryKind.ALBUM) {
            summarizeAlbumCompletionBatch(albumSnapshot)
        } else {
            directResult.orEmpty()
        }
    val persisted =
        persistFamiliarityScopeBestEffort(
            dao = dao,
            kind = kind,
            scope = scope,
            expectedVersion = expectedVersion,
            sourceRevision = snapshotRevision,
            includeMemberships = includeMemberships,
            entries = computed,
            writeLock = writeLock,
        )
    return ScopeRefreshOutcome(inMemoryMap = computed, persisted = persisted)
}

@Suppress("LongParameterList")
private suspend fun persistFamiliarityScopeBestEffort(
    dao: RocheDao,
    kind: EntryKind,
    scope: String,
    expectedVersion: Long,
    sourceRevision: String,
    includeMemberships: Boolean,
    entries: Map<String, EpRankingEngine.EntryFamiliarity>,
    writeLock: DbWriteLock?,
): Boolean {
    var persisted = false
    val writeOp: suspend () -> Unit = {
        runSuspendCatching {
            dao.executeInTransaction {
                val latestRev = computeFamiliaritySourceRevision(dao, includeMemberships)
                val existingMeta = dao.getFamiliarityMeta(scope)
                val alreadyPersisted =
                    existingMeta != null &&
                        existingMeta.cacheVersion == expectedVersion &&
                        existingMeta.sourceRevision == sourceRevision
                if (latestRev == sourceRevision && !alreadyPersisted) {
                    writeScopeRowsInTx(dao, kind, scope, expectedVersion, sourceRevision, entries)
                    persisted = true
                } else if (alreadyPersisted && latestRev == sourceRevision) {
                    persisted = true
                }
            }
        }
    }
    if (writeLock != null) {
        writeLock.tryWithLock(writeOp)
    } else {
        writeOp()
    }
    return persisted
}

@Suppress("LongParameterList")
private suspend fun writeScopeRowsInTx(
    dao: RocheDao,
    kind: EntryKind,
    scope: String,
    expectedVersion: Long,
    sourceRevision: String,
    entries: Map<String, EpRankingEngine.EntryFamiliarity>,
) {
    dao.deleteFamiliarityByKind(kind.wireValue)
    val entities =
        entries.entries.map { (id, sig) ->
            EntryFamiliarityCacheEntity(
                entryId = id,
                entryKind = kind.wireValue,
                playCount = sig.playCount,
                lastConsumedMs = sig.lastConsumedMs,
            )
        }
    for (chunk in entities.chunked(FAMILIARITY_UPSERT_CHUNK_SIZE)) {
        dao.upsertFamiliarityEntries(chunk)
    }
    dao.upsertFamiliarityMeta(
        EntryFamiliarityCacheMetaEntity(
            cacheScope = scope,
            cacheVersion = expectedVersion,
            sourceRevision = sourceRevision,
            updatedAt = System.currentTimeMillis() / MILLIS_PER_SECOND,
        )
    )
}

private suspend fun computeFamiliaritySourceRevision(
    dao: RocheDao,
    includeMemberships: Boolean,
): String {
    var logRev = 0L
    var entryRev = 0L
    var memberRev = 0L
    for (row in dao.getFamiliarityTableRevisions()) {
        when (row.tableName) {
            TABLE_CONSUMPTION_LOG -> logRev = row.revision
            TABLE_ENTRIES -> entryRev = row.revision
            TABLE_COLLECTION_ENTRIES -> memberRev = row.revision
        }
    }
    return if (includeMemberships) {
        "cl$logRev:en$entryRev:ce$memberRev"
    } else {
        "cl$logRev:en$entryRev"
    }
}

private suspend fun computeDirectFamiliarityFromDao(
    dao: RocheDao,
    kind: EntryKind,
): Map<String, EpRankingEngine.EntryFamiliarity> {
    val rows =
        if (kind == EntryKind.SONG) {
            dao.getDirectSongConsumedAgg()
        } else {
            dao.getDirectConsumedAggByKind(kind.wireValue)
        }
    val out = HashMap<String, EpRankingEngine.EntryFamiliarity>(rows.size)
    for (row in rows) {
        if (row.playCount > 0) {
            out[row.entryId] =
                EpRankingEngine.EntryFamiliarity(
                    playCount = row.playCount,
                    lastConsumedMs = parseTsStringToMillis(row.lastConsumedTs),
                )
        }
    }
    return out
}

private suspend fun loadAlbumRawActivityInReadTx(dao: RocheDao): AlbumRawActivitySnapshot {
    val directByAlbum = HashMap<String, MutableList<Long>>()
    val undatedDirectByAlbum = HashMap<String, Int>()
    for (row in dao.getDirectAlbumConsumedTimestamps()) {
        val tsMs = parseTsStringToMillis(row.ts)
        if (tsMs != null) {
            directByAlbum.getOrPut(row.entryId) { ArrayList() }.add(tsMs)
        } else {
            undatedDirectByAlbum[row.entryId] = (undatedDirectByAlbum[row.entryId] ?: 0) + 1
        }
    }
    val playsByAlbum = HashMap<String, MutableList<AlbumTrackPlay>>()
    for (row in dao.getAlbumChildSongConsumedPlays()) {
        val tsMs = parseTsStringToMillis(row.ts) ?: continue
        playsByAlbum
            .getOrPut(row.albumId) { ArrayList() }
            .add(AlbumTrackPlay(trackId = row.trackId, tsMs = tsMs))
    }
    val activeIds =
        LinkedHashSet<String>(directByAlbum.size + undatedDirectByAlbum.size + playsByAlbum.size)
    activeIds.addAll(directByAlbum.keys)
    activeIds.addAll(undatedDirectByAlbum.keys)
    activeIds.addAll(playsByAlbum.keys)
    if (activeIds.isEmpty()) {
        return AlbumRawActivitySnapshot(emptyList(), emptyMap())
    }
    val inputs = buildAlbumCompletionInputs(dao, activeIds.toList(), playsByAlbum, directByAlbum)
    return AlbumRawActivitySnapshot(inputs = inputs, undatedDirectByAlbum = undatedDirectByAlbum)
}

private suspend fun buildAlbumCompletionInputs(
    dao: RocheDao,
    activeIds: List<String>,
    playsByAlbum: Map<String, List<AlbumTrackPlay>>,
    directByAlbum: Map<String, List<Long>>,
): List<FfiAlbumCompletionInput> {
    val inputs = ArrayList<FfiAlbumCompletionInput>(activeIds.size)
    for (chunk in activeIds.chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
        for (meta in dao.getAlbumMetadataForIds(chunk)) {
            inputs.add(
                FfiAlbumCompletionInput(
                    albumId = meta.albumId,
                    title = meta.title,
                    metadataJson = meta.metadataJson,
                    linkedChildSongCount = meta.linkedChildSongCount.coerceAtLeast(0).toUInt(),
                    trackPlays = playsByAlbum[meta.albumId].orEmpty(),
                    directCompletionTsMs = directByAlbum[meta.albumId].orEmpty(),
                )
            )
        }
    }
    return inputs
}

private fun summarizeAlbumCompletionBatch(
    snapshot: AlbumRawActivitySnapshot?
): Map<String, EpRankingEngine.EntryFamiliarity> {
    if (snapshot == null || snapshot.inputs.isEmpty()) return emptyMap()
    val summaries = albumInferCompletionsBatch(snapshot.inputs)
    val out = HashMap<String, EpRankingEngine.EntryFamiliarity>(summaries.size)
    for (summary in summaries) {
        val baseCount = summary.completionCount.coerceAtMost(Int.MAX_VALUE.toUInt()).toInt()
        val undated = snapshot.undatedDirectByAlbum[summary.albumId] ?: 0
        val total =
            (baseCount.toLong() + undated.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (total > 0) {
            out[summary.albumId] =
                EpRankingEngine.EntryFamiliarity(
                    playCount = total,
                    lastConsumedMs = summary.lastCompletionMs,
                )
        }
    }
    return out
}

private suspend fun loadFamiliarityEntitiesByIdsChunked(
    dao: RocheDao,
    ids: List<String>,
    kinds: List<String>,
): List<EntryFamiliarityCacheEntity> {
    val out = ArrayList<EntryFamiliarityCacheEntity>(ids.size)
    val bindLimit = (CATALOG_SQL_BIND_CHUNK_SIZE - kinds.size).coerceAtLeast(1)
    for (chunk in ids.distinct().chunked(bindLimit)) {
        out.addAll(dao.getFamiliarityByIdsAndKinds(chunk, kinds))
    }
    return out
}

private fun selectTopIdsFromMap(
    candidates: Map<String, EpRankingEngine.EntryFamiliarity>,
    limit: Int,
): List<String> {
    if (candidates.isEmpty() || limit <= 0) return emptyList()
    val byCount = ArrayList<Pair<String, EpRankingEngine.EntryFamiliarity>>(limit)
    val byRecent = ArrayList<Pair<String, Long>>(limit)
    for ((id, sig) in candidates) {
        if (sig.playCount <= 0) continue
        insertTopByCount(byCount, limit, id to sig)
        val ts = sig.lastConsumedMs
        if (ts != null) {
            insertTopByRecent(byRecent, limit, id to ts)
        }
    }
    return mergeTopIds(byCount.map { it.first }, byRecent.map { it.first }, limit)
}

private fun insertTopByCount(
    buf: MutableList<Pair<String, EpRankingEngine.EntryFamiliarity>>,
    limit: Int,
    item: Pair<String, EpRankingEngine.EntryFamiliarity>,
) {
    if (buf.size == limit && compareCountDesc(item, buf[limit - 1]) >= 0) return
    var pos = buf.size
    while (pos > 0 && compareCountDesc(item, buf[pos - 1]) < 0) {
        pos -= 1
    }
    if (pos < limit) {
        if (buf.size == limit) buf.removeAt(limit - 1)
        buf.add(pos, item)
    }
}

private fun compareCountDesc(
    a: Pair<String, EpRankingEngine.EntryFamiliarity>,
    b: Pair<String, EpRankingEngine.EntryFamiliarity>,
): Int {
    val countCmp = b.second.playCount.compareTo(a.second.playCount)
    if (countCmp != 0) return countCmp
    val tsCmp =
        (b.second.lastConsumedMs ?: Long.MIN_VALUE).compareTo(
            a.second.lastConsumedMs ?: Long.MIN_VALUE
        )
    return if (tsCmp != 0) tsCmp else a.first.compareTo(b.first)
}

private fun insertTopByRecent(
    buf: MutableList<Pair<String, Long>>,
    limit: Int,
    item: Pair<String, Long>,
) {
    if (buf.size == limit && compareRecentDesc(item, buf[limit - 1]) >= 0) return
    var pos = buf.size
    while (pos > 0 && compareRecentDesc(item, buf[pos - 1]) < 0) {
        pos -= 1
    }
    if (pos < limit) {
        if (buf.size == limit) buf.removeAt(limit - 1)
        buf.add(pos, item)
    }
}

private fun compareRecentDesc(a: Pair<String, Long>, b: Pair<String, Long>): Int {
    val tsCmp = b.second.compareTo(a.second)
    return if (tsCmp != 0) tsCmp else a.first.compareTo(b.first)
}

private fun mergeTopIds(
    byCount: List<String>,
    byRecent: List<String>,
    limit: Int,
): List<String> {
    val halfLimit = (limit / 2).coerceAtLeast(1)
    val merged = LinkedHashSet<String>(limit)
    for (id in byRecent) {
        if (merged.size < halfLimit) merged.add(id)
    }
    for (id in byCount) {
        if (merged.size < limit) merged.add(id)
    }
    for (id in byRecent) {
        if (merged.size < limit) merged.add(id)
    }
    return merged.toList()
}

private fun familiarityScopeForKind(kind: EntryKind): String =
    if (kind == EntryKind.ALBUM) "album" else "direct:${kind.wireValue}"

private fun parseTsStringToMillis(raw: String?): Long? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    return parseSqliteOrRfc3339Instant(trimmed)?.toSafeEpochMilli()
}
