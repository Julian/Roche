package com.grayvines.roche.data.sync

import com.grayvines.roche.core.maxHlc
import com.grayvines.roche.data.local.EntryLinkEntity
import com.grayvines.roche.data.local.FeedLinkEntity
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.toFfiMergeSnapshot
import com.grayvines.roche.data.remote.SyncEntryLinkDto
import com.grayvines.roche.data.remote.SyncFeedLinkDto
import com.grayvines.roche.model.EntryLinkOrigin
import com.grayvines.roche.model.FeedLinkOrigin
import com.grayvines.roche.model.LinkStatus
import uniffi.roche_core_ffi.FfiEntryLinkMergeSnapshot
import uniffi.roche_core_ffi.FfiFeedLinkMergeSnapshot
import uniffi.roche_core_ffi.hlcClampIncomingTimestampIso
import uniffi.roche_core_ffi.simulcastCanonicalLinkPair
import uniffi.roche_core_ffi.simulcastResolveMergedEntryLink
import uniffi.roche_core_ffi.simulcastResolveMergedFeedLink

internal suspend fun mergeIncomingSimulcastLinksInTx(
    txCtx: SyncTransactionContext,
    feedLinks: List<SyncFeedLinkDto>,
    entryLinks: List<SyncEntryLinkDto>,
    redirects: MergeRedirectIndex,
) {
    if (feedLinks.isNotEmpty()) {
        mergeIncomingFeedLinksInTx(txCtx, feedLinks, redirects)
    }
    if (entryLinks.isNotEmpty()) {
        mergeIncomingEntryLinksInTx(txCtx, entryLinks, redirects)
    }
}

private suspend fun mergeIncomingFeedLinksInTx(
    txCtx: SyncTransactionContext,
    incoming: List<SyncFeedLinkDto>,
    redirects: MergeRedirectIndex,
) {
    val dao = txCtx.dao
    val liveFeedIds = prefetchValidLiveFeedIds(dao, incoming, redirects)
    if (liveFeedIds.isEmpty()) return
    val existingCache = HashMap<Pair<String, String>, FeedLinkEntity?>()
    val originalByKey = HashMap<Pair<String, String>, FeedLinkEntity?>()
    val pendingUpserts = LinkedHashMap<Pair<String, String>, FeedLinkEntity>()

    for (rec in incoming) {
        val merged =
            resolveSingleIncomingFeedLink(
                txCtx = txCtx,
                rec = rec,
                redirects = redirects,
                liveFeedIds = liveFeedIds,
                existingCache = existingCache,
            )
        if (merged != null) {
            val key = merged.feedAId to merged.feedBId
            if (!originalByKey.containsKey(key)) {
                originalByKey[key] = existingCache[key]
            }
            existingCache[key] = merged
            pendingUpserts[key] = merged
        }
    }
    if (pendingUpserts.isNotEmpty()) {
        for (chunk in pendingUpserts.values.chunked(SYNC_BIND_CHUNK_SIZE)) {
            dao.upsertFeedLinks(chunk)
        }
        recordAppliedFeedLinks(txCtx.pullAppliedChanges, pendingUpserts, originalByKey)
    }
}

private fun recordAppliedFeedLinks(
    applied: SyncPullAppliedChanges?,
    pendingUpserts: Map<Pair<String, String>, FeedLinkEntity>,
    originalByKey: Map<Pair<String, String>, FeedLinkEntity?>,
) {
    if (applied == null) return
    for ((key, row) in pendingUpserts) {
        if (isUserVisibleFeedLinkChange(originalByKey[key], row)) {
            applied.recordFeedLink(row.feedAId, row.feedBId)
        }
    }
}

private suspend fun prefetchValidLiveFeedIds(
    dao: RocheDao,
    incoming: List<SyncFeedLinkDto>,
    redirects: MergeRedirectIndex,
): Set<String> {
    val resolvedIds = LinkedHashSet<String>(incoming.size * 2)
    for (rec in incoming) {
        resolveCanonicalId(rec.feedAId, redirects)?.let(resolvedIds::add)
        resolveCanonicalId(rec.feedBId, redirects)?.let(resolvedIds::add)
    }
    if (resolvedIds.isEmpty()) return emptySet()
    val liveIds = HashSet<String>(resolvedIds.size)
    for (chunk in resolvedIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        val feedIds = dao.getFeedSourcesByIds(chunk).mapTo(HashSet()) { it.collectionId }
        for (entry in dao.getEntriesByIds(chunk)) {
            if (entry.id in feedIds && entry.mergedIntoId.isNullOrBlank()) {
                liveIds.add(entry.id)
            }
        }
    }
    return liveIds
}

private suspend fun resolveSingleIncomingFeedLink(
    txCtx: SyncTransactionContext,
    rec: SyncFeedLinkDto,
    redirects: MergeRedirectIndex,
    liveFeedIds: Set<String>,
    existingCache: MutableMap<Pair<String, String>, FeedLinkEntity?>,
): FeedLinkEntity? {
    val resolvedA = resolveCanonicalId(rec.feedAId, redirects) ?: return null
    val resolvedB = resolveCanonicalId(rec.feedBId, redirects) ?: return null
    if (resolvedA !in liveFeedIds || resolvedB !in liveFeedIds) return null
    val pair = simulcastCanonicalLinkPair(resolvedA, resolvedB) ?: return null
    val key = pair.firstId to pair.secondId
    val existing =
        if (existingCache.containsKey(key)) {
            existingCache[key]
        } else {
            txCtx.dao.getFeedLink(pair.firstId, pair.secondId).also { existingCache[key] = it }
        }
    val resolvedStatic =
        rec.staticVideoFeedId
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { resolveCanonicalId(it, redirects) }
    val safeCreated = hlcClampIncomingTimestampIso(rec.createdAt, txCtx.nowMs) ?: txCtx.nowIso
    val safeUpdated = hlcClampIncomingTimestampIso(rec.updatedAt, txCtx.nowMs) ?: txCtx.nowIso
    val resolvedHlc = txCtx.resolveHlc(rec.hlc, safeUpdated)
    val incomingSnap =
        FfiFeedLinkMergeSnapshot(
            status = LinkStatus.fromWireValue(rec.status).toCore(),
            origin = FeedLinkOrigin.fromWireValue(rec.origin).toCore(),
            staticVideoFeedId = resolvedStatic,
            updatedAt = safeUpdated,
            hlc = resolvedHlc,
        )
    val outcome =
        simulcastResolveMergedFeedLink(
            existing = existing?.toFfiMergeSnapshot(),
            incoming = incomingSnap,
            firstFeedId = pair.firstId,
            secondFeedId = pair.secondId,
            nowMs = txCtx.nowMs,
            localDirty = existing?.isLocalDirty == true,
        )
    return buildMergedFeedLinkEntity(
        existing,
        pair.firstId,
        pair.secondId,
        safeCreated,
        outcome,
    )
}

private fun buildMergedFeedLinkEntity(
    existing: FeedLinkEntity?,
    firstId: String,
    secondId: String,
    safeCreated: String,
    outcome: uniffi.roche_core_ffi.FfiFeedLinkMergeOutcome,
): FeedLinkEntity? {
    val mergedState = outcome.state
    if (existing == null) {
        return FeedLinkEntity(
            feedAId = firstId,
            feedBId = secondId,
            status = LinkStatus.fromCore(mergedState.status).wireValue,
            origin = FeedLinkOrigin.fromCore(mergedState.origin).wireValue,
            staticVideoFeedId = mergedState.staticVideoFeedId,
            createdAt = safeCreated,
            updatedAt = mergedState.updatedAt,
            hlc = mergedState.hlc,
            isLocalDirty = false,
        )
    }
    if (!outcome.changed) {
        return if (outcome.incomingWon && existing.isLocalDirty) {
            existing.copy(isLocalDirty = false)
        } else {
            null
        }
    }
    return existing.copy(
        status = LinkStatus.fromCore(mergedState.status).wireValue,
        origin = FeedLinkOrigin.fromCore(mergedState.origin).wireValue,
        staticVideoFeedId = mergedState.staticVideoFeedId,
        updatedAt = mergedState.updatedAt,
        hlc = mergedState.hlc,
        isLocalDirty = !outcome.incomingWon && existing.isLocalDirty,
    )
}

private suspend fun mergeIncomingEntryLinksInTx(
    txCtx: SyncTransactionContext,
    incoming: List<SyncEntryLinkDto>,
    redirects: MergeRedirectIndex,
) {
    val dao = txCtx.dao
    val liveEntryIds = prefetchValidLiveEntryIds(dao, incoming, redirects)
    if (liveEntryIds.isEmpty()) return
    val existingCache = HashMap<Pair<String, String>, EntryLinkEntity?>()
    val originalByKey = HashMap<Pair<String, String>, EntryLinkEntity?>()
    val pendingUpserts = LinkedHashMap<Pair<String, String>, EntryLinkEntity>()

    for (rec in incoming) {
        val merged =
            resolveSingleIncomingEntryLink(
                txCtx = txCtx,
                rec = rec,
                redirects = redirects,
                liveEntryIds = liveEntryIds,
                existingCache = existingCache,
            )
        if (merged != null) {
            val key = merged.entryAId to merged.entryBId
            if (!originalByKey.containsKey(key)) {
                originalByKey[key] = existingCache[key]
            }
            existingCache[key] = merged
            pendingUpserts[key] = merged
        }
    }
    if (pendingUpserts.isNotEmpty()) {
        for (chunk in pendingUpserts.values.chunked(SYNC_BIND_CHUNK_SIZE)) {
            dao.upsertEntryLinks(chunk)
        }
        recordAppliedEntryLinks(txCtx.pullAppliedChanges, pendingUpserts, originalByKey)
        pruneWantQueuesForNewlyLinkedConsumedEntries(txCtx, pendingUpserts.values)
    }
}

private fun recordAppliedEntryLinks(
    applied: SyncPullAppliedChanges?,
    pendingUpserts: Map<Pair<String, String>, EntryLinkEntity>,
    originalByKey: Map<Pair<String, String>, EntryLinkEntity?>,
) {
    if (applied == null) return
    for ((key, row) in pendingUpserts) {
        if (isUserVisibleEntryLinkChange(originalByKey[key], row)) {
            applied.recordEntryLink(row.entryAId, row.entryBId)
        }
    }
}

private suspend fun pruneWantQueuesForNewlyLinkedConsumedEntries(
    txCtx: SyncTransactionContext,
    upserted: Collection<EntryLinkEntity>,
) {
    val activeLinkedIds = LinkedHashSet<String>()
    for (link in upserted) {
        if (LinkStatus.fromWireValue(link.status) == LinkStatus.LINKED) {
            activeLinkedIds.add(link.entryAId)
            activeLinkedIds.add(link.entryBId)
        }
    }
    if (activeLinkedIds.isEmpty()) return
    val consumedHlcByEntry = HashMap<String, String>()
    for (chunk in activeLinkedIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (log in txCtx.dao.getConsumedLogsForEntries(chunk)) {
            consumedHlcByEntry[log.entryId] = maxHlc(consumedHlcByEntry[log.entryId], log.hlc)
        }
    }
    if (consumedHlcByEntry.isNotEmpty()) {
        prunePromotedWantMemberships(txCtx, consumedHlcByEntry)
    }
}

private suspend fun prefetchValidLiveEntryIds(
    dao: RocheDao,
    incoming: List<SyncEntryLinkDto>,
    redirects: MergeRedirectIndex,
): Set<String> {
    val resolvedIds = LinkedHashSet<String>(incoming.size * 2)
    for (rec in incoming) {
        resolveCanonicalId(rec.entryAId, redirects)?.let(resolvedIds::add)
        resolveCanonicalId(rec.entryBId, redirects)?.let(resolvedIds::add)
    }
    if (resolvedIds.isEmpty()) return emptySet()
    val liveIds = HashSet<String>(resolvedIds.size)
    for (chunk in resolvedIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (entry in dao.getEntriesByIds(chunk)) {
            if (entry.mergedIntoId.isNullOrBlank()) {
                liveIds.add(entry.id)
            }
        }
    }
    return liveIds
}

private suspend fun resolveSingleIncomingEntryLink(
    txCtx: SyncTransactionContext,
    rec: SyncEntryLinkDto,
    redirects: MergeRedirectIndex,
    liveEntryIds: Set<String>,
    existingCache: MutableMap<Pair<String, String>, EntryLinkEntity?>,
): EntryLinkEntity? {
    val resolvedA = resolveCanonicalId(rec.entryAId, redirects) ?: return null
    val resolvedB = resolveCanonicalId(rec.entryBId, redirects) ?: return null
    if (resolvedA !in liveEntryIds || resolvedB !in liveEntryIds) return null
    val pair = simulcastCanonicalLinkPair(resolvedA, resolvedB) ?: return null
    val key = pair.firstId to pair.secondId
    val existing =
        if (existingCache.containsKey(key)) {
            existingCache[key]
        } else {
            txCtx.dao.getEntryLink(pair.firstId, pair.secondId).also { existingCache[key] = it }
        }
    val safeCreated = hlcClampIncomingTimestampIso(rec.createdAt, txCtx.nowMs) ?: txCtx.nowIso
    val safeUpdated = hlcClampIncomingTimestampIso(rec.updatedAt, txCtx.nowMs) ?: txCtx.nowIso
    val resolvedHlc = txCtx.resolveHlc(rec.hlc, safeUpdated)
    val incomingSnap =
        FfiEntryLinkMergeSnapshot(
            status = LinkStatus.fromWireValue(rec.status).toCore(),
            origin = EntryLinkOrigin.fromWireValue(rec.origin).toCore(),
            confidence = rec.confidence,
            updatedAt = safeUpdated,
            hlc = resolvedHlc,
        )
    val outcome =
        simulcastResolveMergedEntryLink(
            existing = existing?.toFfiMergeSnapshot(),
            incoming = incomingSnap,
            nowMs = txCtx.nowMs,
            localDirty = existing?.isLocalDirty == true,
        )
    return buildMergedEntryLinkEntity(
        existing,
        pair.firstId,
        pair.secondId,
        safeCreated,
        outcome,
    )
}

private fun buildMergedEntryLinkEntity(
    existing: EntryLinkEntity?,
    firstId: String,
    secondId: String,
    safeCreated: String,
    outcome: uniffi.roche_core_ffi.FfiEntryLinkMergeOutcome,
): EntryLinkEntity? {
    val mergedState = outcome.state
    if (existing == null) {
        return EntryLinkEntity(
            entryAId = firstId,
            entryBId = secondId,
            status = LinkStatus.fromCore(mergedState.status).wireValue,
            origin = EntryLinkOrigin.fromCore(mergedState.origin).wireValue,
            confidence = mergedState.confidence,
            createdAt = safeCreated,
            updatedAt = mergedState.updatedAt,
            hlc = mergedState.hlc,
            isLocalDirty = false,
        )
    }
    if (!outcome.changed) {
        return if (outcome.incomingWon && existing.isLocalDirty) {
            existing.copy(isLocalDirty = false)
        } else {
            null
        }
    }
    return existing.copy(
        status = LinkStatus.fromCore(mergedState.status).wireValue,
        origin = EntryLinkOrigin.fromCore(mergedState.origin).wireValue,
        confidence = mergedState.confidence,
        updatedAt = mergedState.updatedAt,
        hlc = mergedState.hlc,
        isLocalDirty = !outcome.incomingWon && existing.isLocalDirty,
    )
}

private fun resolveCanonicalId(
    rawId: String,
    redirects: MergeRedirectIndex,
): String? {
    val trimmed = rawId.trim()
    if (trimmed.isEmpty()) return null
    return redirects.resolve(trimmed).takeIf { it.isNotEmpty() }
}
