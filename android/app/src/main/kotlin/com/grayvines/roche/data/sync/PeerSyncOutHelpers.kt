package com.grayvines.roche.data.sync

import com.grayvines.roche.core.PROTECTED_SYSTEM_COLLECTION_IDS
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.CollectionEntryKeyRow
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.SQLITE_DELETE_CHUNK_SIZE
import com.grayvines.roche.data.local.entryHasCatalogHistory
import com.grayvines.roche.data.local.isDynamic
import uniffi.roche_core_ffi.FfiPollTelemetrySnapshot
import uniffi.roche_core_ffi.crdtNormalizePollTelemetry

private const val MAX_UTF8_BYTES_PER_CHAR = 3
private const val UTF8_CONT_MASK = 0xC0
private const val UTF8_CONT_PREFIX = 0x80
private const val MAX_MERGE_TARGET_HOPS = 16
private const val KEYSET_ID_PAGE_SIZE = 2_000

internal data class SentFeedSourceVersion(
    val hlc: String,
    val lastPolledAt: String,
    val lastError: String,
    val consecutiveFailures: Int,
)

internal data class SentBoardVersion(
    val hlc: String,
    val snapshotHlc: String,
    val lastPolledAt: String,
    val lastError: String = "",
    val consecutiveFailures: Int = 0,
)

internal fun FeedSourceEntity.toSentVersion(): SentFeedSourceVersion =
    SentFeedSourceVersion(
        hlc = hlc,
        lastPolledAt = lastPolledAt.orEmpty(),
        lastError = lastError.orEmpty(),
        consecutiveFailures = consecutiveFailures,
    )

internal fun BoardEntity.toSentVersion(): SentBoardVersion =
    SentBoardVersion(
        hlc = hlc,
        snapshotHlc = snapshotHlc,
        lastPolledAt = lastPolledAt.orEmpty(),
        lastError = lastError.orEmpty(),
        consecutiveFailures = consecutiveFailures,
    )

internal data class SkippedLocalOnlyDirtyRows(
    val entryHlcById: Map<String, String> = emptyMap(),
    val stateHlcById: Map<String, String> = emptyMap(),
    val feedSourceVersionById: Map<String, SentFeedSourceVersion> = emptyMap(),
    val membershipHlcByKey: Map<Pair<String, String>, String> = emptyMap(),
    val generatorHlcById: Map<String, String> = emptyMap(),
    val logHlcById: Map<String, String> = emptyMap(),
    val comparisonHlcById: Map<String, String> = emptyMap(),
    val tombstoneHlcByKey: Map<Pair<String, String>, String> = emptyMap(),
    val boardVersionById: Map<String, SentBoardVersion> = emptyMap(),
    val boardSnapshotHlcById: Map<String, String> = emptyMap(),
    val boardItemStateHlcByKey: Map<Pair<String, String>, String> = emptyMap(),
) {
    val hasAny: Boolean
        get() =
            listOf(
                    entryHlcById,
                    stateHlcById,
                    feedSourceVersionById,
                    membershipHlcByKey,
                    generatorHlcById,
                    logHlcById,
                    comparisonHlcById,
                    tombstoneHlcByKey,
                    boardVersionById,
                    boardSnapshotHlcById,
                    boardItemStateHlcByKey,
                )
                .any { it.isNotEmpty() }
}

internal data class DeferredOverflowRows(
    val membershipKeys: Set<Pair<String, String>> = emptySet(),
    val generatorIds: Set<String> = emptySet(),
    val logIds: Set<String> = emptySet(),
    val comparisonIds: Set<String> = emptySet(),
    val tombstoneKeys: Set<Pair<String, String>> = emptySet(),
    val boardIds: Set<String> = emptySet(),
    val boardSnapshotIds: Set<String> = emptySet(),
    val boardItemStateKeys: Set<Pair<String, String>> = emptySet(),
    val hasTruncatedDirtyPages: Boolean = false,
) {
    val hasNonBoardSnapshotOverflow: Boolean
        get() =
            hasTruncatedDirtyPages ||
                listOf(
                        membershipKeys,
                        generatorIds,
                        logIds,
                        comparisonIds,
                        tombstoneKeys,
                        boardIds,
                        boardItemStateKeys,
                    )
                    .any { it.isNotEmpty() }
}

internal data class UnloadedInitialOverflow(
    val entryIds: Set<String> = emptySet(),
    val membershipKeys: Set<Pair<String, String>> = emptySet(),
    val logIds: Set<String> = emptySet(),
    val comparisonIds: Set<String> = emptySet(),
)

internal data class CleanSliceLoadMeta<K>(
    val loadedKeys: Set<K>,
    val hitCap: Boolean,
    val deferredKeys: Set<K> = emptySet(),
)

internal data class MergeDeferralResult(
    val budgetEntries: List<EntryEntity>,
    val countOverflowIds: Set<String>,
    val byteOverflowIds: Set<String>,
    val quarantineDeferredIds: Set<String>,
)

/**
 * Truncates [raw] to at most [maxBytes] UTF-8 bytes without splitting a multi-byte UTF-8 sequence.
 */
internal fun truncateUtf8Bytes(raw: String, maxBytes: Int): String {
    if (maxBytes <= 0 || raw.isEmpty()) return ""
    if (raw.length <= maxBytes / MAX_UTF8_BYTES_PER_CHAR) return raw
    val utf8 = raw.toByteArray(Charsets.UTF_8)
    return if (utf8.size <= maxBytes) {
        raw
    } else {
        var end = maxBytes
        while (end > 0 && utf8[end].toInt() and UTF8_CONT_MASK == UTF8_CONT_PREFIX) {
            end--
        }
        String(utf8, 0, end, Charsets.UTF_8)
    }
}

internal fun normalizeOutgoingPollTelemetry(
    lastPolledAt: String?,
    lastPolledBy: String?,
    lastError: String?,
    lastErrorBy: String?,
    consecutiveFailures: Int,
): FfiPollTelemetrySnapshot =
    crdtNormalizePollTelemetry(
        FfiPollTelemetrySnapshot(
            lastPolledAt = lastPolledAt,
            lastPolledBy = lastPolledBy,
            lastError = lastError,
            lastErrorBy = lastErrorBy,
            consecutiveFailures = consecutiveFailures,
        )
    )

internal suspend fun followMergeTargetChain(
    dao: RocheDao,
    byId: MutableMap<String, EntryEntity>,
) {
    var pendingTargets = collectMissingMergeTargets(byId.values, byId)
    var hop = 0
    while (pendingTargets.isNotEmpty() && hop < MAX_MERGE_TARGET_HOPS) {
        val fetched = ArrayList<EntryEntity>(pendingTargets.size)
        for (chunk in pendingTargets.chunked(SQLITE_DELETE_CHUNK_SIZE)) {
            fetched.addAll(dao.getEntriesByIds(chunk))
        }
        if (fetched.isEmpty()) break
        fetched.forEach { byId[it.id] = it }
        pendingTargets = collectMissingMergeTargets(fetched, byId)
        hop++
    }
}

private fun collectMissingMergeTargets(
    entries: Collection<EntryEntity>,
    presentById: Map<String, EntryEntity>,
): List<String> {
    val missing = LinkedHashSet<String>()
    for (entry in entries) {
        val target = entry.mergedIntoId?.trim().orEmpty()
        if (target.isNotEmpty() && target !in presentById) {
            missing.add(target)
        }
    }
    return missing.toList()
}

internal fun collectMergeTargetChainIds(
    entriesById: Map<String, EntryEntity>,
    seedIds: Set<String>,
): Set<String> {
    if (seedIds.isEmpty()) return emptySet()
    val targets = HashSet<String>()
    var frontier = seedIds
    var hop = 0
    while (frontier.isNotEmpty() && hop < MAX_MERGE_TARGET_HOPS) {
        val next = HashSet<String>()
        for (id in frontier) {
            val target = entriesById[id]?.mergedIntoId?.trim().orEmpty()
            if (target.isNotEmpty() && targets.add(target)) {
                next.add(target)
            }
        }
        frontier = next
        hop++
    }
    return targets
}

internal fun computeMergeChainDepths(entries: List<EntryEntity>): Map<String, Int> {
    val targetsById = HashMap<String, String>()
    for (entry in entries) {
        val target = entry.mergedIntoId?.trim().orEmpty()
        if (target.isNotEmpty()) {
            targetsById[entry.id] = target
        }
    }
    if (targetsById.isEmpty()) return emptyMap()
    val depths = HashMap<String, Int>(entries.size)
    for (entry in entries) {
        depths[entry.id] = computeSingleMergeDepth(entry.id, targetsById)
    }
    return depths
}

private fun computeSingleMergeDepth(startId: String, targetsById: Map<String, String>): Int {
    var depth = 0
    var cur: String? = startId
    val seen = HashSet<String>()
    while (cur != null) {
        val next = targetsById[cur]
        if (next == null || !seen.add(cur)) break
        depth++
        cur = next
    }
    return depth
}

internal fun orderEntriesMergeTargetsFirst(entries: List<EntryEntity>): List<EntryEntity> {
    if (entries.all { it.mergedIntoId.isNullOrBlank() }) return entries
    val depths = computeMergeChainDepths(entries)
    return entries
        .withIndex()
        .sortedWith(
            compareBy<IndexedValue<EntryEntity>> { depths[it.value.id] ?: 0 }.thenBy { it.index }
        )
        .map { it.value }
}

internal fun deferMergedStubsInOverflow(
    initialBudgetEntries: List<EntryEntity>,
    countOverflowIds: Set<String>,
    byteOverflowIds: Set<String>,
    quarantinedIds: Set<String>,
): MergeDeferralResult {
    val hasAnyOverflow =
        countOverflowIds.isNotEmpty() || byteOverflowIds.isNotEmpty() || quarantinedIds.isNotEmpty()
    if (!hasAnyOverflow || initialBudgetEntries.all { it.mergedIntoId.isNullOrBlank() }) {
        return MergeDeferralResult(
            budgetEntries = initialBudgetEntries,
            countOverflowIds = countOverflowIds,
            byteOverflowIds = byteOverflowIds,
            quarantineDeferredIds = emptySet(),
        )
    }
    val remaining = ArrayList(initialBudgetEntries)
    val mutCount = LinkedHashSet(countOverflowIds)
    val mutByte = LinkedHashSet(byteOverflowIds)
    val mutQuarantine = LinkedHashSet<String>()
    var pass = 0
    while (pass < MAX_MERGE_TARGET_HOPS) {
        val moved = deferOneMergePass(remaining, mutCount, mutByte, quarantinedIds, mutQuarantine)
        if (!moved) break
        pass++
    }
    return MergeDeferralResult(
        budgetEntries = remaining,
        countOverflowIds = mutCount,
        byteOverflowIds = mutByte,
        quarantineDeferredIds = mutQuarantine,
    )
}

private fun deferOneMergePass(
    remaining: MutableList<EntryEntity>,
    mutCount: MutableSet<String>,
    mutByte: MutableSet<String>,
    quarantinedIds: Set<String>,
    mutQuarantine: MutableSet<String>,
): Boolean {
    var movedAny = false
    val iter = remaining.iterator()
    while (iter.hasNext()) {
        val entry = iter.next()
        val target = entry.mergedIntoId?.trim().orEmpty()
        if (target.isEmpty()) continue
        val destination =
            when {
                target in mutCount -> mutCount
                target in mutByte -> mutByte
                target in quarantinedIds || target in mutQuarantine -> mutQuarantine
                else -> null
            }
        if (destination != null) {
            iter.remove()
            destination.add(entry.id)
            movedAny = true
        }
    }
    return movedAny
}

internal suspend fun loadUnloadedInitialEntryIds(
    dao: RocheDao,
    loadedIds: Set<String>,
    unsyncedFeedIds: Set<String>,
    entryIdsInUnsyncedFeeds: Set<String>,
): Set<String> {
    if (dao.countAllEntries() <= loadedIds.size) return emptySet()
    val unloaded = LinkedHashSet<String>()
    var afterId = ""
    var hasMore = true
    while (hasMore) {
        val page = dao.getSyncableEntryIdsAfter(afterId, KEYSET_ID_PAGE_SIZE)
        if (page.isEmpty()) {
            hasMore = false
        } else {
            collectUnloadedPageIds(
                dao = dao,
                page = page,
                loadedIds = loadedIds,
                unsyncedFeedIds = unsyncedFeedIds,
                entryIdsInUnsyncedFeeds = entryIdsInUnsyncedFeeds,
                out = unloaded,
            )
            afterId = page.last()
            hasMore = page.size >= KEYSET_ID_PAGE_SIZE
        }
    }
    return unloaded
}

private suspend fun collectUnloadedPageIds(
    dao: RocheDao,
    page: List<String>,
    loadedIds: Set<String>,
    unsyncedFeedIds: Set<String>,
    entryIdsInUnsyncedFeeds: Set<String>,
    out: MutableSet<String>,
) {
    for (id in page) {
        if (id in loadedIds || id in PROTECTED_SYSTEM_COLLECTION_IDS || id in unsyncedFeedIds) {
            continue
        }
        val isInUnsyncedFeed = id in entryIdsInUnsyncedFeeds
        if (!isInUnsyncedFeed || hasCatalogHistoryForOverflow(dao, id)) {
            out.add(id)
        }
    }
}

private suspend fun hasCatalogHistoryForOverflow(dao: RocheDao, entryId: String): Boolean =
    dao.entryHasCatalogHistory(entryId) || dao.hasComparisonScopeRaw(entryId) != 0

internal suspend fun loadUnloadedInitialMemberships(
    dao: RocheDao,
    meta: CleanSliceLoadMeta<Pair<String, String>>,
    specsById: Map<String, CollectionSpecEntity>,
    unsyncedFeedIds: Set<String>,
    unloadedEntryIds: Set<String>,
): Set<Pair<String, String>> {
    if (!meta.hitCap) return emptySet()
    val extra = LinkedHashSet<Pair<String, String>>()
    var afterColId = ""
    var afterEntryId = ""
    var hasMore = true
    while (hasMore) {
        val page = dao.getCleanMembershipKeysAfter(afterColId, afterEntryId, KEYSET_ID_PAGE_SIZE)
        if (page.isEmpty()) {
            hasMore = false
        } else {
            collectUnloadedMembershipPage(
                page = page,
                loadedKeys = meta.loadedKeys,
                specsById = specsById,
                unsyncedFeedIds = unsyncedFeedIds,
                unloadedEntryIds = unloadedEntryIds,
                out = extra,
            )
            val last = page.last()
            afterColId = last.collectionId
            afterEntryId = last.entryId
            hasMore = page.size >= KEYSET_ID_PAGE_SIZE
        }
    }
    return extra
}

private fun collectUnloadedMembershipPage(
    page: List<CollectionEntryKeyRow>,
    loadedKeys: Set<Pair<String, String>>,
    specsById: Map<String, CollectionSpecEntity>,
    unsyncedFeedIds: Set<String>,
    unloadedEntryIds: Set<String>,
    out: MutableSet<Pair<String, String>>,
) {
    for (row in page) {
        val key = row.collectionId to row.entryId
        val coveredByEntryOverflow =
            row.collectionId in unloadedEntryIds || row.entryId in unloadedEntryIds
        val excluded =
            row.collectionId in unsyncedFeedIds ||
                row.entryId in unsyncedFeedIds ||
                specsById[row.collectionId]?.isDynamic == true
        if (key !in loadedKeys && !coveredByEntryOverflow && !excluded) {
            out.add(key)
        }
    }
}

internal suspend fun loadUnloadedInitialLogIds(
    dao: RocheDao,
    meta: CleanSliceLoadMeta<String>,
): Set<String> {
    if (!meta.hitCap) return emptySet()
    val extra = LinkedHashSet<String>()
    var afterId = ""
    var hasMore = true
    while (hasMore) {
        val page = dao.getCleanLogIdsAfter(afterId, KEYSET_ID_PAGE_SIZE)
        if (page.isEmpty()) {
            hasMore = false
        } else {
            page.filterTo(extra) { it !in meta.loadedKeys }
            afterId = page.last()
            hasMore = page.size >= KEYSET_ID_PAGE_SIZE
        }
    }
    return extra
}

internal suspend fun loadUnloadedInitialComparisonIds(
    dao: RocheDao,
    meta: CleanSliceLoadMeta<String>,
): Set<String> {
    if (!meta.hitCap) return meta.deferredKeys
    val extra = LinkedHashSet(meta.deferredKeys)
    var afterId = ""
    var hasMore = true
    while (hasMore) {
        val page = dao.getCleanComparisonIdsAfter(afterId, KEYSET_ID_PAGE_SIZE)
        if (page.isEmpty()) {
            hasMore = false
        } else {
            page.filterTo(extra) { it !in meta.loadedKeys }
            afterId = page.last()
            hasMore = page.size >= KEYSET_ID_PAGE_SIZE
        }
    }
    return extra
}

internal suspend fun acknowledgeSentAndDeferredRows(
    dao: RocheDao,
    sentBatch: TrackedOutgoingSyncBatch,
) {
    clearSentEntityAndGraphDirtyRows(dao, sentBatch)
    clearSentBoardDirtyRows(dao, sentBatch)
    clearSkippedLocalOnlyRows(dao, sentBatch.skippedLocalOnly)
    markDeferredOverflowDirty(dao, sentBatch)
}

private suspend fun clearSentEntityAndGraphDirtyRows(
    dao: RocheDao,
    sentBatch: TrackedOutgoingSyncBatch,
) {
    for ((id, hlc) in sentBatch.sentEntryHlcById) {
        dao.clearEntryDirtyIfSameHlc(id, hlc)
    }
    for ((id, hlc) in sentBatch.sentStateHlcById) {
        dao.clearEntryStateDirtyIfSameHlc(id, hlc)
    }
    for ((id, version) in sentBatch.sentFeedSourceVersionById) {
        dao.clearFeedSourceDirtyIfSameHlc(
            id = id,
            expectedHlc = version.hlc,
            expectedLastPolledAt = version.lastPolledAt,
            expectedLastError = version.lastError,
            expectedConsecutiveFailures = version.consecutiveFailures,
        )
    }
    for ((key, hlc) in sentBatch.sentMembershipHlcByKey) {
        dao.clearMemberDirtyIfSameHlc(key.first, key.second, hlc)
    }
    for ((colId, hlc) in sentBatch.sentGeneratorHlcById) {
        dao.clearGeneratorDirtyIfSameHlc(colId, hlc)
    }
    for ((id, hlc) in sentBatch.sentLogHlcById) {
        dao.clearLogDirtyIfSameHlc(id, hlc)
    }
    for ((id, hlc) in sentBatch.sentComparisonHlcById) {
        dao.clearComparisonDirtyIfSameHlc(id, hlc)
    }
    for ((key, hlc) in sentBatch.sentTombstoneHlcByKey) {
        dao.clearTombstoneDirtyIfSameHlc(key.first, key.second, hlc)
    }
}

private suspend fun clearSentBoardDirtyRows(
    dao: RocheDao,
    sentBatch: TrackedOutgoingSyncBatch,
) {
    for ((boardId, version) in sentBatch.sentBoardVersionById) {
        dao.clearBoardDirtyIfSameHlc(
            id = boardId,
            expectedHlc = version.hlc,
            expectedSnapshotHlc = version.snapshotHlc,
            expectedLastPolledAt = version.lastPolledAt,
            expectedLastError = version.lastError,
            expectedConsecutiveFailures = version.consecutiveFailures,
        )
    }
    for ((boardId, snapshotHlc) in sentBatch.sentBoardSnapshotHlcById) {
        dao.clearBoardSnapshotDirtyIfSameHlc(boardId, snapshotHlc)
    }
    for ((key, hlc) in sentBatch.sentBoardItemStateHlcByKey) {
        dao.clearBoardItemStateDirtyIfSameHlc(key.first, key.second, hlc)
    }
}

private suspend fun clearSkippedLocalOnlyRows(
    dao: RocheDao,
    skipped: SkippedLocalOnlyDirtyRows,
) {
    clearSkippedLocalOnlyEntriesAndGraph(dao, skipped)
    clearSkippedLocalOnlyBoards(dao, skipped)
}

private suspend fun clearSkippedLocalOnlyEntriesAndGraph(
    dao: RocheDao,
    skipped: SkippedLocalOnlyDirtyRows,
) {
    for ((id, hlc) in skipped.entryHlcById) {
        dao.clearEntryDirtyIfSameHlc(id, hlc)
    }
    for ((id, hlc) in skipped.stateHlcById) {
        dao.clearEntryStateDirtyIfSameHlc(id, hlc)
    }
    for ((id, version) in skipped.feedSourceVersionById) {
        dao.clearFeedSourceDirtyIfSameHlc(
            id = id,
            expectedHlc = version.hlc,
            expectedLastPolledAt = version.lastPolledAt,
            expectedLastError = version.lastError,
            expectedConsecutiveFailures = version.consecutiveFailures,
        )
    }
    for ((key, hlc) in skipped.membershipHlcByKey) {
        dao.clearMemberDirtyIfSameHlc(key.first, key.second, hlc)
    }
    for ((colId, hlc) in skipped.generatorHlcById) {
        dao.clearGeneratorDirtyIfSameHlc(colId, hlc)
    }
    for ((id, hlc) in skipped.logHlcById) {
        dao.clearLogDirtyIfSameHlc(id, hlc)
    }
    for ((id, hlc) in skipped.comparisonHlcById) {
        dao.clearComparisonDirtyIfSameHlc(id, hlc)
    }
    for ((key, hlc) in skipped.tombstoneHlcByKey) {
        dao.clearTombstoneDirtyIfSameHlc(key.first, key.second, hlc)
    }
}

private suspend fun clearSkippedLocalOnlyBoards(
    dao: RocheDao,
    skipped: SkippedLocalOnlyDirtyRows,
) {
    for ((boardId, version) in skipped.boardVersionById) {
        dao.clearBoardDirtyIfSameHlc(
            id = boardId,
            expectedHlc = version.hlc,
            expectedSnapshotHlc = version.snapshotHlc,
            expectedLastPolledAt = version.lastPolledAt,
            expectedLastError = version.lastError,
            expectedConsecutiveFailures = version.consecutiveFailures,
        )
    }
    for ((boardId, snapshotHlc) in skipped.boardSnapshotHlcById) {
        dao.clearBoardSnapshotDirtyIfSameHlc(boardId, snapshotHlc)
    }
    for ((key, hlc) in skipped.boardItemStateHlcByKey) {
        dao.clearBoardItemStateDirtyIfSameHlc(key.first, key.second, hlc)
    }
}

private suspend fun markDeferredOverflowDirty(
    dao: RocheDao,
    sentBatch: TrackedOutgoingSyncBatch,
) {
    if (sentBatch.markDeferredRowsDirty) {
        val deferredEntryIds =
            sentBatch.countOverflowEntryIds +
                sentBatch.byteOverflowEntryIds +
                sentBatch.quarantineDeferredEntryIds
        markEntriesAndChildrenDirty(dao, deferredEntryIds)
        markDeferredSliceRowsDirty(dao, sentBatch.deferredOverflow)
    } else if (sentBatch.countOverflowEntryIds.isNotEmpty()) {
        for (chunk in sentBatch.countOverflowEntryIds.chunked(SQLITE_DELETE_CHUNK_SIZE)) {
            dao.markEntriesDirty(chunk)
        }
    }
}

private suspend fun markEntriesAndChildrenDirty(
    dao: RocheDao,
    deferredEntryIds: Set<String>,
) {
    for (chunk in deferredEntryIds.chunked(SQLITE_DELETE_CHUNK_SIZE)) {
        dao.markEntriesDirty(chunk)
        dao.markEntryStatesDirtyForEntries(chunk)
        dao.markFeedSourcesDirtyForEntries(chunk)
        dao.markMembershipsDirtyForEntries(chunk)
        dao.markMembershipsDirtyForCollections(chunk)
        dao.markLogsDirtyForEntries(chunk)
        dao.markGeneratorsDirty(chunk)
        dao.markGeneratorsDirtyByCurrent(chunk)
    }
}

private suspend fun markDeferredSliceRowsDirty(
    dao: RocheDao,
    deferred: DeferredOverflowRows,
) {
    for ((colId, entryId) in deferred.membershipKeys) {
        dao.markCollectionEntryDirty(colId, entryId)
    }
    for (chunk in deferred.generatorIds.chunked(SQLITE_DELETE_CHUNK_SIZE)) {
        dao.markGeneratorsDirty(chunk)
    }
    for (chunk in deferred.logIds.chunked(SQLITE_DELETE_CHUNK_SIZE)) {
        dao.markConsumptionLogsDirty(chunk)
    }
    for (chunk in deferred.comparisonIds.chunked(SQLITE_DELETE_CHUNK_SIZE)) {
        dao.markComparisonsDirty(chunk)
    }
    for ((entityType, naturalKey) in deferred.tombstoneKeys) {
        dao.markTombstoneDirty(entityType, naturalKey)
    }
    for (chunk in deferred.boardIds.chunked(SQLITE_DELETE_CHUNK_SIZE)) {
        dao.markBoardsDirty(chunk)
    }
    for (chunk in deferred.boardSnapshotIds.chunked(SQLITE_DELETE_CHUNK_SIZE)) {
        dao.markBoardSnapshotsDirty(chunk)
    }
    for ((boardId, externalId) in deferred.boardItemStateKeys) {
        dao.markBoardItemStateDirty(boardId, externalId)
    }
}
