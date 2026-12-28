package com.grayvines.roche.data.sync

import com.grayvines.roche.core.PROTECTED_SYSTEM_COLLECTION_IDS
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.data.catalog.decodeComparisonOrdering
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.CollectionEntryKeyRow
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.SQLITE_DELETE_CHUNK_SIZE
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
) {
    fun matches(row: FeedSourceEntity): Boolean =
        row.hlc == hlc &&
            row.lastPolledAt.orEmpty() == lastPolledAt &&
            row.lastError.orEmpty() == lastError &&
            row.consecutiveFailures == consecutiveFailures
}

internal data class SentBoardVersion(
    val hlc: String,
    val snapshotHlc: String,
    val lastPolledAt: String,
    val lastError: String = "",
    val consecutiveFailures: Int = 0,
) {
    fun matches(row: BoardEntity): Boolean =
        row.hlc == hlc &&
            row.snapshotHlc == snapshotHlc &&
            row.lastPolledAt.orEmpty() == lastPolledAt &&
            row.lastError.orEmpty() == lastError &&
            row.consecutiveFailures == consecutiveFailures
}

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
    val feedLinkHlcByKey: Map<Pair<String, String>, String> = emptyMap(),
    val entryLinkHlcByKey: Map<Pair<String, String>, String> = emptyMap(),
    val rebroadcastLinkHlcByKey: Map<Pair<String, String>, String> = emptyMap(),
    val rebroadcastCueHlcById: Map<String, String> = emptyMap(),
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
                    feedLinkHlcByKey,
                    entryLinkHlcByKey,
                    rebroadcastLinkHlcByKey,
                    rebroadcastCueHlcById,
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
    val feedLinkKeys: Set<Pair<String, String>> = emptySet(),
    val entryLinkKeys: Set<Pair<String, String>> = emptySet(),
    val rebroadcastLinkKeys: Set<Pair<String, String>> = emptySet(),
    val rebroadcastCueIds: Set<String> = emptySet(),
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
                        feedLinkKeys,
                        entryLinkKeys,
                        rebroadcastLinkKeys,
                        rebroadcastCueIds,
                    )
                    .any { it.isNotEmpty() }
}

internal data class UnloadedInitialOverflow(
    val entryIds: Set<String> = emptySet(),
    val membershipKeys: Set<Pair<String, String>> = emptySet(),
    val logIds: Set<String> = emptySet(),
    val comparisonIds: Set<String> = emptySet(),
    val feedLinkKeys: Set<Pair<String, String>> = emptySet(),
    val entryLinkKeys: Set<Pair<String, String>> = emptySet(),
    val rebroadcastLinkKeys: Set<Pair<String, String>> = emptySet(),
    val rebroadcastCueIds: Set<String> = emptySet(),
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

internal class OutgoingBatchCaches {
    private val decodedOrderingsById = HashMap<String, List<List<String>>?>()
    private val syncableItemUrlByEntryId = HashMap<String, Boolean>()
    private var comparisonCatalogRefIds: Set<String>? = null

    fun decodeOrdering(comp: ComparisonEntity): List<List<String>>? =
        decodeOrderingById(comp.id, comp.orderingJson)

    fun isEntryUrlSyncable(entry: EntryEntity): Boolean =
        syncableItemUrlByEntryId.getOrPut(entry.id) { isSyncableItemUrl(entry.url.orEmpty()) }

    suspend fun comparisonCatalogRefIds(dao: RocheDao): Set<String> {
        comparisonCatalogRefIds?.let {
            return it
        }
        val refs = HashSet<String>()
        for (row in dao.getAllComparisonCatalogRefs()) {
            row.scopeCollectionId?.trim()?.takeIf { it.isNotEmpty() }?.let(refs::add)
            decodeOrderingById(row.id, row.orderingJson)?.flatten()?.forEach { rawId ->
                rawId.trim().takeIf { it.isNotEmpty() }?.let(refs::add)
            }
        }
        comparisonCatalogRefIds = refs
        return refs
    }

    private fun decodeOrderingById(id: String, orderingJson: String): List<List<String>>? =
        if (decodedOrderingsById.containsKey(id)) {
            decodedOrderingsById[id]
        } else {
            decodeComparisonOrdering(orderingJson).also { decodedOrderingsById[id] = it }
        }
}

internal suspend fun findCatalogHistoryEntryIds(
    dao: RocheDao,
    candidateIds: Collection<String>,
    caches: OutgoingBatchCaches,
): Set<String> {
    if (candidateIds.isEmpty()) return emptySet()
    val distinctIds = candidateIds.distinct()
    val matched = HashSet<String>()
    for (chunk in distinctIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        matched.addAll(dao.getLogEntryIdsIn(chunk))
        matched.addAll(dao.getManualOrWantMemberEntryIdsIn(chunk))
        matched.addAll(dao.getGeneratorCurrentEntryIdsIn(chunk))
    }
    val remaining = distinctIds.filter { it !in matched }
    if (remaining.isNotEmpty()) {
        val compRefs = caches.comparisonCatalogRefIds(dao)
        for (id in remaining) {
            if (id in compRefs) {
                matched.add(id)
            }
        }
    }
    return matched
}

internal suspend fun loadUnloadedInitialEntryIds(
    dao: RocheDao,
    loadedIds: Set<String>,
    unsyncedFeedIds: Set<String>,
    entryIdsInUnsyncedFeeds: Set<String>,
    caches: OutgoingBatchCaches = OutgoingBatchCaches(),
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
                caches = caches,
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
    caches: OutgoingBatchCaches,
    out: MutableSet<String>,
) {
    val unsyncedFeedCandidates = ArrayList<String>()
    for (id in page) {
        if (id in loadedIds || id in PROTECTED_SYSTEM_COLLECTION_IDS || id in unsyncedFeedIds) {
            continue
        }
        if (id in entryIdsInUnsyncedFeeds) {
            unsyncedFeedCandidates.add(id)
        } else {
            out.add(id)
        }
    }
    if (unsyncedFeedCandidates.isNotEmpty()) {
        out.addAll(findCatalogHistoryEntryIds(dao, unsyncedFeedCandidates, caches))
    }
}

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
    val skipped = sentBatch.skippedLocalOnly
    batchClearEntriesDirty(dao, mergeAckMaps(sentBatch.sentEntryHlcById, skipped.entryHlcById))
    batchClearEntryStatesDirty(dao, mergeAckMaps(sentBatch.sentStateHlcById, skipped.stateHlcById))
    val clearedFeedIds =
        batchClearFeedSourcesDirty(
            dao,
            mergeAckMaps(sentBatch.sentFeedSourceVersionById, skipped.feedSourceVersionById),
        )
    batchClearMembershipsDirty(
        dao,
        mergeAckMaps(sentBatch.sentMembershipHlcByKey, skipped.membershipHlcByKey),
    )
    batchClearGeneratorsDirty(
        dao,
        mergeAckMaps(sentBatch.sentGeneratorHlcById, skipped.generatorHlcById),
    )
    batchClearLogsDirty(dao, mergeAckMaps(sentBatch.sentLogHlcById, skipped.logHlcById))
    batchClearComparisonsDirty(
        dao,
        mergeAckMaps(sentBatch.sentComparisonHlcById, skipped.comparisonHlcById),
    )
    batchClearTombstonesDirty(
        dao,
        mergeAckMaps(sentBatch.sentTombstoneHlcByKey, skipped.tombstoneHlcByKey),
    )
    val clearedBoardIds =
        batchClearBoardsDirty(
            dao = dao,
            expectedVersionById =
                mergeAckMaps(sentBatch.sentBoardVersionById, skipped.boardVersionById),
            expectedSnapshotHlcById =
                mergeAckMaps(sentBatch.sentBoardSnapshotHlcById, skipped.boardSnapshotHlcById),
        )
    batchClearBoardItemStatesDirty(
        dao,
        mergeAckMaps(sentBatch.sentBoardItemStateHlcByKey, skipped.boardItemStateHlcByKey),
    )
    batchClearFeedLinksDirty(
        dao,
        mergeAckMaps(sentBatch.sentFeedLinkHlcByKey, skipped.feedLinkHlcByKey),
    )
    batchClearEntryLinksDirty(
        dao,
        mergeAckMaps(sentBatch.sentEntryLinkHlcByKey, skipped.entryLinkHlcByKey),
    )
    batchClearRebroadcastLinksDirty(
        dao,
        mergeAckMaps(sentBatch.sentRebroadcastLinkHlcByKey, skipped.rebroadcastLinkHlcByKey),
    )
    batchClearRebroadcastCuesDirty(
        dao,
        mergeAckMaps(sentBatch.sentRebroadcastCueHlcById, skipped.rebroadcastCueHlcById),
    )
    clearPollOnlyDirtySourcesInTx(dao, clearedFeedIds + clearedBoardIds)
    markDeferredOverflowDirty(dao, sentBatch)
}

private fun <K, V> mergeAckMaps(primary: Map<K, V>, secondary: Map<K, V>): Map<K, V> =
    when {
        secondary.isEmpty() -> primary
        primary.isEmpty() -> secondary
        else ->
            HashMap<K, V>(primary.size + secondary.size).apply {
                putAll(primary)
                putAll(secondary)
            }
    }

private suspend fun <T, V> batchClearByIdCas(
    expectedById: Map<String, V>,
    fetchChunk: suspend (List<String>) -> List<T>,
    clearChunk: suspend (List<String>) -> Unit,
    idOf: (T) -> String,
    matches: (T, V) -> Boolean,
): Set<String> {
    if (expectedById.isEmpty()) return emptySet()
    val cleared = HashSet<String>()
    for (chunk in expectedById.keys.chunked(SYNC_BIND_CHUNK_SIZE)) {
        val matchingIds =
            fetchChunk(chunk).mapNotNull { row ->
                val id = idOf(row)
                val expected = expectedById[id]
                id.takeIf { expected != null && matches(row, expected) }
            }
        if (matchingIds.isNotEmpty()) {
            clearChunk(matchingIds)
            cleared.addAll(matchingIds)
        }
    }
    return cleared
}

private suspend fun batchClearEntriesDirty(
    dao: RocheDao,
    expectedHlcById: Map<String, String>,
) =
    batchClearByIdCas(
        expectedById = expectedHlcById,
        fetchChunk = dao::getEntriesByIds,
        clearChunk = dao::clearEntriesDirtyByIds,
        idOf = { it.id },
        matches = { row, hlc -> row.isLocalDirty && row.hlc == hlc },
    )

private suspend fun batchClearEntryStatesDirty(
    dao: RocheDao,
    expectedHlcById: Map<String, String>,
) =
    batchClearByIdCas(
        expectedById = expectedHlcById,
        fetchChunk = dao::getEntryStatesByIds,
        clearChunk = dao::clearEntryStatesDirtyByIds,
        idOf = { it.entryId },
        matches = { row, hlc -> row.isLocalDirty && row.hlc == hlc },
    )

private suspend fun batchClearFeedSourcesDirty(
    dao: RocheDao,
    expectedById: Map<String, SentFeedSourceVersion>,
): Set<String> =
    batchClearByIdCas(
        expectedById = expectedById,
        fetchChunk = dao::getFeedSourcesByIds,
        clearChunk = dao::clearFeedSourcesDirtyByIds,
        idOf = { it.collectionId },
        matches = { row, version -> row.isLocalDirty && version.matches(row) },
    )

internal suspend fun batchMembershipPairOp(
    pairs: Collection<Pair<String, String>>,
    byCollection: suspend (String, List<String>) -> Unit,
    byEntry: suspend (String, List<String>) -> Unit,
) {
    if (pairs.isEmpty()) return
    val distinctCols = pairs.mapTo(HashSet()) { it.first }.size
    val distinctEntries = pairs.mapTo(HashSet()) { it.second }.size
    if (distinctCols <= distinctEntries) {
        batchGroupedKeyOp(pairs, byCollection)
    } else {
        batchGroupedKeyOp(pairs.map { (colId, entryId) -> entryId to colId }, byEntry)
    }
}

private suspend fun batchGroupedKeyOp(
    pairs: Collection<Pair<String, String>>,
    applyChunk: suspend (String, List<String>) -> Unit,
) {
    if (pairs.isEmpty()) return
    val grouped = LinkedHashMap<String, MutableList<String>>()
    for ((groupKey, itemKey) in pairs) {
        grouped.getOrPut(groupKey) { ArrayList() }.add(itemKey)
    }
    for ((groupKey, items) in grouped) {
        for (chunk in items.chunked(SYNC_BIND_CHUNK_SIZE)) {
            applyChunk(groupKey, chunk)
        }
    }
}

private suspend fun batchClearMembershipsDirty(
    dao: RocheDao,
    expectedHlcByKey: Map<Pair<String, String>, String>,
) {
    if (expectedHlcByKey.isEmpty()) return
    batchMembershipPairOp(
        pairs = expectedHlcByKey.keys,
        byCollection = { colId, entryIds ->
            val matching =
                dao.getDirtyMembershipsForCollection(colId, entryIds).mapNotNull { row ->
                    row.entryId.takeIf { expectedHlcByKey[colId to it] == row.hlc }
                }
            if (matching.isNotEmpty()) {
                dao.clearMembershipsDirtyForCollection(colId, matching)
            }
        },
        byEntry = { entryId, colIds ->
            val matching =
                dao.getDirtyMembershipsForEntry(entryId, colIds).mapNotNull { row ->
                    row.collectionId.takeIf { expectedHlcByKey[it to entryId] == row.hlc }
                }
            if (matching.isNotEmpty()) {
                dao.clearMembershipsDirtyForEntry(entryId, matching)
            }
        },
    )
}

private suspend fun batchClearGeneratorsDirty(
    dao: RocheDao,
    expectedHlcById: Map<String, String>,
) =
    batchClearByIdCas(
        expectedById = expectedHlcById,
        fetchChunk = dao::getCollectionGeneratorsByIds,
        clearChunk = dao::clearGeneratorsDirtyByIds,
        idOf = { it.collectionId },
        matches = { row, hlc -> row.isLocalDirty && row.hlc == hlc },
    )

private suspend fun batchClearLogsDirty(
    dao: RocheDao,
    expectedHlcById: Map<String, String>,
) =
    batchClearByIdCas(
        expectedById = expectedHlcById,
        fetchChunk = dao::getConsumptionLogsByIds,
        clearChunk = dao::clearLogsDirtyByIds,
        idOf = { it.id },
        matches = { row, hlc -> row.isLocalDirty && row.hlc == hlc },
    )

private suspend fun batchClearComparisonsDirty(
    dao: RocheDao,
    expectedHlcById: Map<String, String>,
) =
    batchClearByIdCas(
        expectedById = expectedHlcById,
        fetchChunk = dao::getComparisonsByIds,
        clearChunk = dao::clearComparisonsDirtyByIds,
        idOf = { it.id },
        matches = { row, hlc -> row.isLocalDirty && row.hlc == hlc },
    )

private suspend fun batchClearTombstonesDirty(
    dao: RocheDao,
    expectedHlcByKey: Map<Pair<String, String>, String>,
) {
    if (expectedHlcByKey.isEmpty()) return
    val matchingPairs = ArrayList<Pair<String, String>>()
    for (row in dao.getDirtyTombstones()) {
        val key = row.entityType to row.naturalKey
        val expectedHlc = expectedHlcByKey[key]
        if (row.isLocalDirty && expectedHlc != null && row.hlc == expectedHlc) {
            matchingPairs.add(key)
        }
    }
    batchGroupedKeyOp(matchingPairs, dao::clearTombstonesDirtyByTypeAndKeys)
}

private suspend fun batchClearBoardsDirty(
    dao: RocheDao,
    expectedVersionById: Map<String, SentBoardVersion>,
    expectedSnapshotHlcById: Map<String, String>,
): Set<String> {
    val allBoardIds = (expectedVersionById.keys + expectedSnapshotHlcById.keys).distinct()
    if (allBoardIds.isEmpty()) return emptySet()
    val cleared = HashSet<String>()
    for (chunk in allBoardIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        cleared.addAll(
            clearBoardsDirtyChunk(dao, chunk, expectedVersionById, expectedSnapshotHlcById)
        )
    }
    return cleared
}

private suspend fun clearBoardsDirtyChunk(
    dao: RocheDao,
    chunk: List<String>,
    expectedVersionById: Map<String, SentBoardVersion>,
    expectedSnapshotHlcById: Map<String, String>,
): List<String> {
    val rows = dao.getBoardsByIds(chunk)
    val dirtyIds = rows.mapNotNull { row ->
        row.id.takeIf { row.isLocalDirty && expectedVersionById[row.id]?.matches(row) == true }
    }
    val snapshotIds = rows.mapNotNull { row ->
        row.id.takeIf {
            row.isSnapshotDirty && expectedSnapshotHlcById[row.id] == row.snapshotHlc
        }
    }
    if (dirtyIds.isNotEmpty()) {
        dao.clearBoardsDirtyByIds(dirtyIds)
    }
    if (snapshotIds.isNotEmpty()) {
        dao.clearBoardSnapshotsDirtyByIds(snapshotIds)
    }
    return dirtyIds
}

private suspend fun batchClearBoardItemStatesDirty(
    dao: RocheDao,
    expectedHlcByKey: Map<Pair<String, String>, String>,
) {
    if (expectedHlcByKey.isEmpty()) return
    batchGroupedKeyOp(expectedHlcByKey.keys) { boardId, externalIds ->
        val matchingIds =
            dao.getDirtyBoardItemStatesForBoard(boardId, externalIds).mapNotNull { row ->
                row.externalId.takeIf { expectedHlcByKey[boardId to it] == row.hlc }
            }
        if (matchingIds.isNotEmpty()) {
            dao.clearBoardItemStatesDirtyForBoard(boardId, matchingIds)
        }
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
        dao.markFeedLinksDirtyForFeeds(chunk)
        dao.markEntryLinksDirtyForEntries(chunk)
        dao.markRebroadcastLinksDirtyForEntries(chunk)
        dao.markRebroadcastCuesDirtyByEntryIds(chunk)
    }
}

private suspend fun markDeferredSliceRowsDirty(
    dao: RocheDao,
    deferred: DeferredOverflowRows,
) {
    batchMembershipPairOp(
        pairs = deferred.membershipKeys,
        byCollection = dao::markMembershipsDirtyForCollection,
        byEntry = dao::markMembershipsDirtyForEntry,
    )
    for (chunk in deferred.generatorIds.chunked(SQLITE_DELETE_CHUNK_SIZE)) {
        dao.markGeneratorsDirty(chunk)
    }
    for (chunk in deferred.logIds.chunked(SQLITE_DELETE_CHUNK_SIZE)) {
        dao.markConsumptionLogsDirty(chunk)
    }
    for (chunk in deferred.comparisonIds.chunked(SQLITE_DELETE_CHUNK_SIZE)) {
        dao.markComparisonsDirty(chunk)
    }
    batchGroupedKeyOp(deferred.tombstoneKeys, dao::markTombstonesDirtyByTypeAndKeys)
    for (chunk in deferred.boardIds.chunked(SQLITE_DELETE_CHUNK_SIZE)) {
        dao.markBoardsDirty(chunk)
    }
    for (chunk in deferred.boardSnapshotIds.chunked(SQLITE_DELETE_CHUNK_SIZE)) {
        dao.markBoardSnapshotsDirty(chunk)
    }
    batchGroupedKeyOp(deferred.boardItemStateKeys, dao::markBoardItemStatesDirtyForBoard)
    markDeferredSimulcastLinksDirty(dao, deferred.feedLinkKeys, deferred.entryLinkKeys)
    markDeferredRebroadcastsDirty(dao, deferred.rebroadcastLinkKeys, deferred.rebroadcastCueIds)
}
