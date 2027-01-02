package com.grayvines.roche.data.sync

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.FLAG_LOCAL_HLC
import com.grayvines.roche.core.HlcClock
import com.grayvines.roche.core.PROTECTED_SYSTEM_COLLECTION_IDS
import com.grayvines.roche.core.isLocalDocumentUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentSyncMetaRow
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryLinkEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedLinkEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.RebroadcastCueEntity
import com.grayvines.roche.data.local.RebroadcastLinkEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.model.EntryIdentifierDto

private const val SYNC_FULL_BUFFER_SLACK = 512

private data class CleanSliceLoadResult<T, K>(
    val rows: List<T>,
    val meta: CleanSliceLoadMeta<K>,
)

private data class CommonOutgoingContext(
    val specsById: Map<String, CollectionSpecEntity>,
    val feedSourcesById: Map<String, FeedSourceEntity>,
    val unsyncedFeedIds: Set<String>,
    val entryIdsInUnsyncedFeeds: Set<String>,
    val dirtySlice: DirtyGraphSlice,
    val allBoards: List<BoardEntity>,
    val unsyncedBoardIds: Set<String>,
    val pollOnlyDirtySources: Map<String, String>,
    val clientHlc: String,
)

private data class FullCleanSliceLoads(
    val memberships: CleanSliceLoadResult<CollectionEntryEntity, Pair<String, String>>,
    val logs: CleanSliceLoadResult<ConsumptionLogEntity, String>,
    val comparisons: CleanSliceLoadResult<ComparisonEntity, String>,
)

private data class DirtyGraphSlice(
    val states: List<EntryStateEntity>,
    val feedSources: List<FeedSourceEntity>,
    val memberships: List<CollectionEntryEntity>,
    val generators: List<CollectionGeneratorEntity>,
    val logs: List<ConsumptionLogEntity>,
    val comparisons: List<ComparisonEntity>,
    val feedLinks: List<FeedLinkEntity> = emptyList(),
    val entryLinks: List<EntryLinkEntity> = emptyList(),
    val rebroadcastLinks: List<RebroadcastLinkEntity> = emptyList(),
    val rebroadcastCues: List<RebroadcastCueEntity> = emptyList(),
    val childRefIds: Set<String>,
    val hasTruncatedDirtyPages: Boolean = false,
)

internal suspend fun loadOutgoingGraphSnapshot(
    dao: RocheDao,
    config: PeerSyncRequestConfig,
    caches: OutgoingBatchCaches,
): OutgoingGraphSnapshot {
    val common = loadCommonOutgoingContext(dao, config, caches)
    return if (config.isInitialFullSync) {
        loadFullOutgoingSnapshot(dao, config, common, caches)
    } else {
        loadDeltaOutgoingSnapshot(dao, config, common, caches)
    }
}

private suspend fun loadCommonOutgoingContext(
    dao: RocheDao,
    config: PeerSyncRequestConfig,
    caches: OutgoingBatchCaches,
): CommonOutgoingContext {
    val specsById = dao.getAllCollectionSpecs().associateBy { it.collectionId }
    val feedSourcesById = dao.getAllFeedSources().associateBy { it.collectionId }
    val unsyncedFeedIds = collectUnsyncedFeedIds(feedSourcesById)
    val entryIdsInUnsyncedFeeds = loadEntryIdsInUnsyncedFeeds(dao, unsyncedFeedIds)
    val dirtySlice =
        loadDirtyGraphSlice(dao, loadAllGenerators = config.isInitialFullSync, caches = caches)
    val allBoards = dao.getAllBoards()
    return CommonOutgoingContext(
        specsById = specsById,
        feedSourcesById = feedSourcesById,
        unsyncedFeedIds = unsyncedFeedIds,
        entryIdsInUnsyncedFeeds = entryIdsInUnsyncedFeeds,
        dirtySlice = dirtySlice,
        allBoards = allBoards,
        unsyncedBoardIds = collectUnsyncedBoardIds(allBoards),
        pollOnlyDirtySources = loadPollOnlyDirtySources(dao),
        clientHlc = resolveOutgoingClientHlc(dao, config.peerId),
    )
}

private suspend fun loadFullOutgoingSnapshot(
    dao: RocheDao,
    config: PeerSyncRequestConfig,
    common: CommonOutgoingContext,
    caches: OutgoingBatchCaches,
): OutgoingGraphSnapshot {
    val dirtySlice = common.dirtySlice
    val entries = loadBoundedFullEntries(dao, config, common)
    val loadedIds = entries.mapTo(LinkedHashSet(entries.size)) { it.id }
    val statesById = loadDeltaStatesById(dao, dirtySlice.states, loadedIds)
    val cleanLoads =
        FullCleanSliceLoads(
            memberships = loadFullCleanMemberships(dao, dirtySlice.memberships, loadedIds),
            logs = loadFullCleanLogs(dao, dirtySlice.logs, loadedIds),
            comparisons = loadFullCleanComparisons(dao, dirtySlice.comparisons, loadedIds, caches),
        )
    val unloadedOverflowBase =
        loadInitialUnloadedOverflow(dao, loadedIds, common, cleanLoads, caches)
    val initialLinks = loadInitialSimulcastLinksForSnapshot(dao, loadedIds, unloadedOverflowBase)
    val initialRebroadcasts =
        loadInitialRebroadcastsForSnapshot(dao, loadedIds, initialLinks.overflow)
    return OutgoingGraphSnapshot(
        entries = entries,
        statesById = statesById,
        specsById = common.specsById,
        feedSourcesById = common.feedSourcesById,
        unsyncedFeedIds = common.unsyncedFeedIds,
        entryIdsInUnsyncedFeeds = common.entryIdsInUnsyncedFeeds,
        catalogRefIds = loadDeltaCatalogRefIds(dao, entries, statesById, common, caches),
        dirtyChildRefIds = dirtySlice.childRefIds,
        memberships = cleanLoads.memberships.rows,
        generators = dirtySlice.generators,
        logs = cleanLoads.logs.rows,
        comparisons = cleanLoads.comparisons.rows,
        tombstones = dao.getAllTombstones(),
        boards = common.allBoards,
        unsyncedBoardIds = common.unsyncedBoardIds,
        boardItemsByBoardId = dao.getAllBoardItems().groupBy { it.boardId },
        boardItemStates = dao.getAllBoardItemStates(),
        feedLinks = initialLinks.feedLinks,
        entryLinks = initialLinks.entryLinks,
        rebroadcastLinks = initialRebroadcasts.rebroadcastLinks,
        rebroadcastCues = initialRebroadcasts.rebroadcastCues,
        unloadedInitialOverflow = initialRebroadcasts.overflow,
        hasTruncatedDirtyPages = dirtySlice.hasTruncatedDirtyPages,
        pollOnlyDirtySources = common.pollOnlyDirtySources,
        clientHlc = common.clientHlc,
    )
}

private suspend fun loadDirtyGraphSlice(
    dao: RocheDao,
    loadAllGenerators: Boolean,
    caches: OutgoingBatchCaches,
): DirtyGraphSlice {
    val memLimit = MAX_SYNC_COLLECTION_ENTRIES + SYNC_FULL_BUFFER_SLACK
    val logLimit = MAX_SYNC_CONSUMPTION_LOG + SYNC_FULL_BUFFER_SLACK
    val compLimit = MAX_SYNC_COMPARISONS + SYNC_FULL_BUFFER_SLACK
    val memberships = dao.getDirtyMembershipsPage(memLimit)
    val logs = dao.getDirtyLogsPage(logLimit)
    val comparisons = dao.getDirtyComparisonsPage(compLimit)
    val generators =
        if (loadAllGenerators) {
            dao.getAllCollectionGenerators()
        } else {
            dao.getDirtyCollectionGenerators()
        }
    val dirtyGenerators =
        if (loadAllGenerators) generators.filter { it.isLocalDirty } else generators
    val dirtyFeedLinks = dao.getDirtyFeedLinks()
    val dirtyEntryLinks = dao.getDirtyEntryLinks()
    val dirtyRebroadcastLinks = dao.getDirtyRebroadcastLinks()
    val dirtyRebroadcastCues = dao.getDirtyRebroadcastCues()
    val childRefIds =
        collectReferencedIdsFromSlices(memberships, dirtyGenerators, logs, comparisons, caches) +
            collectSimulcastLinkRefIds(dirtyFeedLinks, dirtyEntryLinks) +
            collectRebroadcastRefIds(dirtyRebroadcastLinks, dirtyRebroadcastCues)
    val hasTruncatedDirtyPages =
        memberships.size >= memLimit || logs.size >= logLimit || comparisons.size >= compLimit
    return DirtyGraphSlice(
        states = dao.getDirtyEntryStates(),
        feedSources = dao.getDirtyFeedSources(),
        memberships = memberships,
        generators = generators,
        logs = logs,
        comparisons = comparisons,
        feedLinks = dirtyFeedLinks,
        entryLinks = dirtyEntryLinks,
        rebroadcastLinks = dirtyRebroadcastLinks,
        rebroadcastCues = dirtyRebroadcastCues,
        childRefIds = childRefIds,
        hasTruncatedDirtyPages = hasTruncatedDirtyPages,
    )
}

private suspend fun loadInitialUnloadedOverflow(
    dao: RocheDao,
    loadedIds: Set<String>,
    common: CommonOutgoingContext,
    cleanLoads: FullCleanSliceLoads,
    caches: OutgoingBatchCaches,
): UnloadedInitialOverflow {
    val unloadedEntryIds =
        loadUnloadedInitialEntryIds(
            dao,
            loadedIds,
            common.unsyncedFeedIds,
            common.entryIdsInUnsyncedFeeds,
            caches,
        )
    return UnloadedInitialOverflow(
        entryIds = unloadedEntryIds,
        membershipKeys =
            loadUnloadedInitialMemberships(
                dao,
                cleanLoads.memberships.meta,
                common.specsById,
                common.unsyncedFeedIds,
                unloadedEntryIds,
            ),
        logIds = loadUnloadedInitialLogIds(dao, cleanLoads.logs.meta),
        comparisonIds = loadUnloadedInitialComparisonIds(dao, cleanLoads.comparisons.meta),
    )
}

private suspend fun loadFullCleanMemberships(
    dao: RocheDao,
    dirty: List<CollectionEntryEntity>,
    loadedEntryIds: Set<String>,
): CleanSliceLoadResult<CollectionEntryEntity, Pair<String, String>> {
    val budget = MAX_SYNC_COLLECTION_ENTRIES + SYNC_FULL_BUFFER_SLACK
    val remaining = (budget - dirty.size).coerceAtLeast(0)
    val seen = dirty.mapTo(HashSet(dirty.size)) { it.collectionId to it.entryId }
    if (remaining == 0 || loadedEntryIds.isEmpty()) {
        return CleanSliceLoadResult(dirty, CleanSliceLoadMeta(seen, hitCap = remaining == 0))
    }
    val clean = ArrayList<CollectionEntryEntity>()
    var hitCap = false
    for (chunk in loadedEntryIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        val left = remaining - clean.size
        if (left <= 0) {
            hitCap = true
            break
        }
        val fetched = dao.getCleanMembershipsForEntries(chunk, left)
        if (fetched.size >= left) {
            hitCap = true
        }
        for (mem in fetched) {
            val parentOk =
                mem.collectionId in loadedEntryIds ||
                    mem.collectionId in PROTECTED_SYSTEM_COLLECTION_IDS
            if (parentOk && seen.add(mem.collectionId to mem.entryId)) {
                clean.add(mem)
            }
        }
    }
    return CleanSliceLoadResult(dirty + clean, CleanSliceLoadMeta(seen, hitCap))
}

private suspend fun loadFullCleanLogs(
    dao: RocheDao,
    dirty: List<ConsumptionLogEntity>,
    loadedEntryIds: Set<String>,
): CleanSliceLoadResult<ConsumptionLogEntity, String> {
    val budget = MAX_SYNC_CONSUMPTION_LOG + SYNC_FULL_BUFFER_SLACK
    val remaining = (budget - dirty.size).coerceAtLeast(0)
    val seen = dirty.mapTo(HashSet(dirty.size)) { it.id }
    if (remaining == 0 || loadedEntryIds.isEmpty()) {
        return CleanSliceLoadResult(dirty, CleanSliceLoadMeta(seen, hitCap = remaining == 0))
    }
    val clean = ArrayList<ConsumptionLogEntity>()
    var hitCap = false
    for (chunk in loadedEntryIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        val left = remaining - clean.size
        if (left <= 0) {
            hitCap = true
            break
        }
        val fetched = dao.getCleanLogsForEntries(chunk, left)
        if (fetched.size >= left) {
            hitCap = true
        }
        for (log in fetched) {
            if (seen.add(log.id)) {
                clean.add(log)
            }
        }
    }
    return CleanSliceLoadResult(dirty + clean, CleanSliceLoadMeta(seen, hitCap))
}

private suspend fun loadFullCleanComparisons(
    dao: RocheDao,
    dirty: List<ComparisonEntity>,
    loadedEntryIds: Set<String>,
    caches: OutgoingBatchCaches,
): CleanSliceLoadResult<ComparisonEntity, String> {
    val budget = MAX_SYNC_COMPARISONS + SYNC_FULL_BUFFER_SLACK
    val remaining = (budget - dirty.size).coerceAtLeast(0)
    val seen = dirty.mapTo(HashSet(dirty.size)) { it.id }
    if (remaining == 0 || loadedEntryIds.isEmpty()) {
        return CleanSliceLoadResult(dirty, CleanSliceLoadMeta(seen, hitCap = remaining == 0))
    }
    val fetched = dao.getCleanComparisonsByTsPage(remaining)
    val hitCap = fetched.size >= remaining
    val clean = ArrayList<ComparisonEntity>(fetched.size)
    val deferredForUnloadedEntries = LinkedHashSet<String>()
    for (comp in fetched) {
        val scopeOk =
            comp.scopeCollectionId.isNullOrBlank() || comp.scopeCollectionId in loadedEntryIds
        val ids = caches.decodeOrdering(comp)?.flatten()
        if (ids != null) {
            val allLoaded = scopeOk && ids.all { it.trim() in loadedEntryIds }
            if (allLoaded && seen.add(comp.id)) {
                clean.add(comp)
            } else if (!allLoaded && comp.id !in seen) {
                deferredForUnloadedEntries.add(comp.id)
            }
        }
    }
    return CleanSliceLoadResult(
        rows = dirty + clean,
        meta = CleanSliceLoadMeta(seen, hitCap, deferredForUnloadedEntries),
    )
}

private suspend fun loadBoundedFullEntries(
    dao: RocheDao,
    config: PeerSyncRequestConfig,
    common: CommonOutgoingContext,
): List<EntryEntity> {
    val dirtySlice = common.dirtySlice
    val entryBudget = MAX_PEER_SYNC_ENTRIES + SYNC_FULL_BUFFER_SLACK
    val dirtyEntries = dao.getDirtyEntriesPage(entryBudget)
    val byId = LinkedHashMap<String, EntryEntity>(entryBudget)
    dirtyEntries.forEach { byId[it.id] = it }
    val priorityIds = buildSet {
        dirtySlice.states.forEach { add(it.entryId) }
        dirtySlice.feedSources.forEach { add(it.collectionId) }
        addAll(config.forcedEntryIds)
        addAll(dirtySlice.childRefIds)
        addAll(common.feedSourcesById.keys)
        addAll(common.specsById.keys)
    }
    fetchMissingEntriesInto(dao, priorityIds, byId)
    val remainingAfterPriority = (entryBudget - byId.size).coerceAtLeast(0)
    if (remainingAfterPriority > 0) {
        val recentStateIds = dao.getRecentEntryStatesPage(remainingAfterPriority).map { it.entryId }
        fetchMissingEntriesInto(dao, recentStateIds, byId, maxTotal = entryBudget)
    }
    if (byId.size < entryBudget) {
        for (entry in dao.getCleanEntriesByUpdatedPage(entryBudget)) {
            if (byId.size >= entryBudget) break
            byId.putIfAbsent(entry.id, entry)
        }
    }
    followMergeTargetChain(dao, byId)
    return byId.values.toList()
}

private suspend fun fetchMissingEntriesInto(
    dao: RocheDao,
    ids: Collection<String>,
    byId: MutableMap<String, EntryEntity>,
    maxTotal: Int = Int.MAX_VALUE,
) {
    val missing = ids.filter { it !in byId }
    for (chunk in missing.chunked(SYNC_BIND_CHUNK_SIZE)) {
        if (byId.size >= maxTotal) break
        for (entry in dao.getEntriesByIds(chunk)) {
            if (byId.size >= maxTotal) break
            byId.putIfAbsent(entry.id, entry)
        }
    }
}

private suspend fun loadDeltaOutgoingSnapshot(
    dao: RocheDao,
    config: PeerSyncRequestConfig,
    common: CommonOutgoingContext,
    caches: OutgoingBatchCaches,
): OutgoingGraphSnapshot {
    val dirtySlice = common.dirtySlice
    val dirtyEntryLimit = MAX_PEER_SYNC_ENTRIES + SYNC_FULL_BUFFER_SLACK
    val dirtyEntries = dao.getDirtyEntriesPage(dirtyEntryLimit)
    val dirtyBoards = common.allBoards.filter { it.isLocalDirty || it.isSnapshotDirty }
    val candidateEntryIds =
        collectDeltaCandidateEntryIds(
            dirtyEntries = dirtyEntries,
            dirtyStates = dirtySlice.states,
            dirtyFeedSources = dirtySlice.feedSources,
            forcedEntryIds = config.forcedEntryIds,
            childRefIds = dirtySlice.childRefIds,
        )
    val entries = loadDeltaEntries(dao, dirtyEntries, candidateEntryIds)
    val loadedIds = entries.mapTo(LinkedHashSet(entries.size)) { it.id }
    val statesById = loadDeltaStatesById(dao, dirtySlice.states, loadedIds)
    return OutgoingGraphSnapshot(
        entries = entries,
        statesById = statesById,
        specsById = common.specsById,
        feedSourcesById = common.feedSourcesById,
        unsyncedFeedIds = common.unsyncedFeedIds,
        entryIdsInUnsyncedFeeds = common.entryIdsInUnsyncedFeeds,
        catalogRefIds = loadDeltaCatalogRefIds(dao, entries, statesById, common, caches),
        dirtyChildRefIds = dirtySlice.childRefIds,
        memberships = dirtySlice.memberships,
        generators = dirtySlice.generators,
        logs = dirtySlice.logs,
        comparisons = dirtySlice.comparisons,
        tombstones = dao.getDirtyTombstones(),
        boards = dirtyBoards,
        unsyncedBoardIds = common.unsyncedBoardIds,
        boardItemsByBoardId = loadDeltaBoardItemsByBoardId(dao, dirtyBoards),
        boardItemStates = dao.getDirtyBoardItemStates(),
        feedLinks = dirtySlice.feedLinks,
        entryLinks = dirtySlice.entryLinks,
        rebroadcastLinks = dirtySlice.rebroadcastLinks,
        rebroadcastCues = dirtySlice.rebroadcastCues,
        hasTruncatedDirtyPages =
            dirtyEntries.size >= dirtyEntryLimit || dirtySlice.hasTruncatedDirtyPages,
        pollOnlyDirtySources = common.pollOnlyDirtySources,
        clientHlc = common.clientHlc,
    )
}

private suspend fun loadDeltaBoardItemsByBoardId(
    dao: RocheDao,
    dirtyBoards: List<BoardEntity>,
): Map<String, List<BoardItemEntity>> {
    val dirtySnapshotBoardIds = dirtyBoards.filter { it.isSnapshotDirty }.map { it.id }
    if (dirtySnapshotBoardIds.isEmpty()) return emptyMap()
    return dirtySnapshotBoardIds
        .chunked(SYNC_BIND_CHUNK_SIZE)
        .flatMap { dao.getBoardItemsByBoardIds(it) }
        .groupBy { it.boardId }
}

private suspend fun resolveOutgoingClientHlc(dao: RocheDao, peerId: String): String =
    dao.getLocalSyncFlag(FLAG_LOCAL_HLC)
        ?: HlcClock(peerId.ifBlank { DEFAULT_LOCAL_HLC_NODE }).tick().encode()

private fun collectUnsyncedFeedIds(feedSourcesById: Map<String, FeedSourceEntity>): Set<String> =
    feedSourcesById.values
        .filterNot { isSyncablePublicUrl(it.feedUrl) }
        .mapTo(HashSet()) { it.collectionId }

private fun collectUnsyncedBoardIds(boards: List<BoardEntity>): Set<String> =
    boards.filterNot { isSyncablePublicUrl(it.sourceUrl) }.mapTo(HashSet()) { it.id }

private suspend fun loadEntryIdsInUnsyncedFeeds(
    dao: RocheDao,
    unsyncedFeedIds: Set<String>,
): Set<String> {
    if (unsyncedFeedIds.isEmpty()) return emptySet()
    val result = HashSet<String>()
    for (chunk in unsyncedFeedIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (mem in dao.getMembershipsByColIds(chunk)) {
            result.add(mem.entryId)
        }
    }
    return result
}

private fun collectDeltaCandidateEntryIds(
    dirtyEntries: List<EntryEntity>,
    dirtyStates: List<EntryStateEntity>,
    dirtyFeedSources: List<FeedSourceEntity>,
    forcedEntryIds: Set<String>,
    childRefIds: Set<String>,
): Set<String> = buildSet {
    dirtyEntries.forEach { entry ->
        add(entry.id)
        entry.mergedIntoId?.trim()?.takeIf(String::isNotEmpty)?.let(::add)
    }
    dirtyStates.forEach { add(it.entryId) }
    dirtyFeedSources.forEach { add(it.collectionId) }
    addAll(forcedEntryIds)
    addAll(childRefIds)
}

private suspend fun loadDeltaEntries(
    dao: RocheDao,
    dirtyEntries: List<EntryEntity>,
    candidateEntryIds: Set<String>,
): List<EntryEntity> {
    if (candidateEntryIds.isEmpty()) return emptyList()
    val byId = LinkedHashMap<String, EntryEntity>(candidateEntryIds.size)
    for (entry in dirtyEntries) {
        byId[entry.id] = entry
    }
    val missingIds = candidateEntryIds.filter { it !in byId }
    for (chunk in missingIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (entry in dao.getEntriesByIds(chunk)) {
            byId[entry.id] = entry
        }
    }
    followMergeTargetChain(dao, byId)
    return byId.values.toList()
}

private suspend fun loadDeltaStatesById(
    dao: RocheDao,
    dirtyStates: List<EntryStateEntity>,
    candidateEntryIds: Set<String>,
): Map<String, EntryStateEntity> {
    if (candidateEntryIds.isEmpty()) return emptyMap()
    val byId = HashMap<String, EntryStateEntity>(candidateEntryIds.size)
    for (state in dirtyStates) {
        byId[state.entryId] = state
    }
    val missingIds = candidateEntryIds.filter { it !in byId }
    for (chunk in missingIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (state in dao.getEntryStatesByIds(chunk)) {
            byId[state.entryId] = state
        }
    }
    return byId
}

internal suspend fun loadDeltaIdentsByEntryId(
    dao: RocheDao,
    candidateEntryIds: Set<String>,
): Map<String, List<EntryIdentifierDto>> {
    if (candidateEntryIds.isEmpty()) return emptyMap()
    val result = HashMap<String, MutableList<EntryIdentifierDto>>()
    for (chunk in candidateEntryIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (ident in dao.getEntryIdentsByEntryIds(chunk)) {
            result
                .getOrPut(ident.entryId) { ArrayList() }
                .add(EntryIdentifierDto(ident.scheme, ident.value))
        }
    }
    return result
}

private suspend fun loadDeltaCatalogRefIds(
    dao: RocheDao,
    entries: List<EntryEntity>,
    statesById: Map<String, EntryStateEntity>,
    common: CommonOutgoingContext,
    caches: OutgoingBatchCaches,
): Set<String> {
    val candidates = ArrayList<String>()
    for (entry in entries) {
        if (isLocalDocumentUrl(entry.url) || entry.id in common.unsyncedFeedIds) continue
        val needsCheck =
            entry.id in common.entryIdsInUnsyncedFeeds ||
                hasBadSyncItemUrl(entry, statesById[entry.id], caches)
        if (needsCheck) {
            candidates.add(entry.id)
        }
    }
    return findCatalogHistoryEntryIds(dao, candidates, caches)
}

internal suspend fun loadEntryContentSyncMetaByIds(
    dao: RocheDao,
    entries: List<EntryEntity>,
    strippedEntryIds: Set<String>,
): Map<String, EntryContentSyncMetaRow> {
    val fetchIds = entries.mapNotNull { entry -> entry.id.takeIf { it !in strippedEntryIds } }
    if (fetchIds.isEmpty()) return emptyMap()
    val result = HashMap<String, EntryContentSyncMetaRow>(fetchIds.size)
    for (chunk in fetchIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (row in dao.getEntryContentSyncMetaByIds(chunk)) {
            result[row.entryId] = row
        }
    }
    return result
}

internal suspend fun loadWinnerHtmlPrefixes(
    dao: RocheDao,
    winners: List<EntryEntity>,
    strippedEntryIds: Set<String>,
    contentMetaById: Map<String, EntryContentSyncMetaRow>,
    maxInlineHtmlBytes: Int,
): Map<String, String> {
    val htmlFetchIds = winners.mapNotNull { entry ->
        val htmlBytes = contentMetaById[entry.id]?.contentHtmlBytes ?: 0
        entry.id.takeIf { it !in strippedEntryIds && htmlBytes > 0 }
    }
    return loadEntryContentHtmlPrefixByIds(dao, htmlFetchIds, maxInlineHtmlBytes)
}

private suspend fun loadEntryContentHtmlPrefixByIds(
    dao: RocheDao,
    entryIds: List<String>,
    maxChars: Int,
): Map<String, String> {
    if (entryIds.isEmpty() || maxChars <= 0) return emptyMap()
    val result = HashMap<String, String>(entryIds.size)
    for (chunk in entryIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (row in dao.getEntryContentHtmlPrefixByIds(chunk, maxChars)) {
            row.contentHtml?.let { html -> result[row.entryId] = html }
        }
    }
    return result
}
