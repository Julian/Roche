@file:Suppress("TooManyFunctions")

package com.grayvines.roche.data.sync

import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_GENERATOR
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COMPARISON
import com.grayvines.roche.core.TOMBSTONE_ENTITY_CONSUMPTION_LOG
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.canonicalOrderingJson
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.core.deterministicAutoLogId
import com.grayvines.roche.core.deterministicComparisonId
import com.grayvines.roche.core.deterministicConsumptionLogId
import com.grayvines.roche.core.earlierIsoTimestamp
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.core.maxHlc
import com.grayvines.roche.core.mergeEntryMetadataJson
import com.grayvines.roche.core.newerIsoTimestamp
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.parseMetadataJsonObject
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.decodeComparisonOrdering
import com.grayvines.roche.data.catalog.isGeneratorEligible
import com.grayvines.roche.data.catalog.wouldIntroduceCycleInGraph
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.buildSqlContainsPattern
import com.grayvines.roche.data.local.deleteItemPreservingHistory
import com.grayvines.roche.data.local.entryHasCatalogHistory
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncCollectionEntryDto
import com.grayvines.roche.data.remote.SyncCollectionGeneratorDto
import com.grayvines.roche.data.remote.SyncComparisonDto
import com.grayvines.roche.data.remote.SyncConsumptionLogDto
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.ranking.EpRankingEngine

internal suspend fun mergeIncomingGraphEdgesInTx(
    txCtx: SyncTransactionContext,
    catalogStore: CatalogStore?,
    response: PeerSyncResponseDto,
    redirects: MergeRedirectIndex,
    suppressedEntryIds: Set<String> = emptySet(),
) {
    mergeCollectionEntriesInDao(
        txCtx = txCtx,
        incoming = response.collectionEntries,
        redirects = redirects,
        suppressedEntryIds = suppressedEntryIds,
    )
    if (shouldEnforceItemTombstones(response, redirects, txCtx)) {
        enforceLinkedItemTombstones(txCtx)
    }
    mergeConsumptionLogsInDao(
        txCtx = txCtx,
        incoming = response.consumptionLog,
        redirects = redirects,
    )
    mergeIncomingComparisonsInDao(
        txCtx = txCtx,
        incoming = response.comparisons,
        redirects = redirects,
    )
    mergeIncomingGeneratorsInDao(
        txCtx = txCtx,
        catalogStore = catalogStore,
        incoming = response.collectionGenerators,
        redirects = redirects,
        allowLocalAutoAdvance = !response.hasMore,
    )
}

private suspend fun shouldEnforceItemTombstones(
    response: PeerSyncResponseDto,
    redirects: MergeRedirectIndex,
    txCtx: SyncTransactionContext,
): Boolean {
    val hasItemTombstone =
        response.tombstones.any { it.entityType.equals(TOMBSTONE_ENTITY_ITEM, ignoreCase = true) }
    val hasInboxOrFeedEntry =
        response.entries.any { it.feedSource != null || it.state != null || it.content != null }
    return when {
        hasItemTombstone || hasInboxOrFeedEntry -> {
            true
        }
        response.collectionEntries.isEmpty() -> {
            false
        }
        else -> {
            val feedIds = txCtx.feedSourcesById().keys
            val wantColIds = loadWantCollectionIds(txCtx)
            response.collectionEntries.any { ce ->
                val rawId = ce.collectionId.trim()
                val resolvedId = redirects.resolve(rawId)
                rawId in wantColIds ||
                    resolvedId in wantColIds ||
                    rawId in feedIds ||
                    resolvedId in feedIds
            }
        }
    }
}

private suspend fun enforceLinkedItemTombstones(txCtx: SyncTransactionContext) {
    val dao = txCtx.dao
    val itemTombstones = txCtx.tombstonesFor(TOMBSTONE_ENTITY_ITEM)
    if (itemTombstones.isEmpty()) return
    val tombstonedItemUrls = extractTombstonedItemUrls(itemTombstones.keys)
    val matchedEntries =
        dao.getInboxStateEntriesWithUrl().filter { entry ->
            val rawUrl = entry.url?.takeIf { it.isNotBlank() }
            rawUrl != null && canonicalizeSyncUrl(rawUrl) in tombstonedItemUrls
        }
    if (matchedEntries.isEmpty()) return
    val matchedIds = matchedEntries.map { it.id }
    val feedUrlsByColId =
        txCtx.feedSources().associate { it.collectionId to canonicalizeSyncUrl(it.feedUrl) }
    val wantColIds = loadWantCollectionIds(txCtx)
    val statesById = loadEntryStatesByIdsChunked(dao, matchedIds)
    val membershipsByEntry = loadMembershipsByEntryIds(dao, matchedIds)

    for (entry in matchedEntries) {
        reconcileLinkedInboxTombstone(
            txCtx = txCtx,
            entry = entry,
            state = statesById[entry.id],
            entryColIds = membershipsByEntry[entry.id].orEmpty(),
            feedUrlsByColId = feedUrlsByColId,
            wantColIds = wantColIds,
            itemTombstones = itemTombstones,
        )
    }
}

private suspend fun loadWantCollectionIds(txCtx: SyncTransactionContext): Set<String> = buildSet {
    add(WANT_TO_READ_COLLECTION_ID)
    for (spec in txCtx.specsById().values) {
        if (CollectionRole.fromWireValue(spec.role) == CollectionRole.WANT) {
            add(spec.collectionId)
        }
    }
}

private suspend fun loadEntryStatesByIdsChunked(
    dao: RocheDao,
    entryIds: List<String>,
): Map<String, EntryStateEntity> {
    val result = HashMap<String, EntryStateEntity>(entryIds.size)
    for (chunk in entryIds.chunked(LOG_SYNC_BIND_CHUNK_SIZE)) {
        for (state in dao.getEntryStatesByIds(chunk)) {
            result[state.entryId] = state
        }
    }
    return result
}

private suspend fun loadMembershipsByEntryIds(
    dao: RocheDao,
    entryIds: List<String>,
): Map<String, List<String>> {
    val result = HashMap<String, MutableList<String>>(entryIds.size)
    for (chunk in entryIds.chunked(LOG_SYNC_BIND_CHUNK_SIZE)) {
        for (mem in dao.getMembershipsByEntryIds(chunk)) {
            result.getOrPut(mem.entryId) { ArrayList() }.add(mem.collectionId)
        }
    }
    return result
}

private fun extractTombstonedItemUrls(keys: Set<String>): Set<String> = buildSet {
    for (natKey in keys) {
        val sep = natKey.indexOf('\u0000')
        if (sep >= 0 && sep + 1 < natKey.length) {
            add(canonicalizeSyncUrl(natKey.substring(sep + 1)))
        }
    }
}

@Suppress("LongParameterList")
private suspend fun reconcileLinkedInboxTombstone(
    txCtx: SyncTransactionContext,
    entry: EntryEntity,
    state: EntryStateEntity?,
    entryColIds: List<String>,
    feedUrlsByColId: Map<String, String>,
    wantColIds: Set<String>,
    itemTombstones: Map<String, TombstoneEntity>,
) {
    if (state == null) return
    val dao = txCtx.dao
    val itemUrl = entry.url?.takeIf { it.isNotBlank() } ?: return
    val feedUrls = entryColIds.mapNotNull { feedUrlsByColId[it] }
    val isManualActive =
        feedUrls.isEmpty() && isManualInboxItemActive(dao, entry.id, state, entryColIds, wantColIds)
    val isFeedActive =
        feedUrls.isNotEmpty() && (state.inboxState == "unread" || state.inboxState == "dismissed")
    if (!isManualActive && !isFeedActive) return
    val keys =
        if (feedUrls.isEmpty()) {
            listOf(itemNaturalKey(null, itemUrl))
        } else {
            feedUrls.map { itemNaturalKey(it, itemUrl) }
        }
    val activeTomb =
        keys.mapNotNull { itemTombstones[it] }.maxWithOrNull { a, b -> compareHlc(a.hlc, b.hlc) }
            ?: return
    if (compareHlc(state.hlc, activeTomb.hlc) > 0) {
        txCtx.deleteTombstone(TOMBSTONE_ENTITY_ITEM, activeTomb.naturalKey)
    } else {
        dao.deleteItemPreservingHistory(
            itemId = entry.id,
            recordTombstones = false,
            hlcOverride = activeTomb.hlc,
        )
        txCtx.invalidateKnownEntry(entry.id)
    }
}

private suspend fun isManualInboxItemActive(
    dao: RocheDao,
    entryId: String,
    state: EntryStateEntity,
    entryColIds: List<String>,
    wantColIds: Set<String>,
): Boolean =
    when (state.inboxState) {
        "unread",
        "dismissed" -> true
        "none" ->
            entryColIds.any { it in wantColIds } ||
                dao.getEntryContentById(entryId) != null ||
                !dao.entryHasCatalogHistory(entryId)
        else -> false
    }

private suspend fun mergeCollectionEntriesInDao(
    txCtx: SyncTransactionContext,
    incoming: List<SyncCollectionEntryDto>,
    redirects: MergeRedirectIndex,
    suppressedEntryIds: Set<String>,
) {
    if (incoming.isEmpty()) return
    val dao = txCtx.dao
    val candidateIds = collectMembershipCandidateIds(incoming, redirects)
    val knownEntryIds = txCtx.resolveKnownEntryIds(candidateIds)
    val existingMemberships = loadBatchExistingMemberships(dao, incoming, redirects, knownEntryIds)
    val childrenByParent = loadCycleCheckEdgesForBatch(dao, incoming, redirects, knownEntryIds)
    val feedIds = txCtx.feedSourcesById().keys
    val tombstones = txCtx.tombstonesFor(TOMBSTONE_ENTITY_COLLECTION_ENTRY)
    val ctx =
        IncomingMembershipCtx(
            txCtx = txCtx,
            redirects = redirects,
            suppressedEntryIds = suppressedEntryIds,
            knownEntryIds = knownEntryIds,
            existingMemberships = existingMemberships,
            tombstones = tombstones,
            childrenByParent = childrenByParent,
        )
    val upserts = ArrayList<CollectionEntryEntity>()
    val linkedFeedIds = HashSet<String>()

    for (ce in incoming) {
        val resolved = resolveIncomingMembershipDto(ce, ctx) ?: continue
        resolved.second?.let { natKey ->
            txCtx.deleteTombstone(TOMBSTONE_ENTITY_COLLECTION_ENTRY, natKey)
        }
        val row = resolved.first
        existingMemberships[row.collectionId to row.entryId] = row
        childrenByParent.getOrPut(row.collectionId) { HashSet() }.add(row.entryId)
        upserts.add(row)
        if (row.collectionId in feedIds) {
            linkedFeedIds.add(row.collectionId)
        }
    }
    if (upserts.isNotEmpty()) {
        dao.upsertCollectionEntries(upserts)
    }
    for (fid in linkedFeedIds) {
        dao.clearFallbackFeedTitleForFeed(fid)
    }
}

private fun collectMembershipCandidateIds(
    incoming: List<SyncCollectionEntryDto>,
    redirects: MergeRedirectIndex,
): Set<String> =
    buildSet(incoming.size * 2) {
        for (ce in incoming) {
            addRawAndRedirected(this, ce.collectionId, redirects)
            addRawAndRedirected(this, ce.entryId, redirects)
        }
    }

private fun addRawAndRedirected(
    out: MutableSet<String>,
    rawId: String,
    redirects: MergeRedirectIndex,
) {
    val clean = rawId.trim()
    if (clean.isEmpty()) return
    out.add(clean)
    val resolved = redirects.resolve(clean)
    if (resolved.isNotEmpty()) out.add(resolved)
}

private suspend fun loadBatchExistingMemberships(
    dao: RocheDao,
    incoming: List<SyncCollectionEntryDto>,
    redirects: MergeRedirectIndex,
    knownEntryIds: Set<String>,
): MutableMap<Pair<String, String>, CollectionEntryEntity> {
    val entryIds =
        incoming.mapNotNull { resolveKnownEntryId(it.entryId, redirects, knownEntryIds) }.distinct()
    val result = HashMap<Pair<String, String>, CollectionEntryEntity>(entryIds.size)
    for (chunk in entryIds.chunked(LOG_SYNC_BIND_CHUNK_SIZE)) {
        for (mem in dao.getMembershipsByEntryIds(chunk)) {
            result[mem.collectionId to mem.entryId] = mem
        }
    }
    return result
}

/**
 * Loads only edges whose target (`entryId`) is itself a collection parent (either in DB or in
 * [incoming]). Any edge targeting a sink node with out-degree 0 can never lie on a directed cycle
 * back to `parentCollectionId`.
 */
private suspend fun loadCycleCheckEdgesForBatch(
    dao: RocheDao,
    incoming: List<SyncCollectionEntryDto>,
    redirects: MergeRedirectIndex,
    knownEntryIds: Set<String>,
): MutableMap<String, MutableSet<String>> {
    val parentIds = LinkedHashSet<String>()
    parentIds.addAll(dao.getDistinctCollectionParents())
    for (ce in incoming) {
        resolveKnownEntryId(ce.collectionId, redirects, knownEntryIds)?.let(parentIds::add)
    }
    val childrenByParent = HashMap<String, MutableSet<String>>()
    for (chunk in parentIds.chunked(LOG_SYNC_BIND_CHUNK_SIZE)) {
        for (mem in dao.getMembershipsByEntryIds(chunk)) {
            childrenByParent.getOrPut(mem.collectionId) { HashSet() }.add(mem.entryId)
        }
    }
    return childrenByParent
}

@Suppress("LongParameterList")
private data class IncomingMembershipCtx(
    val txCtx: SyncTransactionContext,
    val redirects: MergeRedirectIndex,
    val suppressedEntryIds: Set<String>,
    val knownEntryIds: Set<String>,
    val existingMemberships: Map<Pair<String, String>, CollectionEntryEntity>,
    val tombstones: Map<String, TombstoneEntity>,
    val childrenByParent: Map<String, Set<String>>,
)

private fun resolveKnownEntryId(
    rawId: String,
    redirects: MergeRedirectIndex,
    knownEntryIds: Set<String>,
): String? {
    val clean = rawId.trim()
    if (clean.isEmpty()) return null
    val resolved = redirects.resolve(clean)
    return when {
        resolved.isNotEmpty() && resolved in knownEntryIds -> resolved
        clean in knownEntryIds -> clean
        else -> null
    }
}

private fun resolveIncomingMembershipDto(
    ce: SyncCollectionEntryDto,
    ctx: IncomingMembershipCtx,
): Pair<CollectionEntryEntity, String?>? {
    val rawColId = ce.collectionId.trim()
    val rawEntryId = ce.entryId.trim()
    val colId = resolveKnownEntryId(rawColId, ctx.redirects, ctx.knownEntryIds) ?: return null
    val entryId = resolveKnownEntryId(rawEntryId, ctx.redirects, ctx.knownEntryIds) ?: return null
    if (isInvalidOrSuppressedEdge(rawColId, rawEntryId, colId, entryId, ctx.suppressedEntryIds)) {
        return null
    }
    val memHlc = ctx.txCtx.resolveHlc(ce.hlc, ce.addedAt)
    val natKey = collectionEntryNaturalKey(colId, entryId)
    val tomb = ctx.tombstones[natKey]
    if (tomb != null && compareHlc(tomb.hlc, memHlc) >= 0) return null

    val existing = ctx.existingMemberships[colId to entryId]
    val incomingWins = shouldIncomingWinHlc(memHlc, existing?.hlc, existing?.isLocalDirty == true)
    if (!incomingWins || wouldIntroduceCycleInGraph(ctx.childrenByParent, colId, entryId)) {
        return null
    }
    val entity =
        CollectionEntryEntity(
            collectionId = colId,
            entryId = entryId,
            position = ce.position?.takeIf { it.isFinite() } ?: existing?.position,
            addedAt = ce.addedAt.ifBlank { ctx.txCtx.nowIso },
            hlc = maxHlc(memHlc, existing?.hlc),
            isLocalDirty = false,
        )
    return entity to tomb?.let { natKey }
}

private fun isInvalidOrSuppressedEdge(
    rawColId: String,
    rawEntryId: String,
    colId: String,
    entryId: String,
    suppressedEntryIds: Set<String>,
): Boolean {
    if (colId.isEmpty() || entryId.isEmpty() || colId == entryId) return true
    return listOf(rawColId, rawEntryId, colId, entryId).any { it in suppressedEntryIds }
}

private data class IncomingLogsMergePlan(
    val toInsert: List<ConsumptionLogEntity>,
    val maxConsumedHlcByEntry: Map<String, String>,
    val replacedAutoLogIds: Set<String>,
    val clearedTombstoneIds: Set<String>,
)

private data class LoadedSyncExistingLogs(
    val existingById: Map<String, ConsumptionLogEntity>,
    val existingConsumedByEntry: Map<String, List<ConsumptionLogEntity>>,
)

private suspend fun loadExistingLogsForSyncBatch(
    dao: RocheDao,
    candidateLogIds: Set<String>,
    candidateEntryIds: Set<String>,
): LoadedSyncExistingLogs {
    val existingById = HashMap<String, ConsumptionLogEntity>(candidateLogIds.size)
    for (chunk in candidateLogIds.chunked(LOG_SYNC_BIND_CHUNK_SIZE)) {
        for (row in dao.getConsumptionLogsByIds(chunk)) {
            existingById[row.id] = row
        }
    }
    val existingConsumedByEntry = HashMap<String, MutableList<ConsumptionLogEntity>>()
    for (chunk in candidateEntryIds.chunked(LOG_SYNC_BIND_CHUNK_SIZE)) {
        for (row in dao.getConsumedLogsForEntries(chunk)) {
            existingById.putIfAbsent(row.id, row)
            existingConsumedByEntry.getOrPut(row.entryId) { ArrayList() }.add(row)
        }
    }
    return LoadedSyncExistingLogs(existingById, existingConsumedByEntry)
}

private suspend fun mergeConsumptionLogsInDao(
    txCtx: SyncTransactionContext,
    incoming: List<SyncConsumptionLogDto>,
    redirects: MergeRedirectIndex,
) {
    if (incoming.isEmpty()) return
    val dao = txCtx.dao
    val logEntryCandidates =
        buildSet(incoming.size) {
            for (log in incoming) {
                addRawAndRedirected(this, log.entryId, redirects)
            }
        }
    val knownEntryIds = txCtx.resolveKnownEntryIds(logEntryCandidates)
    val resolvedIncoming = ArrayList<Pair<SyncConsumptionLogDto, String>>(incoming.size)
    val candidateLogIds = HashSet<String>(incoming.size * 2)
    val candidateEntryIds = HashSet<String>(incoming.size)
    for (log in incoming) {
        val entryId = resolveKnownEntryId(log.entryId, redirects, knownEntryIds) ?: continue
        resolvedIncoming.add(log to entryId)
        candidateEntryIds.add(entryId)
        val status = ConsumptionStatus.fromWireValue(log.status)
        candidateLogIds.add(resolveSyncIncomingLogId(log, entryId, status))
        candidateLogIds.add(deterministicAutoLogId(entryId))
    }
    if (resolvedIncoming.isEmpty()) return

    val loaded = loadExistingLogsForSyncBatch(dao, candidateLogIds, candidateEntryIds)
    val acc =
        IncomingLogsAcc(
            txCtx = txCtx,
            existingById = loaded.existingById,
            existingConsumedByEntry = loaded.existingConsumedByEntry,
            tombstonesById = txCtx.tombstonesFor(TOMBSTONE_ENTITY_CONSUMPTION_LOG),
        )
    for ((log, entryId) in resolvedIncoming) {
        acc.accept(log, entryId)
    }
    val plan = acc.toPlan()
    plan.clearedTombstoneIds.forEach {
        txCtx.deleteTombstone(TOMBSTONE_ENTITY_CONSUMPTION_LOG, it)
    }
    plan.replacedAutoLogIds.forEach { dao.deleteConsumptionLogById(it) }
    for (row in plan.toInsert) {
        if (row.id in loaded.existingById) {
            dao.upsertConsumptionLog(row)
        } else {
            dao.insertConsumptionLogIgnore(row)
        }
    }
    if (plan.maxConsumedHlcByEntry.isNotEmpty()) {
        prunePromotedWantMemberships(txCtx, plan.maxConsumedHlcByEntry)
    }
}

internal fun resolveSyncIncomingLogId(
    log: SyncConsumptionLogDto,
    entryId: String,
    status: ConsumptionStatus,
): String {
    val explicit = log.id.trim()
    if (explicit.isNotEmpty()) return explicit
    val tsMillis = parseIsoInstant(log.ts)?.toEpochMilli() ?: 0L
    return deterministicConsumptionLogId(entryId, tsMillis, status.wireValue)
}

internal fun normalizeSyncLogTimestamp(
    rawTs: String,
    existingTs: String?,
    fallbackIso: String,
): String {
    val trimmed = rawTs.trim()
    if (trimmed.isNotEmpty()) {
        return parseIsoInstant(trimmed)?.toString() ?: trimmed
    }
    return existingTs ?: fallbackIso
}

private const val LOG_SYNC_BIND_CHUNK_SIZE = 450

private class IncomingLogsAcc(
    private val txCtx: SyncTransactionContext,
    private val existingById: Map<String, ConsumptionLogEntity>,
    private val existingConsumedByEntry: Map<String, List<ConsumptionLogEntity>>,
    private val tombstonesById: Map<String, TombstoneEntity>,
) {
    private val consumedInBatch = HashSet<String>(existingConsumedByEntry.keys)
    private val toInsert = ArrayList<ConsumptionLogEntity>()
    private val maxConsumedHlcByEntry = HashMap<String, String>()
    private val replacedAutoIds = HashSet<String>()
    private val clearedTombstoneIds = HashSet<String>()

    fun accept(log: SyncConsumptionLogDto, entryId: String) {
        val status = ConsumptionStatus.fromWireValue(log.status)
        val id = resolveSyncIncomingLogId(log, entryId, status)
        val autoLogId = deterministicAutoLogId(entryId)
        val isConsumed = status == ConsumptionStatus.CONSUMED
        val logHlc = txCtx.resolveHlc(log.hlc, log.ts)
        if (!checkAndClearLogTombstone(id, logHlc)) return

        val existing = existingById[id]
        if (existing != null) {
            if (!shouldIncomingWinHlc(logHlc, existing.hlc, existing.isLocalDirty)) {
                return
            }
        } else if (isConsumed && id == autoLogId && entryId in consumedInBatch) {
            recordConsumedHlc(entryId, logHlc)
            return
        }
        if (isConsumed && id != autoLogId) {
            markReplacedAutoLogIfNeeded(entryId, autoLogId)
        }
        val normalizedTs = normalizeSyncLogTimestamp(log.ts, existing?.ts, txCtx.nowIso)
        toInsert.add(
            ConsumptionLogEntity(
                id = id,
                entryId = entryId,
                ts = normalizedTs,
                status = status.wireValue,
                notes = log.notes?.trim()?.takeIf { it.isNotEmpty() },
                createdAt = log.createdAt ?: existing?.createdAt ?: txCtx.nowIso,
                hlc = maxHlc(logHlc, existing?.hlc),
                isLocalDirty = false,
            )
        )
        if (isConsumed) {
            consumedInBatch.add(entryId)
            recordConsumedHlc(entryId, logHlc)
        }
    }

    private fun checkAndClearLogTombstone(id: String, logHlc: String): Boolean {
        val tomb = tombstonesById[id] ?: return true
        if (compareHlc(tomb.hlc, logHlc) >= 0) return false
        clearedTombstoneIds.add(id)
        return true
    }

    private fun markReplacedAutoLogIfNeeded(entryId: String, autoLogId: String) {
        existingConsumedByEntry[entryId]
            ?.firstOrNull { it.id == autoLogId && it.notes == null && !it.isLocalDirty }
            ?.let { replacedAutoIds.add(it.id) }
    }

    private fun recordConsumedHlc(entryId: String, logHlc: String) {
        var best = maxHlc(maxConsumedHlcByEntry[entryId], logHlc)
        for (existing in existingConsumedByEntry[entryId].orEmpty()) {
            best = maxHlc(best, existing.hlc)
        }
        maxConsumedHlcByEntry[entryId] = best
    }

    fun toPlan(): IncomingLogsMergePlan =
        IncomingLogsMergePlan(
            toInsert = toInsert,
            maxConsumedHlcByEntry = maxConsumedHlcByEntry,
            replacedAutoLogIds = replacedAutoIds,
            clearedTombstoneIds = clearedTombstoneIds,
        )
}

private suspend fun prunePromotedWantMemberships(
    txCtx: SyncTransactionContext,
    maxConsumedHlcByEntry: Map<String, String>,
) {
    val wantIds =
        txCtx
            .specsById()
            .values
            .filter {
                CollectionRole.fromWireValue(it.role) == CollectionRole.WANT ||
                    it.collectionId == UP_NEXT_COLLECTION_ID
            }
            .mapTo(HashSet()) { it.collectionId }
    if (wantIds.isEmpty()) return
    val toRemove = ArrayList<Pair<String, String>>()
    for (chunk in maxConsumedHlcByEntry.keys.chunked(LOG_SYNC_BIND_CHUNK_SIZE)) {
        for (mem in txCtx.dao.getMembershipsByEntryIds(chunk)) {
            val consumedHlc =
                if (mem.collectionId in wantIds) maxConsumedHlcByEntry[mem.entryId] else null
            if (consumedHlc != null && compareHlc(mem.hlc, consumedHlc) <= 0) {
                toRemove.add(mem.collectionId to mem.entryId)
            }
        }
    }
    for ((colId, entryId) in toRemove) {
        txCtx.dao.deleteCollectionEntry(colId, entryId)
    }
}

private suspend fun mergeIncomingComparisonsInDao(
    txCtx: SyncTransactionContext,
    incoming: List<SyncComparisonDto>,
    redirects: MergeRedirectIndex,
) {
    if (incoming.isEmpty()) return
    val scopeCandidates = buildSet {
        for (comp in incoming) {
            comp.scopeCollectionId?.let { addRawAndRedirected(this, it, redirects) }
        }
    }
    val knownScopeIds = txCtx.resolveKnownEntryIds(scopeCandidates)
    val toInsert = incoming.mapNotNull { comp ->
        resolveIncomingComparisonDto(
            txCtx = txCtx,
            knownScopeIds = knownScopeIds,
            comp = comp,
            redirects = redirects,
        )
    }
    if (toInsert.isNotEmpty()) {
        txCtx.dao.insertComparisonsIgnore(toInsert)
    }
}

private suspend fun resolveIncomingComparisonDto(
    txCtx: SyncTransactionContext,
    knownScopeIds: Set<String>,
    comp: SyncComparisonDto,
    redirects: MergeRedirectIndex,
): ComparisonEntity? {
    val canonicalOrdering = canonicalizeIncomingOrdering(comp.ordering, redirects)
    if (EpRankingEngine.validateOrdering(canonicalOrdering).isFailure) return null
    val rawScope = comp.scopeCollectionId?.trim()?.takeIf { it.isNotEmpty() }
    val scope = rawScope?.let { raw ->
        resolveKnownEntryId(raw, redirects, knownScopeIds) ?: return null
    }
    val tsMillis = parseIsoInstant(comp.ts)?.toEpochMilli() ?: 0L
    val wasRewritten = canonicalOrdering != comp.ordering || scope != rawScope
    val rawId = comp.id.trim()
    val id =
        rawId.takeIf { it.isNotEmpty() && !wasRewritten }
            ?: deterministicComparisonId(scope, tsMillis, canonicalOrdering)
    val compHlc = txCtx.resolveHlc(comp.hlc, comp.ts)
    val idsToCheck =
        if (wasRewritten && rawId.isNotEmpty() && rawId != id) {
            listOf(id, rawId)
        } else {
            listOf(id)
        }
    if (txCtx.isSuppressedByAnyTombstone(TOMBSTONE_ENTITY_COMPARISON, idsToCheck, compHlc)) {
        return null
    }
    return ComparisonEntity(
        id = id,
        ts = comp.ts.ifBlank { txCtx.nowIso },
        scopeCollectionId = scope,
        orderingJson = canonicalOrderingJson(canonicalOrdering),
        createdAt = comp.createdAt ?: txCtx.nowIso,
        hlc = compHlc,
        isLocalDirty = false,
    )
}

private fun canonicalizeIncomingOrdering(
    ordering: List<List<String>>,
    redirects: MergeRedirectIndex,
): List<List<String>> {
    if (redirects.isEmpty) return ordering
    val seen = HashSet<String>()
    return ordering.mapNotNull { group ->
        group
            .map { redirects.resolve(it) }
            .filter { it.isNotEmpty() && seen.add(it) }
            .takeIf { it.isNotEmpty() }
    }
}

private suspend fun mergeIncomingGeneratorsInDao(
    txCtx: SyncTransactionContext,
    catalogStore: CatalogStore?,
    incoming: List<SyncCollectionGeneratorDto>,
    redirects: MergeRedirectIndex,
    allowLocalAutoAdvance: Boolean,
) {
    if (incoming.isEmpty() && !allowLocalAutoAdvance && redirects.isEmpty) return
    val specsById = txCtx.specsById()
    val localByColId = txCtx.dao.getAllCollectionGenerators().associateBy { it.collectionId }
    val remoteByColId =
        filterTombstonedGenerators(
            txCtx = txCtx,
            remoteByColId = indexEligibleRemoteGenerators(incoming, specsById, redirects),
        )
    val candidateIds =
        (localByColId.keys + remoteByColId.keys).distinct().filter { it != STARRED_COLLECTION_ID }
    for (colId in candidateIds) {
        val merged =
            reconcileSingleGeneratorInDao(
                txCtx = txCtx,
                catalogStore = catalogStore,
                colId = colId,
                localGen = localByColId[colId],
                remoteGen = remoteByColId[colId],
                redirects = redirects,
                allowLocalAutoAdvance = allowLocalAutoAdvance,
            )
        if (merged != localByColId[colId]) {
            txCtx.dao.upsertCollectionGenerator(merged)
        }
    }
}

private suspend fun filterTombstonedGenerators(
    txCtx: SyncTransactionContext,
    remoteByColId: Map<String, SyncCollectionGeneratorDto>,
): Map<String, SyncCollectionGeneratorDto> {
    if (remoteByColId.isEmpty()) return remoteByColId
    val filtered = LinkedHashMap<String, SyncCollectionGeneratorDto>(remoteByColId.size)
    for ((colId, remote) in remoteByColId) {
        val incHlc = txCtx.resolveHlc(remote.hlc, remote.updatedAt)
        if (!txCtx.isSuppressedByTombstone(TOMBSTONE_ENTITY_COLLECTION_GENERATOR, colId, incHlc)) {
            filtered[colId] = remote
        }
    }
    return filtered
}

private fun indexEligibleRemoteGenerators(
    incoming: List<SyncCollectionGeneratorDto>,
    specsById: Map<String, CollectionSpecEntity>,
    redirects: MergeRedirectIndex,
): Map<String, SyncCollectionGeneratorDto> {
    val remoteByColId = LinkedHashMap<String, SyncCollectionGeneratorDto>()
    for (remote in incoming) {
        val rawColId = remote.collectionId.trim()
        if (rawColId.isNotEmpty()) {
            val resolvedColId = redirects.resolve(rawColId)
            val spec = specsById[resolvedColId]
            if (spec != null && isGeneratorEligible(spec)) {
                remoteByColId[resolvedColId] = remote.copy(collectionId = resolvedColId)
            }
        }
    }
    return remoteByColId
}

@Suppress("LongParameterList")
private suspend fun reconcileSingleGeneratorInDao(
    txCtx: SyncTransactionContext,
    catalogStore: CatalogStore?,
    colId: String,
    localGen: CollectionGeneratorEntity?,
    remoteGen: SyncCollectionGeneratorDto?,
    redirects: MergeRedirectIndex,
    allowLocalAutoAdvance: Boolean,
): CollectionGeneratorEntity {
    var base = selectBaseGeneratorEntity(txCtx, colId, localGen, remoteGen)
    val activeId = base.currentEntryId?.takeIf { it.isNotBlank() }?.let { redirects.resolve(it) }
    if (activeId != base.currentEntryId) {
        base = base.copy(currentEntryId = activeId)
    }
    if (allowLocalAutoAdvance) {
        if (
            !activeId.isNullOrBlank() && isDrawConfirmedIneligible(txCtx, colId, activeId, base.hlc)
        ) {
            val hlc = txCtx.nextLocalHlc()
            base =
                base.copy(
                    currentEntryId = null,
                    drawnAt = null,
                    updatedAt = txCtx.nowIso,
                    hlc = hlc,
                    isLocalDirty = true,
                )
        }
        if (base.enabled && base.currentEntryId.isNullOrBlank() && catalogStore != null) {
            val drawn = catalogStore.drawRandomRemainingId(colId)
            if (drawn != null) {
                val hlc = txCtx.nextLocalHlc()
                base =
                    base.copy(
                        currentEntryId = drawn,
                        drawnAt = txCtx.nowIso,
                        updatedAt = txCtx.nowIso,
                        hlc = hlc,
                        isLocalDirty = true,
                    )
            }
        }
    }
    return base
}

/**
 * Returns `true` only when positive local state confirms that [entryId] can no longer be the active
 * draw for [colId] (terminal consumption log, merge redirect, or explicit entry/membership
 * tombstone). A missing local `entries` or `collection_entries` row without a matching tombstone
 * indicates a local cache gap rather than a deletion and must never trigger a dirty redraw that
 * overwrites a peer's authoritative draw.
 */
private suspend fun isDrawConfirmedIneligible(
    txCtx: SyncTransactionContext,
    colId: String,
    entryId: String,
    baseHlc: String,
): Boolean {
    val dao = txCtx.dao
    if (dao.countTerminalLogsForEntry(entryId) > 0) return true
    val entry = dao.getEntryById(entryId)
    if (entry != null && !entry.mergedIntoId.isNullOrBlank()) return true
    val entryTomb = txCtx.tombstonesFor(TOMBSTONE_ENTITY_ENTRY)[entryId]
    if (entry == null && entryTomb != null && compareHlc(entryTomb.hlc, baseHlc) >= 0) {
        return true
    }
    val membershipKey = collectionEntryNaturalKey(colId, entryId)
    val memTomb = txCtx.tombstonesFor(TOMBSTONE_ENTITY_COLLECTION_ENTRY)[membershipKey]
    val inPool = dao.getCollectionEntry(colId, entryId) != null
    return !inPool && memTomb != null && compareHlc(memTomb.hlc, baseHlc) >= 0
}

private fun selectBaseGeneratorEntity(
    txCtx: SyncTransactionContext,
    collectionId: String,
    localGen: CollectionGeneratorEntity?,
    remoteGen: SyncCollectionGeneratorDto?,
): CollectionGeneratorEntity {
    val selected =
        if (remoteGen != null) {
            val remHlc = txCtx.resolveHlc(remoteGen.hlc, remoteGen.updatedAt)
            val remoteEntryId = remoteGen.currentEntryId?.trim()?.takeIf { it.isNotEmpty() }
            val localEntryId = localGen?.currentEntryId?.trim()?.takeIf { it.isNotEmpty() }
            val hlcCmp = if (localGen == null) 1 else compareHlc(remHlc, localGen.hlc)
            val preferRemote =
                localGen == null ||
                    hlcCmp > 0 ||
                    hlcCmp == 0 && localEntryId.isNullOrBlank() && !remoteEntryId.isNullOrBlank()
            when {
                preferRemote ->
                    CollectionGeneratorEntity(
                        collectionId = collectionId,
                        enabled = remoteGen.enabled,
                        currentEntryId = remoteEntryId,
                        drawnAt = remoteGen.drawnAt,
                        updatedAt = remoteGen.updatedAt.ifBlank { txCtx.nowIso },
                        hlc = remHlc,
                        isLocalDirty = false,
                    )
                hlcCmp < 0 &&
                    (localGen.enabled != remoteGen.enabled || localEntryId != remoteEntryId) ->
                    localGen.copy(isLocalDirty = true)
                else -> localGen
            }
        } else {
            localGen
        }
    return selected
        ?: CollectionGeneratorEntity(
            collectionId = collectionId,
            enabled = false,
            currentEntryId = null,
            drawnAt = null,
            updatedAt = txCtx.nowIso,
            hlc = HlcTimestamp.fromIsoOrEpoch(txCtx.nowIso, txCtx.localPeerId).encode(),
            isLocalDirty = false,
        )
}

internal class DuplicateFoldBatchCache(private val dao: RocheDao) {
    private var generatorsByColId: MutableMap<String, CollectionGeneratorEntity>? = null

    suspend fun generatorsByColId(): MutableMap<String, CollectionGeneratorEntity> =
        generatorsByColId
            ?: dao.getAllCollectionGenerators()
                .associateByTo(HashMap()) { it.collectionId }
                .also { generatorsByColId = it }
}

@Suppress("LongParameterList")
internal suspend fun foldMergedDuplicateInDao(
    dao: RocheDao,
    dupId: String,
    canonId: String,
    nowIso: String,
    cache: DuplicateFoldBatchCache? = null,
    collectionEntryTombstones: MutableMap<String, TombstoneEntity> = HashMap(),
) {
    if (dupId == canonId || dao.getEntryById(canonId) == null) return
    val batch = cache ?: DuplicateFoldBatchCache(dao)
    dao.repointMergedIntoEntries(dupId = dupId, canonId = canonId, updatedAt = nowIso)
    backfillCanonicalEntryOnFold(dao = dao, dupId = dupId, canonId = canonId, nowIso = nowIso)
    dao.deleteManualCollectionSpec(dupId)
    dao.repointIdentifiersToEntry(dupId, canonId)
    mergeFoldedEntryContentInDao(dao = dao, dupId = dupId, canonId = canonId)
    mergeFoldedEntryStateInDao(dao = dao, dupId = dupId, canonId = canonId, nowIso = nowIso)
    repointMergedMembershipsInDao(dao, dupId, canonId, nowIso, collectionEntryTombstones)
    dao.repointConsumptionLogsToEntry(dupId, canonId)
    repointMergedComparisonsInDao(dao, dupId, canonId)
    val generators = batch.generatorsByColId()
    val updatedGenerators = ArrayList<CollectionGeneratorEntity>()
    for (gen in generators.values) {
        if (gen.currentEntryId == dupId) {
            val updated = gen.copy(currentEntryId = canonId, updatedAt = nowIso)
            dao.upsertCollectionGenerator(updated)
            updatedGenerators.add(updated)
        }
    }
    for (updated in updatedGenerators) {
        generators[updated.collectionId] = updated
    }
}

private suspend fun backfillCanonicalEntryOnFold(
    dao: RocheDao,
    dupId: String,
    canonId: String,
    nowIso: String,
) {
    val dup = dao.getEntryById(dupId) ?: return
    val canon = dao.getEntryById(canonId) ?: return
    val updated =
        canon.copy(
            creatorsJson = pickNonEmptyJson(canon.creatorsJson, dup.creatorsJson, "[]"),
            url = firstNonBlank(canon.url, dup.url),
            publishedAt = firstNonBlank(canon.publishedAt, dup.publishedAt),
            releaseYear = canon.releaseYear ?: dup.releaseYear,
            summary = firstNonBlank(canon.summary, dup.summary),
            thumbnailUrl = firstNonBlank(canon.thumbnailUrl, dup.thumbnailUrl),
            metadataJson =
                mergeEntryMetadataJson(
                    existingJson = canon.metadataJson,
                    incomingMeta = parseMetadataJsonObject(dup.metadataJson),
                    incomingWins = false,
                ),
            updatedAt = nowIso,
        )
    if (updated != canon) {
        dao.upsertEntry(updated)
    }
}

private fun pickNonEmptyJson(canon: String, dup: String, emptyLiteral: String): String {
    val canonEmpty = isEmptyJsonLiteral(canon, emptyLiteral)
    val dupEmpty = isEmptyJsonLiteral(dup, emptyLiteral)
    return if (canonEmpty && !dupEmpty) dup else canon
}

private fun isEmptyJsonLiteral(raw: String, emptyLiteral: String): Boolean {
    val trimmed = raw.trim()
    return trimmed.isEmpty() || trimmed == emptyLiteral
}

private fun firstNonBlank(primary: String?, fallback: String?): String? =
    primary?.takeIf { it.isNotBlank() } ?: fallback

private suspend fun mergeFoldedEntryContentInDao(
    dao: RocheDao,
    dupId: String,
    canonId: String,
) {
    val dupContent = dao.getEntryContentById(dupId) ?: return
    val canonContent = dao.getEntryContentById(canonId)
    val merged =
        if (canonContent == null) {
            dupContent.copy(entryId = canonId)
        } else {
            EntryContentEntity(
                entryId = canonId,
                contentType = canonContent.contentType.ifBlank { dupContent.contentType },
                contentText =
                    canonContent.contentText?.takeIf { it.isNotBlank() } ?: dupContent.contentText,
                contentHtml =
                    canonContent.contentHtml?.takeIf { it.isNotBlank() } ?: dupContent.contentHtml,
                audioUrl = canonContent.audioUrl?.takeIf { it.isNotBlank() } ?: dupContent.audioUrl,
                duration = canonContent.duration?.takeIf { it.isNotBlank() } ?: dupContent.duration,
                thumbnailMediaId =
                    canonContent.thumbnailMediaId?.takeIf { it.isNotBlank() }
                        ?: dupContent.thumbnailMediaId,
                fallbackFeedTitle =
                    canonContent.fallbackFeedTitle?.takeIf { it.isNotBlank() }
                        ?: dupContent.fallbackFeedTitle,
            )
        }
    dao.upsertEntryContent(merged)
    dao.deleteEntryContentById(dupId)
}

private suspend fun mergeFoldedEntryStateInDao(
    dao: RocheDao,
    dupId: String,
    canonId: String,
    nowIso: String,
) {
    val dupState = dao.getEntryStateById(dupId) ?: return
    val canonState = dao.getEntryStateById(canonId)
    val merged =
        if (canonState == null) {
            dupState.copy(entryId = canonId, updatedAt = nowIso)
        } else {
            val mergedInbox =
                joinInboxState(
                    normalizeInboxState(canonState.inboxState, fallback = "none"),
                    normalizeInboxState(dupState.inboxState, fallback = "none"),
                )
            EntryStateEntity(
                entryId = canonId,
                inboxState = mergedInbox,
                readAt = earlierIsoTimestamp(canonState.readAt, dupState.readAt),
                progress =
                    maxOf(
                        clampFiniteProgress(canonState.progress),
                        clampFiniteProgress(dupState.progress),
                    ),
                interactionUpdatedAt =
                    newerIsoTimestamp(
                        canonState.interactionUpdatedAt,
                        dupState.interactionUpdatedAt,
                    ),
                updatedAt = nowIso,
                isCachedOffline = canonState.isCachedOffline || dupState.isCachedOffline,
                hlc = maxHlc(canonState.hlc, dupState.hlc),
                isLocalDirty = canonState.isLocalDirty || dupState.isLocalDirty,
            )
        }
    dao.upsertEntryState(merged)
    dao.deleteEntryStateById(dupId)
}

private suspend fun repointMergedMembershipsInDao(
    dao: RocheDao,
    dupId: String,
    canonId: String,
    nowIso: String,
    collectionEntryTombstones: MutableMap<String, TombstoneEntity>,
) {
    val dupMemberships = dao.getMembershipsInvolvingEntry(dupId)
    if (dupMemberships.isEmpty()) return
    val existingTargetByKey =
        dao.getMembershipsInvolvingEntry(canonId).associateByTo(HashMap()) {
            it.collectionId to it.entryId
        }
    val migrated = ArrayList<CollectionEntryEntity>(dupMemberships.size)
    val clearedTombstoneKeys = ArrayList<String>()
    for (mem in dupMemberships) {
        planMergedMembershipMigration(
            mem = mem,
            dupId = dupId,
            canonId = canonId,
            nowIso = nowIso,
            collectionEntryTombstones = collectionEntryTombstones,
            existingTargetByKey = existingTargetByKey,
            migrated = migrated,
            clearedTombstoneKeys = clearedTombstoneKeys,
        )
    }
    dao.deleteMergedDupMemberships(dupId)
    for (natKey in clearedTombstoneKeys) {
        dao.deleteTombstone(TOMBSTONE_ENTITY_COLLECTION_ENTRY, natKey)
        collectionEntryTombstones.remove(natKey)
    }
    if (migrated.isNotEmpty()) {
        dao.upsertCollectionEntries(migrated)
    }
}

@Suppress("LongParameterList")
private fun planMergedMembershipMigration(
    mem: CollectionEntryEntity,
    dupId: String,
    canonId: String,
    nowIso: String,
    collectionEntryTombstones: Map<String, TombstoneEntity>,
    existingTargetByKey: MutableMap<Pair<String, String>, CollectionEntryEntity>,
    migrated: MutableList<CollectionEntryEntity>,
    clearedTombstoneKeys: MutableList<String>,
) {
    val targetColId = if (mem.collectionId == dupId) canonId else mem.collectionId
    val targetEntryId = if (mem.entryId == dupId) canonId else mem.entryId
    if (targetColId == targetEntryId) return
    val natKey = collectionEntryNaturalKey(targetColId, targetEntryId)
    val tomb = collectionEntryTombstones[natKey]
    if (tomb != null && compareHlc(tomb.hlc, mem.hlc) >= 0) return
    if (tomb != null) {
        clearedTombstoneKeys.add(natKey)
    }
    val key = targetColId to targetEntryId
    val existingTarget = existingTargetByKey[key]
    val next =
        when {
            existingTarget == null ->
                mem.copy(collectionId = targetColId, entryId = targetEntryId, addedAt = nowIso)
            compareHlc(mem.hlc, existingTarget.hlc) > 0 -> existingTarget.copy(hlc = mem.hlc)
            else -> null
        }
    if (next != null) {
        existingTargetByKey[key] = next
        migrated.add(next)
    }
}

private suspend fun repointMergedComparisonsInDao(
    dao: RocheDao,
    dupId: String,
    canonId: String,
) {
    val affected = dao.getComparisonsInvolvingEntry(dupId, buildSqlContainsPattern("\"$dupId\""))
    for (comp in affected) {
        val parsed = decodeComparisonOrdering(comp.orderingJson) ?: continue
        val newScope = if (comp.scopeCollectionId == dupId) canonId else comp.scopeCollectionId
        val rewritten = rewriteOrderingAfterMerge(parsed, dupId, canonId)
        if (newScope != comp.scopeCollectionId || rewritten != parsed) {
            dao.deleteComparisonById(comp.id)
            if (rewritten.sumOf { it.size } >= EpRankingEngine.MIN_K) {
                val tsMillis = parseIsoInstant(comp.ts)?.toEpochMilli() ?: 0L
                val newId = deterministicComparisonId(newScope, tsMillis, rewritten)
                val updated =
                    comp.copy(
                        id = newId,
                        scopeCollectionId = newScope,
                        orderingJson = canonicalOrderingJson(rewritten),
                    )
                dao.insertComparisonIgnore(updated)
            }
        }
    }
}

internal fun rewriteOrderingAfterMerge(
    ordering: List<List<String>>,
    dupId: String,
    canonId: String,
): List<List<String>> {
    val seen = HashSet<String>()
    return ordering.mapNotNull { group ->
        val dedupGroup =
            group.map { id -> if (id == dupId) canonId else id }.filter { seen.add(it) }
        dedupGroup.takeIf { it.isNotEmpty() }
    }
}
