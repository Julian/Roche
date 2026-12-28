package com.grayvines.roche.data.local

import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.toSafeEpochMilli
import com.grayvines.roche.model.LinkStatus
import com.grayvines.roche.model.RebroadcastCueStatus
import com.grayvines.roche.model.RebroadcastLinkOrigin
import com.grayvines.roche.model.RebroadcastTier
import com.grayvines.roche.model.isPlayablePodcastMedia
import uniffi.roche_core_ffi.FfiRebroadcastCueMergeSnapshot
import uniffi.roche_core_ffi.FfiRebroadcastLinkMergeSnapshot
import uniffi.roche_core_ffi.rebroadcastIsForwardCycleWinner
import uniffi.roche_core_ffi.rebroadcastMaxChainSize
import uniffi.roche_core_ffi.rebroadcastMaxTimestamp
import uniffi.roche_core_ffi.rebroadcastMinTimestamp
import uniffi.roche_core_ffi.rebroadcastResolveMergedCue
import uniffi.roche_core_ffi.rebroadcastResolveMergedLink

internal fun RebroadcastLinkEntity.toFfiMergeSnapshot(): FfiRebroadcastLinkMergeSnapshot =
    FfiRebroadcastLinkMergeSnapshot(
        status = LinkStatus.fromWireValue(status).toCore(),
        origin = RebroadcastLinkOrigin.fromWireValue(origin).toCore(),
        confidence = confidence,
        matchTier = RebroadcastTier.fromWireValueOrNull(matchTier)?.toCore(),
        reasonsJson = reasonsJson,
        hasUpdates = hasUpdates,
        updateReasonsJson = updateReasonsJson,
        updatedAt = updatedAt,
        hlc = hlc,
    )

internal fun RebroadcastCueEntity.toFfiMergeSnapshot(): FfiRebroadcastCueMergeSnapshot =
    FfiRebroadcastCueMergeSnapshot(
        status = RebroadcastCueStatus.fromWireValue(status).toCore(),
        cuesJson = cuesJson,
        hasUpdates = hasUpdates,
        updateReasonsJson = updateReasonsJson,
        originalAirHint = originalAirHint,
        updatedAt = updatedAt,
        hlc = hlc,
    )

/**
 * Collects the connected component of live (non-merged, non-deleted) entries linked via active
 * `rebroadcast_links`, bounded by [rebroadcastMaxChainSize].
 */
internal suspend fun RocheDao.collectLiveRebroadcastComponent(
    seedEntryId: String
): Pair<Set<String>, List<RebroadcastLinkEntity>> {
    val maxChain = rebroadcastMaxChainSize().toInt()
    val visited = LinkedHashSet<String>()
    val allEdges = LinkedHashMap<Pair<String, String>, RebroadcastLinkEntity>()
    visited.add(seedEntryId)
    var frontier = listOf(seedEntryId)
    while (frontier.isNotEmpty() && visited.size < maxChain) {
        val links = getActiveLiveRebroadcastLinksForEntries(frontier)
        val nextFrontier = ArrayList<String>()
        for (link in links) {
            allEdges[link.originalEntryId to link.rebroadcastEntryId] = link
            if (link.originalEntryId !in visited && visited.size < maxChain) {
                visited.add(link.originalEntryId)
                nextFrontier.add(link.originalEntryId)
            }
            if (link.rebroadcastEntryId !in visited && visited.size < maxChain) {
                visited.add(link.rebroadcastEntryId)
                nextFrontier.add(link.rebroadcastEntryId)
            }
        }
        frontier = nextFrontier
    }
    return visited to allEdges.values.toList()
}

/**
 * Rewrites `rebroadcast_links` and `rebroadcast_cues` referencing [dupId] onto [canonId] during
 * duplicate folding, dropping self-loops and resolving collisions via Rust LWW HLC merge semantics.
 */
internal suspend fun RocheDao.rewriteRebroadcastForMergedEntry(
    dupId: String,
    canonId: String,
    nowIso: String,
) {
    if (dupId == canonId) return
    val nowMs = parseIsoInstant(nowIso)?.toSafeEpochMilli() ?: System.currentTimeMillis()
    rewriteRebroadcastLinksForMergeInTx(dupId, canonId, nowMs)
    rewriteRebroadcastCueForMergeInTx(dupId, canonId, nowMs)
}

private data class CollapsedRebroadcastLink(
    val createdAt: String,
    val snap: FfiRebroadcastLinkMergeSnapshot,
    val isLocalDirty: Boolean,
)

private suspend fun RocheDao.rewriteRebroadcastLinksForMergeInTx(
    dupId: String,
    canonId: String,
    nowMs: Long,
) {
    val dupLinks = getRebroadcastLinksInvolvingEntry(dupId)
    if (dupLinks.isEmpty()) return
    deleteRebroadcastLinksInvolvingEntry(dupId)
    val collapsed = collapseRewrittenRebroadcastLinks(dupLinks, dupId, canonId, nowMs)
    val upserts = ArrayList<RebroadcastLinkEntity>(collapsed.size)
    for ((pair, item) in collapsed.entries.sortedBy { "${it.key.first}\u0000${it.key.second}" }) {
        val existing = getRebroadcastLink(pair.first, pair.second)
        val merged = mergeRewrittenRebroadcastLink(existing, pair.first, pair.second, item, nowMs)
        if (merged != null) upserts.add(merged)
    }
    if (upserts.isNotEmpty()) {
        upsertRebroadcastLinks(upserts)
        resolveMergedRebroadcastReverseCyclesInTx(upserts)
    }
}

private suspend fun RocheDao.resolveMergedRebroadcastReverseCyclesInTx(
    upserts: List<RebroadcastLinkEntity>
) {
    val activeUpserts = upserts.filter { LinkStatus.fromWireValue(it.status) == LinkStatus.LINKED }
    val cycleRejects = ArrayList<RebroadcastLinkEntity>()
    for (link in activeUpserts) {
        val rev =
            getRebroadcastLink(link.rebroadcastEntryId, link.originalEntryId)?.takeIf {
                LinkStatus.fromWireValue(it.status) == LinkStatus.LINKED
            }
        if (rev != null) {
            val fwdWins =
                isForwardRebroadcastWinner(
                    link.hlc,
                    link.originalEntryId,
                    link.rebroadcastEntryId,
                    rev.hlc,
                )
            val mergedUpdated = rebroadcastMaxTimestamp(link.updatedAt, rev.updatedAt)
            val loser =
                if (fwdWins) {
                    rev.copy(
                        status = LinkStatus.REJECTED.wireValue,
                        updatedAt = mergedUpdated,
                        hlc = link.hlc,
                        isLocalDirty = true,
                    )
                } else {
                    link.copy(
                        status = LinkStatus.REJECTED.wireValue,
                        updatedAt = mergedUpdated,
                        hlc = rev.hlc,
                        isLocalDirty = true,
                    )
                }
            cycleRejects.add(loser)
        }
    }
    if (cycleRejects.isNotEmpty()) {
        upsertRebroadcastLinks(cycleRejects)
    }
}

internal fun isForwardRebroadcastWinner(
    fwdHlc: String,
    fwdOrig: String,
    fwdReb: String,
    revHlc: String,
): Boolean =
    rebroadcastIsForwardCycleWinner(
        fwdHlc = fwdHlc,
        fwdOrig = fwdOrig,
        fwdReb = fwdReb,
        revHlc = revHlc,
        revOrig = fwdReb,
        revReb = fwdOrig,
    )

private fun collapseRewrittenRebroadcastLinks(
    dupLinks: List<RebroadcastLinkEntity>,
    dupId: String,
    canonId: String,
    nowMs: Long,
): Map<Pair<String, String>, CollapsedRebroadcastLink> {
    val collapsed = HashMap<Pair<String, String>, CollapsedRebroadcastLink>()
    for (row in dupLinks) {
        val orig = if (row.originalEntryId == dupId) canonId else row.originalEntryId
        val reb = if (row.rebroadcastEntryId == dupId) canonId else row.rebroadcastEntryId
        if (orig == reb) continue
        val key = orig to reb
        val snap = row.toFfiMergeSnapshot()
        val prev = collapsed[key]
        collapsed[key] =
            if (prev == null) {
                CollapsedRebroadcastLink(row.createdAt, snap, row.isLocalDirty)
            } else {
                val out = rebroadcastResolveMergedLink(prev.snap, snap, nowMs, true)
                CollapsedRebroadcastLink(
                    createdAt = rebroadcastMinTimestamp(prev.createdAt, row.createdAt),
                    snap = out.state,
                    isLocalDirty = prev.isLocalDirty || row.isLocalDirty,
                )
            }
    }
    return collapsed
}

private fun mergeRewrittenRebroadcastLink(
    existing: RebroadcastLinkEntity?,
    origId: String,
    rebId: String,
    item: CollapsedRebroadcastLink,
    nowMs: Long,
): RebroadcastLinkEntity? =
    if (existing == null) {
        RebroadcastLinkEntity(
            originalEntryId = origId,
            rebroadcastEntryId = rebId,
            status = LinkStatus.fromCore(item.snap.status).wireValue,
            origin = RebroadcastLinkOrigin.fromCore(item.snap.origin).wireValue,
            confidence = item.snap.confidence,
            matchTier = item.snap.matchTier?.let { RebroadcastTier.fromCore(it).wireValue },
            reasonsJson = item.snap.reasonsJson,
            hasUpdates = item.snap.hasUpdates,
            updateReasonsJson = item.snap.updateReasonsJson,
            createdAt = item.createdAt,
            updatedAt = item.snap.updatedAt,
            hlc = item.snap.hlc,
            isLocalDirty = item.isLocalDirty,
        )
    } else {
        val outcome =
            rebroadcastResolveMergedLink(
                existing = existing.toFfiMergeSnapshot(),
                incoming = item.snap,
                nowMs = nowMs,
                localDirty = true,
            )
        if (!outcome.changed && (!item.isLocalDirty || existing.isLocalDirty)) {
            null
        } else {
            existing.copy(
                status = LinkStatus.fromCore(outcome.state.status).wireValue,
                origin = RebroadcastLinkOrigin.fromCore(outcome.state.origin).wireValue,
                confidence = outcome.state.confidence,
                matchTier = outcome.state.matchTier?.let { RebroadcastTier.fromCore(it).wireValue },
                reasonsJson = outcome.state.reasonsJson,
                hasUpdates = outcome.state.hasUpdates,
                updateReasonsJson = outcome.state.updateReasonsJson,
                updatedAt = outcome.state.updatedAt,
                hlc = outcome.state.hlc,
                isLocalDirty = existing.isLocalDirty || item.isLocalDirty,
            )
        }
    }

private suspend fun RocheDao.rewriteRebroadcastCueForMergeInTx(
    dupId: String,
    canonId: String,
    nowMs: Long,
) {
    val dupCue = getRebroadcastCue(dupId) ?: return
    deleteRebroadcastCue(dupId)
    val existing = getRebroadcastCue(canonId)
    val outcome =
        rebroadcastResolveMergedCue(
            existing = existing?.toFfiMergeSnapshot(),
            incoming = dupCue.toFfiMergeSnapshot(),
            nowMs = nowMs,
            localDirty = true,
        )
    val merged =
        if (existing == null) {
            dupCue.copy(
                entryId = canonId,
                status = RebroadcastCueStatus.fromCore(outcome.state.status).wireValue,
                cuesJson = outcome.state.cuesJson,
                hasUpdates = outcome.state.hasUpdates,
                updateReasonsJson = outcome.state.updateReasonsJson,
                originalAirHint = outcome.state.originalAirHint,
                updatedAt = outcome.state.updatedAt,
                hlc = outcome.state.hlc,
            )
        } else {
            existing.copy(
                status = RebroadcastCueStatus.fromCore(outcome.state.status).wireValue,
                cuesJson = outcome.state.cuesJson,
                hasUpdates = outcome.state.hasUpdates,
                updateReasonsJson = outcome.state.updateReasonsJson,
                originalAirHint = outcome.state.originalAirHint,
                updatedAt = outcome.state.updatedAt,
                hlc = outcome.state.hlc,
                isLocalDirty = existing.isLocalDirty || dupCue.isLocalDirty,
            )
        }
    upsertRebroadcastCue(merged)
}

/**
 * Returns all live entry IDs **satisfied BY** consuming/dismissing [entryId], composed with 1-hop
 * simulcast siblings on both ends (`S(entryId) -> R_satisfied -> S`).
 */
internal suspend fun RocheDao.listSatisfiedRebroadcastIds(entryId: String): List<String> {
    val sources = LinkedHashSet<String>()
    sources.add(entryId)
    sources.addAll(getLiveLinkedComponentSiblingIds(entryId))
    val base = LinkedHashSet<String>()
    for (src in sources) {
        base.addAll(getDirectSatisfiedRebroadcastIds(src))
    }
    val all = LinkedHashSet<String>()
    for (bid in base) {
        if (bid != entryId) all.add(bid)
        for (sim in getLiveLinkedComponentSiblingIds(bid)) {
            if (sim != entryId) all.add(sim)
        }
    }
    return all.toList()
}

/**
 * Returns all live entry IDs that **satisfy** [entryId] when consumed/dismissed, composed with
 * 1-hop simulcast siblings on both ends (`S(entryId) -> R_satisfying -> S`).
 */
internal suspend fun RocheDao.listSatisfyingRebroadcastIds(entryId: String): List<String> {
    val sources = LinkedHashSet<String>()
    sources.add(entryId)
    sources.addAll(getLiveLinkedComponentSiblingIds(entryId))
    val base = LinkedHashSet<String>()
    for (src in sources) {
        base.addAll(getDirectSatisfyingRebroadcastIds(src))
    }
    val all = LinkedHashSet<String>()
    for (bid in base) {
        if (bid != entryId) all.add(bid)
        for (sim in getLiveLinkedComponentSiblingIds(bid)) {
            if (sim != entryId) all.add(sim)
        }
    }
    return all.toList()
}

/**
 * Removes [entryId] from Up Next (`UP_NEXT_COLLECTION_ID`) and records a `collection_entry`
 * tombstone so peer sync propagates the removal.
 */
internal suspend fun RocheDao.removeEntryFromUpNextInTx(
    entryId: String,
    nowIso: String,
    nodeId: String,
): Boolean {
    val existing = getCollectionEntry(UP_NEXT_COLLECTION_ID, entryId) ?: return false
    val hlc = PersistedHlcClock.tickInTx(this, nodeId)
    val syncable = isSyncableUpNextEntryUrl(getEntryById(existing.entryId)?.url)
    deleteCollectionEntry(UP_NEXT_COLLECTION_ID, existing.entryId)
    if (syncable) {
        upsertTombstone(
            TombstoneEntity(
                entityType = TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                naturalKey = collectionEntryNaturalKey(UP_NEXT_COLLECTION_ID, existing.entryId),
                deletedAt = nowIso,
                hlc = hlc,
                isLocalDirty = true,
            )
        )
    }
    return true
}

/**
 * Replaces [oldEntryId] with [newEntryId] in-place inside Up Next (`UP_NEXT_COLLECTION_ID`),
 * verifying [newEntryId] is playable podcast media and preserving slot order (both positioned and
 * legacy unpositioned `position == null` rows) and syncability rules.
 */
internal suspend fun RocheDao.replaceUpNextEntryInPlaceInTx(
    oldEntryId: String,
    newEntryId: String,
    nowIso: String,
    nodeId: String,
): Boolean {
    if (oldEntryId == newEntryId) return false
    val oldRow = getCollectionEntry(UP_NEXT_COLLECTION_ID, oldEntryId) ?: return false
    val newState = getItemStateById(newEntryId) ?: return false
    val playable =
        isPlayablePodcastMedia(
            entryKind = newState.entryKind,
            contentType = newState.contentType,
            audioUrl = newState.audioUrl,
            videoUrl = newState.videoUrl,
        )
    if (!playable) return false
    val hlc = PersistedHlcClock.tickInTx(this, nodeId)
    val oldSyncable = isSyncableUpNextEntryUrl(getEntryById(oldEntryId)?.url)
    val newSyncable = isSyncableUpNextEntryUrl(getEntryById(newEntryId)?.url)
    deleteCollectionEntry(UP_NEXT_COLLECTION_ID, oldEntryId)
    if (oldSyncable) {
        upsertTombstone(
            TombstoneEntity(
                entityType = TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                naturalKey = collectionEntryNaturalKey(UP_NEXT_COLLECTION_ID, oldEntryId),
                deletedAt = nowIso,
                hlc = hlc,
                isLocalDirty = true,
            )
        )
    }
    val existingNew = getCollectionEntry(UP_NEXT_COLLECTION_ID, newEntryId)
    if (existingNew == null || shouldMoveUpNextSlot(oldRow, existingNew)) {
        val preservedAddedAt =
            if (oldRow.position == null) oldRow.addedAt else existingNew?.addedAt ?: nowIso
        upsertCollectionEntry(
            CollectionEntryEntity(
                collectionId = UP_NEXT_COLLECTION_ID,
                entryId = newEntryId,
                position = oldRow.position,
                addedAt = preservedAddedAt,
                hlc = hlc,
                isLocalDirty = newSyncable,
            )
        )
        deleteTombstone(
            TOMBSTONE_ENTITY_COLLECTION_ENTRY,
            collectionEntryNaturalKey(UP_NEXT_COLLECTION_ID, newEntryId),
        )
    }
    return true
}

private fun isSyncableUpNextEntryUrl(url: String?): Boolean =
    url?.trim()?.takeIf { it.isNotEmpty() }?.let(::isSyncableItemUrl) != false

private fun shouldMoveUpNextSlot(
    oldRow: CollectionEntryEntity,
    existingNew: CollectionEntryEntity,
): Boolean =
    if (oldRow.position != null) {
        existingNew.position == null || oldRow.position < existingNew.position
    } else {
        existingNew.position == null && oldRow.addedAt < existingNew.addedAt
    }
