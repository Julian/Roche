package com.grayvines.roche.data.sync

import com.grayvines.roche.core.maxHlc
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.RebroadcastCueEntity
import com.grayvines.roche.data.local.RebroadcastLinkEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.getLiveLinkedComponentSiblingIds
import com.grayvines.roche.data.local.isForwardRebroadcastWinner
import com.grayvines.roche.data.local.toFfiMergeSnapshot
import com.grayvines.roche.data.remote.SyncRebroadcastCueDto
import com.grayvines.roche.data.remote.SyncRebroadcastLinkDto
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.LinkStatus
import com.grayvines.roche.model.RebroadcastCueStatus
import com.grayvines.roche.model.RebroadcastLinkOrigin
import com.grayvines.roche.model.RebroadcastTier
import com.grayvines.roche.model.isSimulcastLinkable
import uniffi.roche_core_ffi.FfiRebroadcastCueMergeOutcome
import uniffi.roche_core_ffi.FfiRebroadcastCueMergeSnapshot
import uniffi.roche_core_ffi.FfiRebroadcastLinkMergeOutcome
import uniffi.roche_core_ffi.FfiRebroadcastLinkMergeSnapshot
import uniffi.roche_core_ffi.hlcClampIncomingTimestampIso
import uniffi.roche_core_ffi.rebroadcastMaxTimestamp
import uniffi.roche_core_ffi.rebroadcastResolveMergedCue
import uniffi.roche_core_ffi.rebroadcastResolveMergedLink

internal suspend fun mergeIncomingRebroadcastsInTx(
    txCtx: SyncTransactionContext,
    rebroadcastLinks: List<SyncRebroadcastLinkDto>,
    rebroadcastCues: List<SyncRebroadcastCueDto>,
    redirects: MergeRedirectIndex,
) {
    if (rebroadcastLinks.isNotEmpty()) {
        mergeIncomingRebroadcastLinksInTx(txCtx, rebroadcastLinks, redirects)
    }
    if (rebroadcastCues.isNotEmpty()) {
        mergeIncomingRebroadcastCuesInTx(txCtx, rebroadcastCues, redirects)
    }
}

private suspend fun mergeIncomingRebroadcastLinksInTx(
    txCtx: SyncTransactionContext,
    incoming: List<SyncRebroadcastLinkDto>,
    redirects: MergeRedirectIndex,
) {
    val dao = txCtx.dao
    val liveEntryIds = prefetchLiveIdsForRebroadcastLinks(dao, incoming, redirects)
    if (liveEntryIds.isEmpty()) return
    val existingCache = HashMap<Pair<String, String>, RebroadcastLinkEntity?>()
    val originalByKey = HashMap<Pair<String, String>, RebroadcastLinkEntity?>()
    val pendingUpserts = LinkedHashMap<Pair<String, String>, RebroadcastLinkEntity>()

    for (rec in incoming) {
        resolveSingleIncomingRebroadcastLink(
            txCtx = txCtx,
            rec = rec,
            redirects = redirects,
            liveEntryIds = liveEntryIds,
            existingCache = existingCache,
            originalByKey = originalByKey,
            pendingUpserts = pendingUpserts,
        )
    }
    if (pendingUpserts.isNotEmpty()) {
        for (chunk in pendingUpserts.values.chunked(SYNC_BIND_CHUNK_SIZE)) {
            dao.upsertRebroadcastLinks(chunk)
        }
        txCtx.pullAppliedChanges?.let { applied ->
            for ((key, row) in pendingUpserts) {
                if (isUserVisibleRebroadcastLinkChange(originalByKey[key], row)) {
                    applied.recordRebroadcastLink(row.originalEntryId, row.rebroadcastEntryId)
                }
            }
        }
        pruneWantQueuesForNewlyLinkedConsumedRebroadcasts(txCtx, pendingUpserts.values)
    }
}

private suspend fun pruneWantQueuesForNewlyLinkedConsumedRebroadcasts(
    txCtx: SyncTransactionContext,
    upserted: Collection<RebroadcastLinkEntity>,
) {
    val activeEndpointIds = LinkedHashSet<String>()
    for (link in upserted) {
        if (LinkStatus.fromWireValue(link.status) == LinkStatus.LINKED) {
            activeEndpointIds.add(link.originalEntryId)
            activeEndpointIds.add(link.rebroadcastEntryId)
        }
    }
    if (activeEndpointIds.isEmpty()) return
    val expandedCheckIds = LinkedHashSet<String>(activeEndpointIds)
    for (id in activeEndpointIds) {
        expandedCheckIds.addAll(txCtx.dao.getLiveLinkedComponentSiblingIds(id))
    }
    val consumedHlcByEntry = HashMap<String, String>()
    for (chunk in expandedCheckIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (log in txCtx.dao.getConsumedLogsForEntries(chunk)) {
            consumedHlcByEntry[log.entryId] = maxHlc(consumedHlcByEntry[log.entryId], log.hlc)
        }
    }
    if (consumedHlcByEntry.isNotEmpty()) {
        prunePromotedWantMemberships(txCtx, consumedHlcByEntry)
    }
}

private suspend fun prefetchLiveIdsForRebroadcastLinks(
    dao: RocheDao,
    incoming: List<SyncRebroadcastLinkDto>,
    redirects: MergeRedirectIndex,
): Set<String> {
    val resolvedIds = LinkedHashSet<String>(incoming.size * 2)
    for (rec in incoming) {
        resolveRebroadcastCanonicalId(rec.originalEntryId, redirects)?.let(resolvedIds::add)
        resolveRebroadcastCanonicalId(rec.rebroadcastEntryId, redirects)?.let(resolvedIds::add)
    }
    return filterLiveEntryIds(dao, resolvedIds)
}

private suspend fun filterLiveEntryIds(
    dao: RocheDao,
    resolvedIds: Set<String>,
): Set<String> {
    if (resolvedIds.isEmpty()) return emptySet()
    val liveIds = HashSet<String>(resolvedIds.size)
    for (chunk in resolvedIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (entry in dao.getEntriesByIds(chunk)) {
            if (
                entry.mergedIntoId.isNullOrBlank() &&
                    EntryKind.fromWireValue(entry.kind).isSimulcastLinkable()
            ) {
                liveIds.add(entry.id)
            }
        }
    }
    return liveIds
}

private suspend fun resolveSingleIncomingRebroadcastLink(
    txCtx: SyncTransactionContext,
    rec: SyncRebroadcastLinkDto,
    redirects: MergeRedirectIndex,
    liveEntryIds: Set<String>,
    existingCache: MutableMap<Pair<String, String>, RebroadcastLinkEntity?>,
    originalByKey: MutableMap<Pair<String, String>, RebroadcastLinkEntity?>,
    pendingUpserts: MutableMap<Pair<String, String>, RebroadcastLinkEntity>,
) {
    val origId = resolveRebroadcastCanonicalId(rec.originalEntryId, redirects) ?: return
    val rebId = resolveRebroadcastCanonicalId(rec.rebroadcastEntryId, redirects) ?: return
    if (origId == rebId || origId !in liveEntryIds || rebId !in liveEntryIds) return
    val key = origId to rebId
    val existing = loadCachedRebroadcastLink(txCtx.dao, key, existingCache)
    if (!originalByKey.containsKey(key)) {
        originalByKey[key] = existing
    }
    val safeCreated = hlcClampIncomingTimestampIso(rec.createdAt, txCtx.nowMs) ?: txCtx.nowIso
    val safeUpdated = hlcClampIncomingTimestampIso(rec.updatedAt, txCtx.nowMs) ?: txCtx.nowIso
    val resolvedHlc = txCtx.resolveHlc(rec.hlc, safeUpdated)
    val incomingSnap =
        FfiRebroadcastLinkMergeSnapshot(
            status = LinkStatus.fromWireValue(rec.status).toCore(),
            origin = RebroadcastLinkOrigin.fromWireValue(rec.origin).toCore(),
            confidence = rec.confidence,
            matchTier = RebroadcastTier.fromWireValueOrNull(rec.matchTier)?.toCore(),
            reasonsJson = rec.reasonsJson.ifBlank { "[]" },
            hasUpdates = rec.hasUpdates,
            updateReasonsJson = rec.updateReasonsJson.ifBlank { "[]" },
            updatedAt = safeUpdated,
            hlc = resolvedHlc,
        )
    val outcome =
        rebroadcastResolveMergedLink(
            existing = existing?.toFfiMergeSnapshot(),
            incoming = incomingSnap,
            nowMs = txCtx.nowMs,
            localDirty = existing?.isLocalDirty == true,
        )
    val candidate =
        buildMergedRebroadcastLinkEntity(
            existing = existing,
            origId = origId,
            rebId = rebId,
            safeCreated = safeCreated,
            outcome = outcome,
        ) ?: return
    applyCycleSafeRebroadcastLink(
        txCtx.dao,
        candidate,
        existingCache,
        originalByKey,
        pendingUpserts,
    )
}

private suspend fun loadCachedRebroadcastLink(
    dao: RocheDao,
    key: Pair<String, String>,
    cache: MutableMap<Pair<String, String>, RebroadcastLinkEntity?>,
): RebroadcastLinkEntity? =
    if (cache.containsKey(key)) {
        cache[key]
    } else {
        dao.getRebroadcastLink(key.first, key.second).also { cache[key] = it }
    }

private suspend fun applyCycleSafeRebroadcastLink(
    dao: RocheDao,
    candidate: RebroadcastLinkEntity,
    existingCache: MutableMap<Pair<String, String>, RebroadcastLinkEntity?>,
    originalByKey: MutableMap<Pair<String, String>, RebroadcastLinkEntity?>,
    pendingUpserts: MutableMap<Pair<String, String>, RebroadcastLinkEntity>,
) {
    val key = candidate.originalEntryId to candidate.rebroadcastEntryId
    if (LinkStatus.fromWireValue(candidate.status) != LinkStatus.LINKED) {
        existingCache[key] = candidate
        pendingUpserts[key] = candidate
        return
    }
    val revKey = candidate.rebroadcastEntryId to candidate.originalEntryId
    val revExisting = loadCachedRebroadcastLink(dao, revKey, existingCache)
    if (!originalByKey.containsKey(revKey)) {
        originalByKey[revKey] = revExisting
    }
    if (revExisting == null || LinkStatus.fromWireValue(revExisting.status) != LinkStatus.LINKED) {
        existingCache[key] = candidate
        pendingUpserts[key] = candidate
        return
    }
    val fwdWins =
        isForwardRebroadcastWinner(
            fwdHlc = candidate.hlc,
            fwdOrig = candidate.originalEntryId,
            fwdReb = candidate.rebroadcastEntryId,
            revHlc = revExisting.hlc,
        )
    val mergedUpdated = rebroadcastMaxTimestamp(candidate.updatedAt, revExisting.updatedAt)
    if (fwdWins) {
        val revRejected =
            revExisting.copy(
                status = LinkStatus.REJECTED.wireValue,
                updatedAt = mergedUpdated,
                hlc = candidate.hlc,
                isLocalDirty = false,
            )
        existingCache[key] = candidate
        pendingUpserts[key] = candidate
        existingCache[revKey] = revRejected
        pendingUpserts[revKey] = revRejected
    } else {
        val fwdRejected =
            candidate.copy(
                status = LinkStatus.REJECTED.wireValue,
                updatedAt = mergedUpdated,
                hlc = revExisting.hlc,
                isLocalDirty = false,
            )
        existingCache[key] = fwdRejected
        pendingUpserts[key] = fwdRejected
    }
}

private fun buildMergedRebroadcastLinkEntity(
    existing: RebroadcastLinkEntity?,
    origId: String,
    rebId: String,
    safeCreated: String,
    outcome: FfiRebroadcastLinkMergeOutcome,
): RebroadcastLinkEntity? {
    val state = outcome.state
    if (existing == null) {
        return RebroadcastLinkEntity(
            originalEntryId = origId,
            rebroadcastEntryId = rebId,
            status = LinkStatus.fromCore(state.status).wireValue,
            origin = RebroadcastLinkOrigin.fromCore(state.origin).wireValue,
            confidence = state.confidence,
            matchTier = state.matchTier?.let { RebroadcastTier.fromCore(it).wireValue },
            reasonsJson = state.reasonsJson,
            hasUpdates = state.hasUpdates,
            updateReasonsJson = state.updateReasonsJson,
            createdAt = safeCreated,
            updatedAt = state.updatedAt,
            hlc = state.hlc,
            isLocalDirty = false,
        )
    }
    if (!outcome.changed) {
        return if (outcome.stateMatchesIncoming && existing.isLocalDirty) {
            existing.copy(isLocalDirty = false)
        } else {
            null
        }
    }
    val nextDirty = !outcome.stateMatchesIncoming && existing.isLocalDirty
    return existing.copy(
        status = LinkStatus.fromCore(state.status).wireValue,
        origin = RebroadcastLinkOrigin.fromCore(state.origin).wireValue,
        confidence = state.confidence,
        matchTier = state.matchTier?.let { RebroadcastTier.fromCore(it).wireValue },
        reasonsJson = state.reasonsJson,
        hasUpdates = state.hasUpdates,
        updateReasonsJson = state.updateReasonsJson,
        updatedAt = state.updatedAt,
        hlc = state.hlc,
        isLocalDirty = nextDirty,
    )
}

private suspend fun mergeIncomingRebroadcastCuesInTx(
    txCtx: SyncTransactionContext,
    incoming: List<SyncRebroadcastCueDto>,
    redirects: MergeRedirectIndex,
) {
    val dao = txCtx.dao
    val resolvedIds = LinkedHashSet<String>(incoming.size)
    for (rec in incoming) {
        resolveRebroadcastCanonicalId(rec.entryId, redirects)?.let(resolvedIds::add)
    }
    val liveEntryIds = filterLiveEntryIds(dao, resolvedIds)
    if (liveEntryIds.isEmpty()) return
    val existingCache = HashMap<String, RebroadcastCueEntity?>()
    val originalById = HashMap<String, RebroadcastCueEntity?>()
    val pendingUpserts = LinkedHashMap<String, RebroadcastCueEntity>()

    for (rec in incoming) {
        val merged =
            resolveSingleIncomingRebroadcastCue(
                txCtx = txCtx,
                rec = rec,
                redirects = redirects,
                liveEntryIds = liveEntryIds,
                existingCache = existingCache,
            )
        if (merged != null) {
            if (!originalById.containsKey(merged.entryId)) {
                originalById[merged.entryId] = existingCache[merged.entryId]
            }
            existingCache[merged.entryId] = merged
            pendingUpserts[merged.entryId] = merged
        }
    }
    if (pendingUpserts.isNotEmpty()) {
        for (chunk in pendingUpserts.values.chunked(SYNC_BIND_CHUNK_SIZE)) {
            dao.upsertRebroadcastCues(chunk)
        }
        recordAppliedRebroadcastCues(txCtx.pullAppliedChanges, pendingUpserts, originalById)
    }
}

private fun recordAppliedRebroadcastCues(
    applied: SyncPullAppliedChanges?,
    pendingUpserts: Map<String, RebroadcastCueEntity>,
    originalById: Map<String, RebroadcastCueEntity?>,
) {
    if (applied == null) return
    for ((entryId, row) in pendingUpserts) {
        if (isUserVisibleRebroadcastCueChange(originalById[entryId], row)) {
            applied.recordRebroadcastCue(entryId)
        }
    }
}

private suspend fun resolveSingleIncomingRebroadcastCue(
    txCtx: SyncTransactionContext,
    rec: SyncRebroadcastCueDto,
    redirects: MergeRedirectIndex,
    liveEntryIds: Set<String>,
    existingCache: MutableMap<String, RebroadcastCueEntity?>,
): RebroadcastCueEntity? {
    val entryId = resolveRebroadcastCanonicalId(rec.entryId, redirects) ?: return null
    if (entryId !in liveEntryIds) return null
    val existing =
        if (existingCache.containsKey(entryId)) {
            existingCache[entryId]
        } else {
            txCtx.dao.getRebroadcastCue(entryId).also { existingCache[entryId] = it }
        }
    val safeCreated = hlcClampIncomingTimestampIso(rec.createdAt, txCtx.nowMs) ?: txCtx.nowIso
    val safeUpdated = hlcClampIncomingTimestampIso(rec.updatedAt, txCtx.nowMs) ?: txCtx.nowIso
    val resolvedHlc = txCtx.resolveHlc(rec.hlc, safeUpdated)
    val incomingSnap =
        FfiRebroadcastCueMergeSnapshot(
            status = RebroadcastCueStatus.fromWireValue(rec.status).toCore(),
            cuesJson = rec.cuesJson.ifBlank { "[]" },
            hasUpdates = rec.hasUpdates,
            updateReasonsJson = rec.updateReasonsJson.ifBlank { "[]" },
            originalAirHint = rec.originalAirHint?.trim()?.takeIf { it.isNotEmpty() },
            updatedAt = safeUpdated,
            hlc = resolvedHlc,
        )
    val outcome =
        rebroadcastResolveMergedCue(
            existing = existing?.toFfiMergeSnapshot(),
            incoming = incomingSnap,
            nowMs = txCtx.nowMs,
            localDirty = existing?.isLocalDirty == true,
        )
    return buildMergedRebroadcastCueEntity(existing, entryId, safeCreated, outcome)
}

private fun buildMergedRebroadcastCueEntity(
    existing: RebroadcastCueEntity?,
    entryId: String,
    safeCreated: String,
    outcome: FfiRebroadcastCueMergeOutcome,
): RebroadcastCueEntity? {
    val state = outcome.state
    if (existing == null) {
        return RebroadcastCueEntity(
            entryId = entryId,
            status = RebroadcastCueStatus.fromCore(state.status).wireValue,
            cuesJson = state.cuesJson,
            hasUpdates = state.hasUpdates,
            updateReasonsJson = state.updateReasonsJson,
            originalAirHint = state.originalAirHint,
            createdAt = safeCreated,
            updatedAt = state.updatedAt,
            hlc = state.hlc,
            isLocalDirty = false,
        )
    }
    if (!outcome.changed) {
        return if (outcome.stateMatchesIncoming && existing.isLocalDirty) {
            existing.copy(isLocalDirty = false)
        } else {
            null
        }
    }
    val nextDirty = !outcome.stateMatchesIncoming && existing.isLocalDirty
    return existing.copy(
        status = RebroadcastCueStatus.fromCore(state.status).wireValue,
        cuesJson = state.cuesJson,
        hasUpdates = state.hasUpdates,
        updateReasonsJson = state.updateReasonsJson,
        originalAirHint = state.originalAirHint,
        updatedAt = state.updatedAt,
        hlc = state.hlc,
        isLocalDirty = nextDirty,
    )
}

private fun resolveRebroadcastCanonicalId(
    rawId: String,
    redirects: MergeRedirectIndex,
): String? {
    val trimmed = rawId.trim()
    if (trimmed.isEmpty()) return null
    return redirects.resolve(trimmed).takeIf { it.isNotEmpty() }
}
