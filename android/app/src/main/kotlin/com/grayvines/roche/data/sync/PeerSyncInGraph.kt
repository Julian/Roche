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
import com.grayvines.roche.core.canonicalizeLegacyWantCollectionId
import com.grayvines.roche.core.canonicalizeUrlMatchKey
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.core.deterministicAutoLogId
import com.grayvines.roche.core.deterministicComparisonId
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.core.maxHlc
import com.grayvines.roche.core.mergeEntryMetadataJson
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.parseMetadataJsonObject
import com.grayvines.roche.core.toSafeEpochMilli
import com.grayvines.roche.data.catalog.CatalogSyncPort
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
import com.grayvines.roche.data.local.getLiveLinkedComponentSiblingIds
import com.grayvines.roche.data.local.hasOmittedUrlIdentityIdentifiers
import com.grayvines.roche.data.local.isArchivedOrFinishedInTx
import com.grayvines.roche.data.local.isDynamic
import com.grayvines.roche.data.local.listSatisfiedRebroadcastIds
import com.grayvines.roche.data.local.rewriteLinksForMergedEntry
import com.grayvines.roche.data.local.rewriteRebroadcastForMergedEntry
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncCollectionEntryDto
import com.grayvines.roche.data.remote.SyncCollectionGeneratorDto
import com.grayvines.roche.data.remote.SyncComparisonDto
import com.grayvines.roche.data.remote.SyncConsumptionLogDto
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.ranking.EpRankingEngine
import uniffi.roche_core.ResolvedConsumptionLogId
import uniffi.roche_core_ffi.FfiCollectionEntryMergeSnapshot
import uniffi.roche_core_ffi.FfiGeneratorMergeSnapshot
import uniffi.roche_core_ffi.crdtCanonicalizeComparisonOrderingsBatch
import uniffi.roche_core_ffi.crdtMergeEntryStateForDuplicateFold
import uniffi.roche_core_ffi.crdtResolveIncomingConsumptionLogId
import uniffi.roche_core_ffi.crdtResolveMergedCollectionEntry
import uniffi.roche_core_ffi.crdtResolveWinningGeneratorState
import uniffi.roche_core_ffi.crdtRewriteOrderingAfterMerge
import uniffi.roche_core_ffi.crdtTombstoneBeatsRecord
import uniffi.roche_core_ffi.hlcClampIncomingTimestampIso
import uniffi.roche_core_ffi.hlcClampIncomingUpperTimestampIso

internal suspend fun mergeIncomingCollectionEntriesInTx(
    txCtx: SyncTransactionContext,
    response: PeerSyncResponseDto,
    redirects: MergeRedirectIndex,
    suppressedEntryIds: Set<String> = emptySet(),
    onEntityStage: (SyncEntityKind) -> Unit = {},
) {
    if (response.collectionEntries.isNotEmpty()) {
        onEntityStage(SyncEntityKind.MEMBERSHIPS)
    }
    mergeCollectionEntriesInDao(
        txCtx = txCtx,
        incoming = response.collectionEntries,
        redirects = redirects,
        suppressedEntryIds = suppressedEntryIds,
    )
    if (shouldEnforceItemTombstones(response, redirects, txCtx)) {
        enforceLinkedItemTombstones(txCtx, response, redirects)
    }
}

internal suspend fun mergeIncomingPostLinkGraphEdgesInTx(
    txCtx: SyncTransactionContext,
    catalogStore: CatalogSyncPort?,
    response: PeerSyncResponseDto,
    redirects: MergeRedirectIndex,
    onEntityStage: (SyncEntityKind) -> Unit = {},
) {
    if (response.consumptionLog.isNotEmpty()) {
        onEntityStage(SyncEntityKind.DIARY)
    }
    mergeConsumptionLogsInDao(
        txCtx = txCtx,
        incoming = response.consumptionLog,
        redirects = redirects,
    )
    if (response.comparisons.isNotEmpty()) {
        onEntityStage(SyncEntityKind.RANKINGS)
    }
    mergeIncomingComparisonsInDao(
        txCtx = txCtx,
        incoming = response.comparisons,
        redirects = redirects,
    )
    if (response.collectionEntries.isEmpty() && response.collectionGenerators.isNotEmpty()) {
        onEntityStage(SyncEntityKind.MEMBERSHIPS)
    }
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
    val hasRelevantTombstone =
        response.tombstones.any { tomb ->
            val type = tomb.entityType.trim()
            type.equals(TOMBSTONE_ENTITY_ITEM, ignoreCase = true) ||
                type.equals(TOMBSTONE_ENTITY_COLLECTION_ENTRY, ignoreCase = true) ||
                type.equals(TOMBSTONE_ENTITY_ENTRY, ignoreCase = true)
        }
    val hasInboxOrFeedEntry =
        response.entries.any { it.feedSource != null || it.state != null || it.content != null }
    return when {
        hasRelevantTombstone || hasInboxOrFeedEntry -> {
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
                val resolvedId = canonicalizeCollectionRef(rawId, redirects)
                rawId in wantColIds ||
                    resolvedId in wantColIds ||
                    rawId in feedIds ||
                    resolvedId in feedIds
            }
        }
    }
}

private suspend fun enforceLinkedItemTombstones(
    txCtx: SyncTransactionContext,
    response: PeerSyncResponseDto,
    redirects: MergeRedirectIndex,
) {
    val dao = txCtx.dao
    val itemTombstones = txCtx.tombstonesFor(TOMBSTONE_ENTITY_ITEM)
    if (itemTombstones.isEmpty()) return
    val tombstonedItemUrls = txCtx.itemTombstoneIndex().tombstonedUrls
    if (tombstonedItemUrls.isEmpty()) return
    val requiresTargetedUrlLookup = requiresTargetedTombstoneUrlLookup(response)
    val candidateEntries =
        if (requiresTargetedUrlLookup) {
            loadTargetedInboxEntriesByUrls(dao, tombstonedItemUrls, txCtx = txCtx)
                .entriesById
                .values
                .toList()
        } else {
            loadPageScopedItemTombstoneCandidates(dao, response, redirects)
        }
    val matchedEntries = candidateEntries.filter { entry ->
        val rawUrl = entry.url?.takeIf { it.isNotBlank() }
        entry.mergedIntoId.isNullOrBlank() &&
            rawUrl != null &&
            txCtx.canonicalizeSyncUrlCached(rawUrl) in tombstonedItemUrls
    }
    if (matchedEntries.isEmpty()) return
    val matchedIds = matchedEntries.map { it.id }
    val feedUrlsByColId = txCtx.feedCanonUrlById()
    val wantColIds = loadWantCollectionIds(txCtx)
    val statesById = loadEntryStatesByIdsChunked(dao, matchedIds)
    val membershipsByEntry = loadMembershipsByEntryIds(dao, matchedIds)
    val historyLookup = BulkCatalogHistoryLookup.preload(dao, matchedIds)

    for (entry in matchedEntries) {
        reconcileLinkedInboxTombstone(
            txCtx = txCtx,
            entry = entry,
            state = statesById[entry.id],
            entryMemberships = membershipsByEntry[entry.id].orEmpty(),
            feedUrlsByColId = feedUrlsByColId,
            wantColIds = wantColIds,
            itemTombstones = itemTombstones,
            historyLookup = historyLookup,
        )
    }
}

private fun requiresTargetedTombstoneUrlLookup(response: PeerSyncResponseDto): Boolean =
    response.tombstones.any { tomb ->
        val type = tomb.entityType.trim()
        type.equals(TOMBSTONE_ENTITY_ITEM, ignoreCase = true) ||
            type.equals(TOMBSTONE_ENTITY_ENTRY, ignoreCase = true)
    } ||
        response.entries.any { rec ->
            rec.feedSource != null ||
                rec.id.isBlank() ||
                rec.collectionSpec?.role.equals(CollectionRole.WANT.wireValue, ignoreCase = true)
        }

private suspend fun loadPageScopedItemTombstoneCandidates(
    dao: RocheDao,
    response: PeerSyncResponseDto,
    redirects: MergeRedirectIndex,
): List<EntryEntity> {
    val candidateIds =
        LinkedHashSet<String>(response.entries.size + response.collectionEntries.size)
    for (rec in response.entries) {
        addRawAndRedirected(candidateIds, rec.id, redirects)
    }
    for (ce in response.collectionEntries) {
        addRawAndRedirected(candidateIds, ce.entryId, redirects)
    }
    for (tomb in response.tombstones) {
        if (tomb.entityType.trim().equals(TOMBSTONE_ENTITY_COLLECTION_ENTRY, ignoreCase = true)) {
            val sep = tomb.naturalKey.indexOf('\u0000')
            if (sep >= 0 && sep + 1 < tomb.naturalKey.length) {
                addRawAndRedirected(candidateIds, tomb.naturalKey.substring(sep + 1), redirects)
            }
        }
    }
    if (candidateIds.isEmpty()) return emptyList()
    val result = ArrayList<EntryEntity>(candidateIds.size)
    for (chunk in candidateIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        result.addAll(dao.getEntriesByIds(chunk))
    }
    return result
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
    for (chunk in entryIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (state in dao.getEntryStatesByIds(chunk)) {
            result[state.entryId] = state
        }
    }
    return result
}

private suspend fun loadMembershipsByEntryIds(
    dao: RocheDao,
    entryIds: List<String>,
): Map<String, List<CollectionEntryEntity>> {
    val result = HashMap<String, MutableList<CollectionEntryEntity>>(entryIds.size)
    for (chunk in entryIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (mem in dao.getMembershipsByEntryIds(chunk)) {
            result.getOrPut(mem.entryId) { ArrayList() }.add(mem)
        }
    }
    return result
}

private suspend fun reconcileLinkedInboxTombstone(
    txCtx: SyncTransactionContext,
    entry: EntryEntity,
    state: EntryStateEntity?,
    entryMemberships: List<CollectionEntryEntity>,
    feedUrlsByColId: Map<String, String>,
    wantColIds: Set<String>,
    itemTombstones: Map<String, TombstoneEntity>,
    historyLookup: BulkCatalogHistoryLookup,
) {
    if (state == null || !entry.mergedIntoId.isNullOrBlank()) return
    if (entry.urlMatchKey == null && txCtx.dao.hasOmittedUrlIdentityIdentifiers(entry.id)) return
    val itemUrl = entry.url?.takeIf { it.isNotBlank() } ?: return
    val entryColIds = entryMemberships.map { it.collectionId }
    val feedUrls = entryColIds.mapNotNull { feedUrlsByColId[it] }
    val isManualActive =
        feedUrls.isEmpty() &&
            isManualInboxItemActive(txCtx, entry.id, state, entryColIds, wantColIds, historyLookup)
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
    val liveHlc = maxHlc(state.hlc, entry.hlc)
    if (!crdtTombstoneBeatsRecord(activeTomb.hlc, liveHlc)) {
        txCtx.deleteTombstone(TOMBSTONE_ENTITY_ITEM, activeTomb.naturalKey)
    } else {
        evictLinkedInboxEntry(txCtx, entry, state, entryMemberships, activeTomb, historyLookup)
    }
}

private suspend fun evictLinkedInboxEntry(
    txCtx: SyncTransactionContext,
    entry: EntryEntity,
    state: EntryStateEntity,
    entryMemberships: List<CollectionEntryEntity>,
    activeTomb: TombstoneEntity,
    historyLookup: BulkCatalogHistoryLookup,
) {
    val outcome =
        deleteSyncedItemPreservingHistoryBulk(
            txCtx = txCtx,
            entry = entry,
            prevState = state,
            initialMemberships = entryMemberships,
            detachWantQueues = true,
            syncHlc = activeTomb.hlc,
            deletedAtIso = activeTomb.deletedAt,
            historyLookup = historyLookup,
        )
    if (outcome.evicted) {
        txCtx.pullAppliedChanges?.recordDeletion(TOMBSTONE_ENTITY_ITEM, entry.id)
    }
    txCtx.invalidateKnownEntry(entry.id)
}

private suspend fun isManualInboxItemActive(
    txCtx: SyncTransactionContext,
    entryId: String,
    state: EntryStateEntity,
    entryColIds: List<String>,
    wantColIds: Set<String>,
    historyLookup: BulkCatalogHistoryLookup,
): Boolean =
    when (state.inboxState) {
        "unread",
        "dismissed" -> true
        "none" ->
            entryColIds.any { it in wantColIds } ||
                txCtx.dao.getEntryContentById(entryId) != null ||
                !hasCatalogHistoryInTx(txCtx, entryId, historyLookup)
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
    val originalMemberships = txCtx.pullAppliedChanges?.let { HashMap(existingMemberships) }
    val childrenByParent = loadCycleCheckEdgesForBatch(dao, incoming, redirects, knownEntryIds)
    val feedIds = txCtx.feedSourcesById().keys
    val specsById = txCtx.specsById()
    val tombstones = txCtx.tombstonesFor(TOMBSTONE_ENTITY_COLLECTION_ENTRY)
    val ctx =
        IncomingMembershipCtx(
            txCtx = txCtx,
            redirects = redirects,
            suppressedEntryIds = suppressedEntryIds,
            knownEntryIds = knownEntryIds,
            specsById = specsById,
            existingMemberships = existingMemberships,
            tombstones = tombstones,
            childrenByParent = childrenByParent,
        )
    val upserts = LinkedHashMap<Pair<String, String>, CollectionEntryEntity>()
    val linkedFeedIds = HashSet<String>()

    for (ce in incoming) {
        val resolved = resolveIncomingMembershipDto(ce, ctx) ?: continue
        resolved.clearedTombstoneKey?.let { natKey ->
            txCtx.deleteTombstone(TOMBSTONE_ENTITY_COLLECTION_ENTRY, natKey)
        }
        resolved.entity?.let { row ->
            val key = row.collectionId to row.entryId
            existingMemberships[key] = row
            childrenByParent.getOrPut(row.collectionId) { HashSet() }.add(row.entryId)
            upserts[key] = row
            if (row.collectionId in feedIds) {
                linkedFeedIds.add(row.collectionId)
            }
        }
    }
    for (chunk in upserts.values.chunked(SYNC_BIND_CHUNK_SIZE)) {
        dao.upsertCollectionEntries(chunk)
    }
    txCtx.pullAppliedChanges?.let { applied ->
        for ((key, row) in upserts) {
            if (isUserVisibleMembershipChange(originalMemberships?.get(key), row)) {
                applied.recordMembership(key.first, key.second)
            }
        }
    }
    for (chunk in linkedFeedIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        dao.clearFallbackFeedTitleForFeeds(chunk)
    }
}

private fun collectMembershipCandidateIds(
    incoming: List<SyncCollectionEntryDto>,
    redirects: MergeRedirectIndex,
): Set<String> =
    buildSet(incoming.size * 2) {
        for (ce in incoming) {
            addRawAndCanonicalCollectionRef(this, ce.collectionId, redirects)
            addRawAndRedirected(this, ce.entryId, redirects)
        }
    }

private fun canonicalizeCollectionRef(rawId: String, redirects: MergeRedirectIndex): String {
    val clean = rawId.trim()
    if (clean.isEmpty()) return ""
    return canonicalizeLegacyWantCollectionId(redirects.resolve(clean))
}

private fun addRawAndCanonicalCollectionRef(
    out: MutableSet<String>,
    rawId: String,
    redirects: MergeRedirectIndex,
) {
    val clean = rawId.trim()
    if (clean.isEmpty()) return
    out.add(clean)
    val resolved = canonicalizeCollectionRef(clean, redirects)
    if (resolved.isNotEmpty()) out.add(resolved)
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
    for (chunk in entryIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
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
        resolveKnownCollectionId(ce.collectionId, redirects, knownEntryIds)?.let(parentIds::add)
    }
    val childrenByParent = HashMap<String, MutableSet<String>>()
    for (chunk in parentIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (mem in dao.getMembershipsByEntryIds(chunk)) {
            childrenByParent.getOrPut(mem.collectionId) { HashSet() }.add(mem.entryId)
        }
    }
    return childrenByParent
}

private data class IncomingMembershipCtx(
    val txCtx: SyncTransactionContext,
    val redirects: MergeRedirectIndex,
    val suppressedEntryIds: Set<String>,
    val knownEntryIds: Set<String>,
    val specsById: Map<String, CollectionSpecEntity>,
    val existingMemberships: Map<Pair<String, String>, CollectionEntryEntity>,
    val tombstones: Map<String, TombstoneEntity>,
    val childrenByParent: Map<String, Set<String>>,
)

private data class ResolvedIncomingMembership(
    val entity: CollectionEntryEntity?,
    val clearedTombstoneKey: String?,
)

private fun resolveKnownCollectionId(
    rawId: String,
    redirects: MergeRedirectIndex,
    knownEntryIds: Set<String>,
): String? {
    val clean = rawId.trim()
    if (clean.isEmpty()) return null
    val resolved = canonicalizeCollectionRef(clean, redirects)
    return when {
        resolved.isNotEmpty() && resolved in knownEntryIds -> resolved
        clean in knownEntryIds -> clean
        else -> null
    }
}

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
): ResolvedIncomingMembership? {
    val rawColId = ce.collectionId.trim()
    val rawEntryId = ce.entryId.trim()
    val colId = resolveKnownCollectionId(rawColId, ctx.redirects, ctx.knownEntryIds) ?: return null
    val entryId = resolveKnownEntryId(rawEntryId, ctx.redirects, ctx.knownEntryIds) ?: return null
    if (isInvalidOrSuppressedEdge(rawColId, rawEntryId, colId, entryId, ctx.suppressedEntryIds)) {
        return null
    }
    if (ctx.specsById[colId]?.isDynamic == true) return null
    if (wouldIntroduceCycleInGraph(ctx.childrenByParent, colId, entryId)) return null

    val safeAddedAt = hlcClampIncomingTimestampIso(ce.addedAt, ctx.txCtx.nowMs) ?: ctx.txCtx.nowIso
    val memHlc = ctx.txCtx.resolveHlc(ce.hlc, safeAddedAt)
    val natKey = collectionEntryNaturalKey(colId, entryId)
    val tomb = ctx.tombstones[natKey]
    if (tomb != null && crdtTombstoneBeatsRecord(tomb.hlc, memHlc)) return null

    val entity =
        mergeCollectionEntryEntity(
            colId = colId,
            entryId = entryId,
            existing = ctx.existingMemberships[colId to entryId],
            incomingPosition = ce.position,
            safeAddedAt = safeAddedAt,
            memHlc = memHlc,
            nowMs = ctx.txCtx.nowMs,
        )
    return ResolvedIncomingMembership(entity = entity, clearedTombstoneKey = tomb?.let { natKey })
}

private fun mergeCollectionEntryEntity(
    colId: String,
    entryId: String,
    existing: CollectionEntryEntity?,
    incomingPosition: Double?,
    safeAddedAt: String,
    memHlc: String,
    nowMs: Long,
): CollectionEntryEntity? {
    val outcome =
        crdtResolveMergedCollectionEntry(
            existing =
                existing?.let {
                    FfiCollectionEntryMergeSnapshot(
                        position = it.position,
                        addedAt = it.addedAt,
                        hlc = it.hlc,
                    )
                },
            incoming =
                FfiCollectionEntryMergeSnapshot(
                    position = incomingPosition,
                    addedAt = safeAddedAt,
                    hlc = memHlc,
                ),
            nowMs = nowMs,
        )
    if (existing != null && !outcome.changed) return null
    val isLocalDirty =
        existing != null && compareHlc(memHlc, existing.hlc) <= 0 && existing.isLocalDirty
    val next =
        CollectionEntryEntity(
            collectionId = colId,
            entryId = entryId,
            position = outcome.state.position,
            addedAt = outcome.state.addedAt,
            hlc = outcome.state.hlc,
            isLocalDirty = isLocalDirty,
        )
    return next.takeIf { it != existing }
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
    for (chunk in candidateLogIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (row in dao.getConsumptionLogsByIds(chunk)) {
            existingById[row.id] = row
        }
    }
    val existingConsumedByEntry = HashMap<String, MutableList<ConsumptionLogEntity>>()
    for (chunk in candidateEntryIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (row in dao.getConsumedLogsForEntries(chunk)) {
            existingById.putIfAbsent(row.id, row)
            existingConsumedByEntry.getOrPut(row.entryId) { ArrayList() }.add(row)
        }
    }
    return LoadedSyncExistingLogs(existingById, existingConsumedByEntry)
}

private data class PreparedIncomingLog(
    val log: SyncConsumptionLogDto,
    val entryId: String,
    val status: ConsumptionStatus,
    val resolved: ResolvedConsumptionLogId,
)

private data class PreparedLogBatch(
    val resolvedIncoming: List<PreparedIncomingLog>,
    val candidateLogIds: Set<String>,
    val candidateEntryIds: Set<String>,
)

private suspend fun prepareIncomingLogBatch(
    txCtx: SyncTransactionContext,
    incoming: List<SyncConsumptionLogDto>,
    redirects: MergeRedirectIndex,
): PreparedLogBatch {
    val logEntryCandidates =
        buildSet(incoming.size) {
            for (log in incoming) {
                addRawAndRedirected(this, log.entryId, redirects)
            }
        }
    val knownEntryIds = txCtx.resolveKnownEntryIds(logEntryCandidates)
    val resolvedIncoming = ArrayList<PreparedIncomingLog>(incoming.size)
    val candidateLogIds = HashSet<String>(incoming.size * 2)
    val candidateEntryIds = HashSet<String>(incoming.size)
    for (log in incoming) {
        val entryId = resolveKnownEntryId(log.entryId, redirects, knownEntryIds) ?: continue
        candidateEntryIds.add(entryId)
        val status = ConsumptionStatus.fromWireValue(log.status)
        val resolved = resolveIncomingLogIdDetails(log, entryId, status)
        resolvedIncoming.add(PreparedIncomingLog(log, entryId, status, resolved))
        candidateLogIds.add(resolved.logId)
        candidateLogIds.add(resolved.autoLogId)
        val rawLogId = log.id.trim()
        if (rawLogId.isNotEmpty() && rawLogId != resolved.logId) {
            candidateLogIds.add(rawLogId)
        }
    }
    return PreparedLogBatch(resolvedIncoming, candidateLogIds, candidateEntryIds)
}

private suspend fun mergeConsumptionLogsInDao(
    txCtx: SyncTransactionContext,
    incoming: List<SyncConsumptionLogDto>,
    redirects: MergeRedirectIndex,
) {
    if (incoming.isEmpty()) return
    val batch = prepareIncomingLogBatch(txCtx, incoming, redirects)
    if (batch.resolvedIncoming.isEmpty()) return

    val dao = txCtx.dao
    val loaded = loadExistingLogsForSyncBatch(dao, batch.candidateLogIds, batch.candidateEntryIds)
    val acc =
        IncomingLogsAcc(
            txCtx = txCtx,
            existingById = loaded.existingById,
            existingConsumedByEntry = loaded.existingConsumedByEntry,
            tombstonesById = txCtx.tombstonesFor(TOMBSTONE_ENTITY_CONSUMPTION_LOG),
        )
    for (prepared in batch.resolvedIncoming) {
        acc.accept(prepared)
    }
    val plan = acc.toPlan()
    plan.clearedTombstoneIds.forEach {
        txCtx.deleteTombstone(TOMBSTONE_ENTITY_CONSUMPTION_LOG, it)
    }
    for (chunk in plan.replacedAutoLogIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        dao.deleteConsumptionLogsByIds(chunk)
    }
    val logsToInsert = ArrayList<ConsumptionLogEntity>()
    val logsToUpsert = ArrayList<ConsumptionLogEntity>()
    for (row in plan.toInsert) {
        val prev = loaded.existingById[row.id]
        if (prev == null) {
            logsToInsert.add(row)
        } else if (prev != row) {
            logsToUpsert.add(row)
        }
    }
    for (chunk in logsToInsert.chunked(SYNC_BIND_CHUNK_SIZE)) {
        dao.insertConsumptionLogsIgnoreBatch(chunk)
    }
    for (chunk in logsToUpsert.chunked(SYNC_BIND_CHUNK_SIZE)) {
        dao.upsertConsumptionLogs(chunk)
    }
    recordAppliedConsumptionLogs(
        txCtx.pullAppliedChanges,
        logsToInsert,
        logsToUpsert,
        loaded.existingById,
    )
    if (plan.maxConsumedHlcByEntry.isNotEmpty()) {
        prunePromotedWantMemberships(txCtx, plan.maxConsumedHlcByEntry)
    }
}

private fun recordAppliedConsumptionLogs(
    applied: SyncPullAppliedChanges?,
    logsToInsert: List<ConsumptionLogEntity>,
    logsToUpsert: List<ConsumptionLogEntity>,
    existingById: Map<String, ConsumptionLogEntity>,
) {
    if (applied == null) return
    for (row in logsToInsert) {
        applied.recordLog(row.id)
    }
    for (row in logsToUpsert) {
        if (isUserVisibleConsumptionLogChange(existingById[row.id], row)) {
            applied.recordLog(row.id)
        }
    }
}

internal fun resolveIncomingLogIdDetails(
    log: SyncConsumptionLogDto,
    entryId: String,
    status: ConsumptionStatus,
): ResolvedConsumptionLogId {
    val tsMillis = parseIsoInstant(log.ts)?.toSafeEpochMilli() ?: 0L
    return crdtResolveIncomingConsumptionLogId(
        rawLogId = log.id,
        rawEntryId = log.entryId,
        resolvedEntryId = entryId,
        tsMs = tsMillis,
        status = status.wireValue,
    )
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

private class IncomingLogsAcc(
    private val txCtx: SyncTransactionContext,
    private val existingById: Map<String, ConsumptionLogEntity>,
    private val existingConsumedByEntry: Map<String, List<ConsumptionLogEntity>>,
    private val tombstonesById: Map<String, TombstoneEntity>,
) {
    private val liveById = HashMap(existingById)
    private val insertedConsumedEntries = HashSet<String>()
    private val toInsertById = LinkedHashMap<String, ConsumptionLogEntity>()
    private val maxConsumedHlcByEntry = HashMap<String, String>()
    private val replacedAutoIds = HashSet<String>()
    private val clearedTombstoneIds = HashSet<String>()

    fun accept(prepared: PreparedIncomingLog) {
        val log = prepared.log
        val entryId = prepared.entryId
        val status = prepared.status
        val resolved = prepared.resolved
        val id = resolved.logId
        val logHlc = txCtx.resolveHlc(log.hlc, log.createdAt ?: log.ts)
        if (!checkAndClearLogTombstones(resolved.tombstoneKeys, logHlc)) return

        val staleDupAutoId =
            log.id.trim().takeIf { resolved.isAutoLog && it.isNotEmpty() && it != id }
        val existing = liveById[id]
        if (!shouldApplyIncomingLog(entryId, existing, resolved, staleDupAutoId, logHlc)) return

        if (staleDupAutoId != null && staleDupAutoId in existingById) {
            replacedAutoIds.add(staleDupAutoId)
        }
        val isConsumed = status == ConsumptionStatus.CONSUMED
        if (isConsumed && !resolved.isAutoLog && id != resolved.autoLogId) {
            markReplacedAutoLogIfNeeded(entryId, resolved.autoLogId)
        }
        val row = buildMergedLogEntity(log, id, entryId, status, existing, logHlc)
        liveById[id] = row
        toInsertById[id] = row
        if (isConsumed) {
            insertedConsumedEntries.add(entryId)
            recordConsumedHlc(entryId, logHlc)
        }
    }

    private fun shouldApplyIncomingLog(
        entryId: String,
        existing: ConsumptionLogEntity?,
        resolved: ResolvedConsumptionLogId,
        staleDupAutoId: String?,
        logHlc: String,
    ): Boolean =
        when {
            existing != null -> {
                val wins = shouldIncomingWinHlc(logHlc, existing.hlc, existing.isLocalDirty)
                if (!wins && staleDupAutoId != null && staleDupAutoId in existingById) {
                    replacedAutoIds.add(staleDupAutoId)
                }
                wins
            }
            resolved.isAutoLog && hasOtherConsumedLog(entryId, staleDupAutoId) -> {
                if (staleDupAutoId != null && staleDupAutoId in existingById) {
                    replacedAutoIds.add(staleDupAutoId)
                }
                recordConsumedHlc(entryId, logHlc)
                false
            }
            else -> {
                true
            }
        }

    private fun hasOtherConsumedLog(entryId: String, excludeLogId: String?): Boolean =
        entryId in insertedConsumedEntries ||
            existingConsumedByEntry[entryId].orEmpty().any { it.id != excludeLogId }

    private fun buildMergedLogEntity(
        log: SyncConsumptionLogDto,
        id: String,
        entryId: String,
        status: ConsumptionStatus,
        existing: ConsumptionLogEntity?,
        logHlc: String,
    ): ConsumptionLogEntity {
        val clampedTs = hlcClampIncomingUpperTimestampIso(log.ts, txCtx.nowMs).orEmpty()
        val normalizedTs = normalizeSyncLogTimestamp(clampedTs, existing?.ts, txCtx.nowIso)
        val clampedCreatedAt =
            hlcClampIncomingTimestampIso(log.createdAt, txCtx.nowMs)
                ?: existing?.createdAt
                ?: txCtx.nowIso
        return ConsumptionLogEntity(
            id = id,
            entryId = entryId,
            ts = normalizedTs,
            status = status.wireValue,
            notes = log.notes?.trim()?.takeIf { it.isNotEmpty() },
            createdAt = clampedCreatedAt,
            hlc = maxHlc(logHlc, existing?.hlc),
            isLocalDirty = false,
        )
    }

    private fun checkAndClearLogTombstones(tombstoneKeys: List<String>, logHlc: String): Boolean {
        val staleKeys = ArrayList<String>(tombstoneKeys.size)
        for (key in tombstoneKeys) {
            val tomb = tombstonesById[key] ?: continue
            if (crdtTombstoneBeatsRecord(tomb.hlc, logHlc)) return false
            staleKeys.add(key)
        }
        clearedTombstoneIds.addAll(staleKeys)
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
            toInsert = toInsertById.values.toList(),
            maxConsumedHlcByEntry = maxConsumedHlcByEntry,
            replacedAutoLogIds = replacedAutoIds,
            clearedTombstoneIds = clearedTombstoneIds,
        )
}

internal suspend fun prunePromotedWantMemberships(
    txCtx: SyncTransactionContext,
    maxConsumedHlcByEntry: Map<String, String>,
) {
    val expandedHlcByEntry = expandConsumedHlcAcrossLinkedSiblings(txCtx.dao, maxConsumedHlcByEntry)
    val wantIds = buildWantAndQueueCollectionIds(txCtx.specsById().values)
    val toRemove = ArrayList<Pair<String, String>>()
    for (chunk in expandedHlcByEntry.keys.chunked(SYNC_BIND_CHUNK_SIZE)) {
        txCtx.dao
            .getMembershipsByEntryIds(chunk)
            .filter { shouldPruneMembershipForConsumption(it, wantIds, expandedHlcByEntry) }
            .mapTo(toRemove) { it.collectionId to it.entryId }
    }
    for ((colId, entryId) in toRemove) {
        txCtx.dao.deleteCollectionEntry(colId, entryId)
    }
}

private suspend fun expandConsumedHlcAcrossLinkedSiblings(
    dao: RocheDao,
    maxConsumedHlcByEntry: Map<String, String>,
): Map<String, String> {
    val expanded = HashMap(maxConsumedHlcByEntry)
    for ((entryId, hlc) in maxConsumedHlcByEntry) {
        for (sibId in dao.getLiveLinkedComponentSiblingIds(entryId)) {
            expanded[sibId] = maxHlc(expanded[sibId], hlc)
        }
        for (satId in dao.listSatisfiedRebroadcastIds(entryId)) {
            expanded[satId] = maxHlc(expanded[satId], hlc)
        }
    }
    return expanded
}

private fun buildWantAndQueueCollectionIds(specs: Collection<CollectionSpecEntity>): Set<String> =
    buildSet {
        add(WANT_TO_READ_COLLECTION_ID)
        add(UP_NEXT_COLLECTION_ID)
        specs
            .filter { CollectionRole.fromWireValue(it.role) == CollectionRole.WANT }
            .mapTo(this) { it.collectionId }
    }

private fun shouldPruneMembershipForConsumption(
    mem: CollectionEntryEntity,
    wantIds: Set<String>,
    maxConsumedHlcByEntry: Map<String, String>,
): Boolean {
    val consumedHlc = maxConsumedHlcByEntry[mem.entryId]
    return mem.collectionId in wantIds &&
        consumedHlc != null &&
        compareHlc(mem.hlc, consumedHlc) <= 0
}

private suspend fun mergeIncomingComparisonsInDao(
    txCtx: SyncTransactionContext,
    incoming: List<SyncComparisonDto>,
    redirects: MergeRedirectIndex,
) {
    if (incoming.isEmpty()) return
    val scopeCandidates = buildSet {
        for (comp in incoming) {
            comp.scopeCollectionId?.let { addRawAndCanonicalCollectionRef(this, it, redirects) }
        }
    }
    val knownScopeIds = txCtx.resolveKnownEntryIds(scopeCandidates)
    val canonicalOrderings =
        crdtCanonicalizeComparisonOrderingsBatch(
            orderings = incoming.map { it.ordering },
            redirects = redirects.redirects,
        )
    val toInsert = ArrayList<ComparisonEntity>(incoming.size)
    for (idx in incoming.indices) {
        resolveIncomingComparisonDto(
                txCtx = txCtx,
                knownScopeIds = knownScopeIds,
                comp = incoming[idx],
                canonicalOrdering = canonicalOrderings[idx],
                redirects = redirects,
            )
            ?.let(toInsert::add)
    }
    val existingComparisonIds =
        txCtx.pullAppliedChanges?.let { loadExistingComparisonIds(txCtx.dao, toInsert) }.orEmpty()
    for (chunk in toInsert.chunked(SYNC_BIND_CHUNK_SIZE)) {
        txCtx.dao.insertComparisonsIgnore(chunk)
    }
    if (toInsert.isNotEmpty()) {
        recordAppliedComparisons(txCtx.pullAppliedChanges, toInsert, existingComparisonIds)
        txCtx.invalidateComparisonOrderingRefIndex()
    }
}

private fun recordAppliedComparisons(
    applied: SyncPullAppliedChanges?,
    candidates: List<ComparisonEntity>,
    existingIds: Set<String>,
) {
    if (applied == null) return
    for (comp in candidates) {
        if (comp.id !in existingIds) {
            applied.recordComparison(comp.id)
        }
    }
}

private suspend fun loadExistingComparisonIds(
    dao: RocheDao,
    candidates: List<ComparisonEntity>,
): Set<String> {
    if (candidates.isEmpty()) return emptySet()
    val existing = HashSet<String>(candidates.size)
    for (chunk in candidates.map { it.id }.distinct().chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (row in dao.getComparisonsByIds(chunk)) {
            existing.add(row.id)
        }
    }
    return existing
}

private suspend fun resolveIncomingComparisonDto(
    txCtx: SyncTransactionContext,
    knownScopeIds: Set<String>,
    comp: SyncComparisonDto,
    canonicalOrdering: List<List<String>>,
    redirects: MergeRedirectIndex,
): ComparisonEntity? {
    if (EpRankingEngine.validateOrdering(canonicalOrdering).isFailure) return null
    val rawScope = comp.scopeCollectionId?.trim()?.takeIf { it.isNotEmpty() }
    val scope = rawScope?.let { raw ->
        resolveKnownCollectionId(raw, redirects, knownScopeIds) ?: return null
    }
    val (id, idsToCheck) =
        resolveComparisonIdAndTombstoneKeys(comp, rawScope, scope, canonicalOrdering)
    val compHlc = txCtx.resolveHlc(comp.hlc, comp.createdAt ?: comp.ts)
    if (txCtx.isSuppressedByAnyTombstone(TOMBSTONE_ENTITY_COMPARISON, idsToCheck, compHlc)) {
        return null
    }
    return ComparisonEntity(
        id = id,
        ts = hlcClampIncomingUpperTimestampIso(comp.ts, txCtx.nowMs) ?: txCtx.nowIso,
        scopeCollectionId = scope,
        orderingJson = canonicalOrderingJson(canonicalOrdering),
        createdAt = hlcClampIncomingTimestampIso(comp.createdAt, txCtx.nowMs) ?: txCtx.nowIso,
        hlc = compHlc,
        isLocalDirty = false,
    )
}

private fun resolveComparisonIdAndTombstoneKeys(
    comp: SyncComparisonDto,
    rawScope: String?,
    scope: String?,
    canonicalOrdering: List<List<String>>,
): Pair<String, List<String>> {
    val tsMillis = parseIsoInstant(comp.ts)?.toSafeEpochMilli() ?: 0L
    val wasRewritten = canonicalOrdering != comp.ordering || scope != rawScope
    val rawId = comp.id.trim()
    val id =
        rawId.takeIf { it.isNotEmpty() && !wasRewritten }
            ?: deterministicComparisonId(scope, tsMillis, canonicalOrdering)
    val keys =
        if (wasRewritten && rawId.isNotEmpty() && rawId != id) listOf(id, rawId) else listOf(id)
    return id to keys
}

private suspend fun mergeIncomingGeneratorsInDao(
    txCtx: SyncTransactionContext,
    catalogStore: CatalogSyncPort?,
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
            remoteByColId = indexEligibleRemoteGenerators(txCtx, incoming, specsById, redirects),
        )
    val candidateIds =
        (localByColId.keys + remoteByColId.keys).distinct().filter { it != STARRED_COLLECTION_ID }
    val changedGenerators = ArrayList<CollectionGeneratorEntity>()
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
            changedGenerators.add(merged)
        }
    }
    for (chunk in changedGenerators.chunked(SYNC_BIND_CHUNK_SIZE)) {
        txCtx.dao.upsertCollectionGenerators(chunk)
    }
    txCtx.pullAppliedChanges?.let { applied ->
        for (gen in changedGenerators) {
            if (isUserVisibleGeneratorChange(localByColId[gen.collectionId], gen)) {
                applied.recordGenerator(gen.collectionId)
            }
        }
    }
}

private suspend fun filterTombstonedGenerators(
    txCtx: SyncTransactionContext,
    remoteByColId: Map<String, FfiGeneratorMergeSnapshot>,
): Map<String, FfiGeneratorMergeSnapshot> {
    if (remoteByColId.isEmpty()) return remoteByColId
    val filtered = LinkedHashMap<String, FfiGeneratorMergeSnapshot>(remoteByColId.size)
    for ((colId, remote) in remoteByColId) {
        if (
            !txCtx.isSuppressedByTombstone(TOMBSTONE_ENTITY_COLLECTION_GENERATOR, colId, remote.hlc)
        ) {
            filtered[colId] = remote
        }
    }
    return filtered
}

private fun indexEligibleRemoteGenerators(
    txCtx: SyncTransactionContext,
    incoming: List<SyncCollectionGeneratorDto>,
    specsById: Map<String, CollectionSpecEntity>,
    redirects: MergeRedirectIndex,
): Map<String, FfiGeneratorMergeSnapshot> {
    val remoteByColId = LinkedHashMap<String, FfiGeneratorMergeSnapshot>()
    for (remote in incoming) {
        val resolvedColId =
            resolveEligibleGeneratorCollectionId(remote, specsById, redirects) ?: continue
        val incomingSnap =
            FfiGeneratorMergeSnapshot(
                enabled = remote.enabled,
                currentEntryId =
                    remote.currentEntryId
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { redirects.resolve(it) },
                drawnAt = remote.drawnAt,
                updatedAt = remote.updatedAt.ifBlank { txCtx.nowIso },
                hlc = txCtx.resolveHlc(remote.hlc, remote.updatedAt),
            )
        val merged =
            crdtResolveWinningGeneratorState(
                existing = remoteByColId[resolvedColId],
                incoming = incomingSnap,
                nowMs = txCtx.nowMs,
            )
        remoteByColId[resolvedColId] = merged.state
    }
    return remoteByColId
}

private fun resolveEligibleGeneratorCollectionId(
    remote: SyncCollectionGeneratorDto,
    specsById: Map<String, CollectionSpecEntity>,
    redirects: MergeRedirectIndex,
): String? {
    val rawColId = remote.collectionId.trim()
    if (rawColId.isEmpty()) return null
    val resolvedColId = canonicalizeCollectionRef(rawColId, redirects)
    val spec = specsById[resolvedColId]
    return resolvedColId.takeIf { spec != null && isGeneratorEligible(spec) }
}

private suspend fun reconcileSingleGeneratorInDao(
    txCtx: SyncTransactionContext,
    catalogStore: CatalogSyncPort?,
    colId: String,
    localGen: CollectionGeneratorEntity?,
    remoteGen: FfiGeneratorMergeSnapshot?,
    redirects: MergeRedirectIndex,
    allowLocalAutoAdvance: Boolean,
): CollectionGeneratorEntity {
    var base = selectBaseGeneratorEntity(txCtx, colId, localGen, remoteGen)
    val activeId = base.currentEntryId?.takeIf { it.isNotBlank() }?.let { redirects.resolve(it) }
    if (activeId != base.currentEntryId) {
        base = base.copy(currentEntryId = activeId)
    }
    if (!allowLocalAutoAdvance) return base
    if (!activeId.isNullOrBlank() && isDrawConfirmedIneligible(txCtx, colId, activeId, base.hlc)) {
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
    if (base.enabled && base.currentEntryId.isNullOrBlank()) {
        base = advanceOrClearEmptyGeneratorDraw(txCtx, catalogStore, colId, base)
    }
    return base
}

private suspend fun advanceOrClearEmptyGeneratorDraw(
    txCtx: SyncTransactionContext,
    catalogStore: CatalogSyncPort?,
    colId: String,
    base: CollectionGeneratorEntity,
): CollectionGeneratorEntity {
    if (catalogStore == null) return base
    val drawn = catalogStore.drawRandomRemainingId(colId)
    return when {
        drawn != null ->
            base.copy(
                currentEntryId = drawn,
                drawnAt = txCtx.nowIso,
                updatedAt = txCtx.nowIso,
                hlc = txCtx.nextLocalHlc(),
                isLocalDirty = true,
            )
        !base.drawnAt.isNullOrBlank() ->
            base.copy(
                currentEntryId = null,
                drawnAt = null,
                updatedAt = txCtx.nowIso,
                hlc = txCtx.nextLocalHlc(),
                isLocalDirty = true,
            )
        else -> base
    }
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
    if (entry == null && entryTomb != null && crdtTombstoneBeatsRecord(entryTomb.hlc, baseHlc)) {
        return true
    }
    val membershipKey = collectionEntryNaturalKey(colId, entryId)
    val memTomb = txCtx.tombstonesFor(TOMBSTONE_ENTITY_COLLECTION_ENTRY)[membershipKey]
    val inPool = dao.getCollectionEntry(colId, entryId) != null
    return !inPool && memTomb != null && crdtTombstoneBeatsRecord(memTomb.hlc, baseHlc)
}

private fun CollectionGeneratorEntity.toFfiGeneratorSnapshot(): FfiGeneratorMergeSnapshot =
    FfiGeneratorMergeSnapshot(
        enabled = enabled,
        currentEntryId = currentEntryId,
        drawnAt = drawnAt,
        updatedAt = updatedAt,
        hlc = hlc,
    )

private fun selectBaseGeneratorEntity(
    txCtx: SyncTransactionContext,
    collectionId: String,
    localGen: CollectionGeneratorEntity?,
    remoteGen: FfiGeneratorMergeSnapshot?,
): CollectionGeneratorEntity {
    val selected =
        if (remoteGen != null) {
            val outcome =
                crdtResolveWinningGeneratorState(
                    existing = localGen?.toFfiGeneratorSnapshot(),
                    incoming = remoteGen,
                    nowMs = txCtx.nowMs,
                )
            val merged = outcome.state
            when {
                localGen == null || outcome.incomingWon ->
                    CollectionGeneratorEntity(
                        collectionId = collectionId,
                        enabled = merged.enabled,
                        currentEntryId = merged.currentEntryId,
                        drawnAt = merged.drawnAt,
                        updatedAt = merged.updatedAt,
                        hlc = merged.hlc,
                        isLocalDirty =
                            localGen != null &&
                                (merged.enabled != remoteGen.enabled ||
                                    merged.currentEntryId != remoteGen.currentEntryId),
                    )
                outcome.localWonConflict -> localGen.copy(isLocalDirty = true)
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
    migrateFoldedConsumptionLogsInDao(dao = dao, dupId = dupId, canonId = canonId, nowIso = nowIso)
    repointMergedMembershipsInDao(dao, dupId, canonId, nowIso, collectionEntryTombstones)
    repointMergedComparisonsInDao(dao, dupId, canonId)
    dao.rewriteLinksForMergedEntry(dupId = dupId, canonId = canonId, nowIso = nowIso)
    dao.rewriteRebroadcastForMergedEntry(dupId = dupId, canonId = canonId, nowIso = nowIso)
    migrateFoldedGeneratorsInDao(
        dao = dao,
        dupId = dupId,
        canonId = canonId,
        nowIso = nowIso,
        generators = batch.generatorsByColId(),
    )
}

private suspend fun migrateFoldedConsumptionLogsInDao(
    dao: RocheDao,
    dupId: String,
    canonId: String,
    nowIso: String,
) {
    val dupAutoId = deterministicAutoLogId(dupId)
    val canonAutoId = deterministicAutoLogId(canonId)
    val dupAutoRow = dao.getConsumptionLogById(dupAutoId)
    if (dupAutoRow != null) {
        val canonAutoRow = dao.getConsumptionLogById(canonAutoId)
        val mergedAuto =
            if (canonAutoRow != null) {
                canonAutoRow.copy(
                    entryId = canonId,
                    notes = canonAutoRow.notes?.takeIf { it.isNotBlank() } ?: dupAutoRow.notes,
                    hlc = maxHlc(canonAutoRow.hlc, dupAutoRow.hlc),
                    isLocalDirty = canonAutoRow.isLocalDirty || dupAutoRow.isLocalDirty,
                )
            } else {
                dupAutoRow.copy(
                    id = canonAutoId,
                    entryId = canonId,
                    createdAt = dupAutoRow.createdAt.ifBlank { nowIso },
                )
            }
        dao.upsertConsumptionLog(mergedAuto)
        dao.deleteConsumptionLogById(dupAutoId)
    }
    dao.repointConsumptionLogsToEntry(dupId, canonId)
}

private suspend fun repointGeneratorCurrentEntriesInDao(
    dao: RocheDao,
    dupId: String,
    canonId: String,
    nowIso: String,
    generators: MutableMap<String, CollectionGeneratorEntity>,
) {
    val updatedGenerators = ArrayList<CollectionGeneratorEntity>()
    for (gen in generators.values) {
        if (gen.collectionId != dupId && gen.currentEntryId == dupId) {
            updatedGenerators.add(gen.copy(currentEntryId = canonId, updatedAt = nowIso))
        }
    }
    for (chunk in updatedGenerators.chunked(SYNC_BIND_CHUNK_SIZE)) {
        dao.upsertCollectionGenerators(chunk)
    }
    for (updated in updatedGenerators) {
        generators[updated.collectionId] = updated
    }
}

private suspend fun migrateFoldedGeneratorsInDao(
    dao: RocheDao,
    dupId: String,
    canonId: String,
    nowIso: String,
    generators: MutableMap<String, CollectionGeneratorEntity>,
) {
    repointGeneratorCurrentEntriesInDao(dao, dupId, canonId, nowIso, generators)
    val dupGen = generators.remove(dupId) ?: return
    dao.deleteCollectionGenerator(dupId)
    val canonSpec = dao.getCollectionSpecById(canonId)
    if (canonId == STARRED_COLLECTION_ID || canonSpec != null && !isGeneratorEligible(canonSpec)) {
        return
    }
    val dupCurrent = dupGen.currentEntryId?.let { if (it == dupId) canonId else it }
    val canonGen = generators[canonId]
    val nowMs = parseIsoInstant(nowIso)?.toSafeEpochMilli() ?: System.currentTimeMillis()
    val outcome =
        crdtResolveWinningGeneratorState(
            existing = canonGen?.toFfiGeneratorSnapshot(),
            incoming =
                FfiGeneratorMergeSnapshot(
                    enabled = dupGen.enabled,
                    currentEntryId = dupCurrent,
                    drawnAt = dupGen.drawnAt,
                    updatedAt = dupGen.updatedAt.ifBlank { nowIso },
                    hlc = dupGen.hlc,
                ),
            nowMs = nowMs,
        )
    if (canonGen == null || outcome.incomingWon) {
        val merged =
            CollectionGeneratorEntity(
                collectionId = canonId,
                enabled = outcome.state.enabled,
                currentEntryId = outcome.state.currentEntryId,
                drawnAt = outcome.state.drawnAt,
                updatedAt = outcome.state.updatedAt,
                hlc = outcome.state.hlc,
                isLocalDirty = canonGen?.isLocalDirty == true || dupGen.isLocalDirty,
            )
        dao.upsertCollectionGenerator(merged)
        generators[canonId] = merged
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
    val nextUrl = firstNonBlank(canon.url, dup.url)
    val updated =
        canon.copy(
            creatorsJson = pickNonEmptyJson(canon.creatorsJson, dup.creatorsJson, "[]"),
            url = nextUrl,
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
            urlMatchKey =
                if (nextUrl == canon.url) {
                    canon.urlMatchKey
                } else {
                    nextUrl?.let(::canonicalizeUrlMatchKey)
                },
        )
    if (updated != canon) {
        upsertEntryDirect(
            dao = dao,
            entity = updated,
            existing = canon,
            preserveNullUrlMatchKey = nextUrl == canon.url && canon.urlMatchKey == null,
        )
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
                videoUrl = canonContent.videoUrl?.takeIf { it.isNotBlank() } ?: dupContent.videoUrl,
                duration = canonContent.duration?.takeIf { it.isNotBlank() } ?: dupContent.duration,
                thumbnailMediaId =
                    canonContent.thumbnailMediaId?.takeIf { it.isNotBlank() }
                        ?: dupContent.thumbnailMediaId,
                fallbackFeedTitle =
                    canonContent.fallbackFeedTitle?.takeIf { it.isNotBlank() }
                        ?: dupContent.fallbackFeedTitle,
            )
        }
    upsertEntryContentDirect(dao, merged, canonContent)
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
    val folded =
        crdtMergeEntryStateForDuplicateFold(
            canonical = canonState?.toFfiEntryStateSnapshot(),
            duplicate = dupState.toFfiEntryStateSnapshot(),
        )
    val merged =
        EntryStateEntity(
            entryId = canonId,
            inboxState = folded.inboxState,
            readAt = folded.readAt,
            progress = normalizeProgressZero(folded.progress),
            interactionUpdatedAt = folded.interactionUpdatedAt,
            updatedAt = nowIso,
            isCachedOffline = canonState?.isCachedOffline == true || dupState.isCachedOffline,
            hlc = folded.hlc,
            isLocalDirty = canonState?.isLocalDirty == true || dupState.isLocalDirty,
            sortTs = canonState?.sortTs.orEmpty(),
        )
    upsertEntryStateDirect(dao, merged, canonState)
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
    val canonArchivedOrFinished =
        dupMemberships.any {
            it.collectionId == UP_NEXT_COLLECTION_ID && it.entryId == dupId
        } && dao.isArchivedOrFinishedInTx(canonId)
    val migrated = ArrayList<CollectionEntryEntity>(dupMemberships.size)
    val clearedTombstoneKeys = ArrayList<String>()
    for (mem in dupMemberships) {
        val skipUpNext =
            canonArchivedOrFinished &&
                mem.collectionId == UP_NEXT_COLLECTION_ID &&
                mem.entryId == dupId
        if (!skipUpNext) {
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
    }
    dao.deleteMergedDupMemberships(dupId)
    if (clearedTombstoneKeys.isNotEmpty()) {
        for (chunk in clearedTombstoneKeys.distinct().chunked(SYNC_BIND_CHUNK_SIZE)) {
            dao.deleteTombstonesByTypeAndKeys(TOMBSTONE_ENTITY_COLLECTION_ENTRY, chunk)
        }
        clearedTombstoneKeys.forEach(collectionEntryTombstones::remove)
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
    if (tomb != null && crdtTombstoneBeatsRecord(tomb.hlc, mem.hlc)) return
    if (tomb != null) {
        clearedTombstoneKeys.add(natKey)
    }
    val key = targetColId to targetEntryId
    val next =
        resolveMigratedMembershipRow(
            mem,
            existingTargetByKey[key],
            targetColId,
            targetEntryId,
            nowIso,
        )
    if (next != null) {
        existingTargetByKey[key] = next
        migrated.add(next)
    }
}

private fun resolveMigratedMembershipRow(
    mem: CollectionEntryEntity,
    existingTarget: CollectionEntryEntity?,
    targetColId: String,
    targetEntryId: String,
    nowIso: String,
): CollectionEntryEntity? {
    val dupPos = sanitizeMembershipPosition(mem.position)
    return when {
        existingTarget == null ->
            mem.copy(
                collectionId = targetColId,
                entryId = targetEntryId,
                position = dupPos,
                addedAt = mem.addedAt.ifBlank { nowIso },
            )
        compareHlc(mem.hlc, existingTarget.hlc) > 0 ->
            existingTarget.copy(
                position = dupPos ?: existingTarget.position,
                addedAt = mem.addedAt.ifBlank { existingTarget.addedAt },
                hlc = mem.hlc,
                isLocalDirty = existingTarget.isLocalDirty || mem.isLocalDirty,
            )
        existingTarget.position == null && dupPos != null ->
            existingTarget.copy(
                position = dupPos,
                isLocalDirty = existingTarget.isLocalDirty || mem.isLocalDirty,
            )
        else -> null
    }
}

private fun sanitizeMembershipPosition(pos: Double?): Double? =
    pos?.takeIf { it.isFinite() }?.let { if (it == 0.0) 0.0 else it }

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
): List<List<String>> = crdtRewriteOrderingAfterMerge(ordering, dupId, canonId)
