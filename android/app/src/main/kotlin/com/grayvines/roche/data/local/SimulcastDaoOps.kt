package com.grayvines.roche.data.local

import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.toSafeEpochMilli
import com.grayvines.roche.model.EntryLinkOrigin
import com.grayvines.roche.model.FeedLinkOrigin
import com.grayvines.roche.model.LinkStatus
import uniffi.roche_core_ffi.FfiEntryLinkMergeSnapshot
import uniffi.roche_core_ffi.FfiFeedLinkMergeSnapshot
import uniffi.roche_core_ffi.simulcastCanonicalLinkPair
import uniffi.roche_core_ffi.simulcastMaxGroupSize
import uniffi.roche_core_ffi.simulcastResolveMergedEntryLink
import uniffi.roche_core_ffi.simulcastResolveMergedFeedLink

internal fun EntryLinkEntity.toFfiMergeSnapshot(): FfiEntryLinkMergeSnapshot =
    FfiEntryLinkMergeSnapshot(
        status = LinkStatus.fromWireValue(status).toCore(),
        origin = EntryLinkOrigin.fromWireValue(origin).toCore(),
        confidence = confidence,
        updatedAt = updatedAt,
        hlc = hlc,
    )

internal fun FeedLinkEntity.toFfiMergeSnapshot(): FfiFeedLinkMergeSnapshot =
    FfiFeedLinkMergeSnapshot(
        status = LinkStatus.fromWireValue(status).toCore(),
        origin = FeedLinkOrigin.fromWireValue(origin).toCore(),
        staticVideoFeedId = staticVideoFeedId,
        updatedAt = updatedAt,
        hlc = hlc,
    )

/**
 * Rewrites `entry_links` and `feed_links` referencing [dupId] onto [canonId] during duplicate
 * folding, canonicalizing pairs, dropping self-loops, and resolving collisions via Rust LWW HLC
 * merge semantics.
 */
internal suspend fun RocheDao.rewriteLinksForMergedEntry(
    dupId: String,
    canonId: String,
    nowIso: String,
) {
    if (dupId == canonId) return
    val nowMs = parseIsoInstant(nowIso)?.toSafeEpochMilli() ?: System.currentTimeMillis()
    rewriteEntryLinksForMergeInTx(dupId, canonId, nowMs)
    rewriteFeedLinksForMergeInTx(dupId, canonId, nowMs)
}

private data class CollapsedEntryLink(
    val createdAt: String,
    val snap: FfiEntryLinkMergeSnapshot,
    val isLocalDirty: Boolean,
)

private suspend fun RocheDao.rewriteEntryLinksForMergeInTx(
    dupId: String,
    canonId: String,
    nowMs: Long,
) {
    val dupLinks = getEntryLinksInvolvingEntry(dupId)
    if (dupLinks.isEmpty()) return
    deleteEntryLinksInvolvingEntry(dupId)
    val collapsed = collapseRewrittenEntryLinks(dupLinks, dupId, canonId, nowMs)
    val upserts = ArrayList<EntryLinkEntity>(collapsed.size)
    for ((pair, item) in collapsed.entries.sortedBy { "${it.key.first}\u0000${it.key.second}" }) {
        val (firstId, secondId) = pair
        val existing = getEntryLink(firstId, secondId)
        val merged = mergeRewrittenEntryLink(existing, firstId, secondId, item, nowMs)
        if (merged != null) upserts.add(merged)
    }
    if (upserts.isNotEmpty()) {
        upsertEntryLinks(upserts)
    }
}

private fun collapseRewrittenEntryLinks(
    dupLinks: List<EntryLinkEntity>,
    dupId: String,
    canonId: String,
    nowMs: Long,
): Map<Pair<String, String>, CollapsedEntryLink> {
    val collapsed = HashMap<Pair<String, String>, CollapsedEntryLink>()
    for (row in dupLinks) {
        val otherId = if (row.entryAId == dupId) row.entryBId else row.entryAId
        val pair = simulcastCanonicalLinkPair(canonId, otherId) ?: continue
        val key = pair.firstId to pair.secondId
        val snap = row.toFfiMergeSnapshot()
        val prev = collapsed[key]
        collapsed[key] =
            if (prev == null) {
                CollapsedEntryLink(row.createdAt, snap, row.isLocalDirty)
            } else {
                val out = simulcastResolveMergedEntryLink(prev.snap, snap, nowMs, true)
                CollapsedEntryLink(
                    createdAt = minOf(prev.createdAt, row.createdAt),
                    snap = out.state,
                    isLocalDirty = prev.isLocalDirty || row.isLocalDirty,
                )
            }
    }
    return collapsed
}

private fun mergeRewrittenEntryLink(
    existing: EntryLinkEntity?,
    firstId: String,
    secondId: String,
    item: CollapsedEntryLink,
    nowMs: Long,
): EntryLinkEntity? =
    if (existing == null) {
        EntryLinkEntity(
            entryAId = firstId,
            entryBId = secondId,
            status = LinkStatus.fromCore(item.snap.status).wireValue,
            origin = EntryLinkOrigin.fromCore(item.snap.origin).wireValue,
            confidence = item.snap.confidence,
            createdAt = item.createdAt,
            updatedAt = item.snap.updatedAt,
            hlc = item.snap.hlc,
            isLocalDirty = item.isLocalDirty,
        )
    } else {
        val outcome =
            simulcastResolveMergedEntryLink(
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
                origin = EntryLinkOrigin.fromCore(outcome.state.origin).wireValue,
                confidence = outcome.state.confidence,
                updatedAt = outcome.state.updatedAt,
                hlc = outcome.state.hlc,
                isLocalDirty = existing.isLocalDirty || item.isLocalDirty,
            )
        }
    }

private data class CollapsedFeedLink(
    val createdAt: String,
    val snap: FfiFeedLinkMergeSnapshot,
    val isLocalDirty: Boolean,
)

private suspend fun RocheDao.rewriteFeedLinksForMergeInTx(
    dupId: String,
    canonId: String,
    nowMs: Long,
) {
    val dupLinks = getFeedLinksInvolvingFeed(dupId)
    if (dupLinks.isEmpty()) return
    deleteFeedLinksInvolvingFeed(dupId)
    val collapsed = collapseRewrittenFeedLinks(dupLinks, dupId, canonId, nowMs)
    val upserts = ArrayList<FeedLinkEntity>(collapsed.size)
    for ((pair, item) in collapsed.entries.sortedBy { "${it.key.first}\u0000${it.key.second}" }) {
        val (firstId, secondId) = pair
        if (!feedExists(firstId) || !feedExists(secondId)) continue
        val existing = getFeedLink(firstId, secondId)
        val merged = mergeRewrittenFeedLink(existing, firstId, secondId, item, nowMs)
        if (merged != null) upserts.add(merged)
    }
    if (upserts.isNotEmpty()) {
        upsertFeedLinks(upserts)
    }
}

private fun collapseRewrittenFeedLinks(
    dupLinks: List<FeedLinkEntity>,
    dupId: String,
    canonId: String,
    nowMs: Long,
): Map<Pair<String, String>, CollapsedFeedLink> {
    val collapsed = HashMap<Pair<String, String>, CollapsedFeedLink>()
    for (row in dupLinks) {
        val rawA = if (row.feedAId == dupId) canonId else row.feedAId
        val rawB = if (row.feedBId == dupId) canonId else row.feedBId
        val pair = simulcastCanonicalLinkPair(rawA, rawB) ?: continue
        val key = pair.firstId to pair.secondId
        val remappedStatic = remapStaticVideoFeedId(row.staticVideoFeedId, dupId, canonId, key)
        val snap = row.copy(staticVideoFeedId = remappedStatic).toFfiMergeSnapshot()
        collapsed[key] = mergeCollapsedFeedLink(collapsed[key], row, snap, key, nowMs)
    }
    return collapsed
}

private fun remapStaticVideoFeedId(
    rawStaticId: String?,
    dupId: String,
    canonId: String,
    pair: Pair<String, String>,
): String? =
    rawStaticId
        ?.let { if (it == dupId) canonId else it }
        ?.takeIf { it == pair.first || it == pair.second }

private fun mergeCollapsedFeedLink(
    prev: CollapsedFeedLink?,
    row: FeedLinkEntity,
    snap: FfiFeedLinkMergeSnapshot,
    pair: Pair<String, String>,
    nowMs: Long,
): CollapsedFeedLink {
    if (prev == null) return CollapsedFeedLink(row.createdAt, snap, row.isLocalDirty)
    val out = simulcastResolveMergedFeedLink(prev.snap, snap, pair.first, pair.second, nowMs, true)
    return CollapsedFeedLink(
        createdAt = minOf(prev.createdAt, row.createdAt),
        snap = out.state,
        isLocalDirty = prev.isLocalDirty || row.isLocalDirty,
    )
}

private fun mergeRewrittenFeedLink(
    existing: FeedLinkEntity?,
    firstId: String,
    secondId: String,
    item: CollapsedFeedLink,
    nowMs: Long,
): FeedLinkEntity? =
    if (existing == null) {
        FeedLinkEntity(
            feedAId = firstId,
            feedBId = secondId,
            status = LinkStatus.fromCore(item.snap.status).wireValue,
            origin = FeedLinkOrigin.fromCore(item.snap.origin).wireValue,
            staticVideoFeedId = item.snap.staticVideoFeedId,
            createdAt = item.createdAt,
            updatedAt = item.snap.updatedAt,
            hlc = item.snap.hlc,
            isLocalDirty = item.isLocalDirty,
        )
    } else {
        val outcome =
            simulcastResolveMergedFeedLink(
                existing = existing.toFfiMergeSnapshot(),
                incoming = item.snap,
                firstFeedId = firstId,
                secondFeedId = secondId,
                nowMs = nowMs,
                localDirty = true,
            )
        if (!outcome.changed && (!item.isLocalDirty || existing.isLocalDirty)) {
            null
        } else {
            existing.copy(
                status = LinkStatus.fromCore(outcome.state.status).wireValue,
                origin = FeedLinkOrigin.fromCore(outcome.state.origin).wireValue,
                staticVideoFeedId = outcome.state.staticVideoFeedId,
                updatedAt = outcome.state.updatedAt,
                hlc = outcome.state.hlc,
                isLocalDirty = existing.isLocalDirty || item.isLocalDirty,
            )
        }
    }

/**
 * Computes the bounded live (non-merged, non-soft-deleted) connected component reachable from
 * [seedIds] across active `'linked'` edges, stopping once [maxVisited] nodes are discovered.
 */
internal suspend fun RocheDao.collectLiveLinkedComponentIds(
    seedIds: Collection<String>,
    maxVisited: Int = simulcastMaxGroupSize().toInt() + 1,
): Set<String> {
    val visited = LinkedHashSet<String>()
    var frontier =
        seedIds.mapNotNullTo(ArrayList()) { raw ->
            raw.trim().takeIf { it.isNotEmpty() && visited.add(it) }
        }
    while (frontier.isNotEmpty() && visited.size < maxVisited) {
        frontier =
            collectNextBfsFrontier(getActiveLiveEntryLinksForEntries(frontier), visited, maxVisited)
    }
    return visited
}

private fun collectNextBfsFrontier(
    edges: List<EntryLinkEntity>,
    visited: MutableSet<String>,
    maxVisited: Int,
): ArrayList<String> {
    val next = ArrayList<String>()
    for (edge in edges) {
        if (visited.size < maxVisited && visited.add(edge.entryAId)) {
            next.add(edge.entryAId)
        }
        if (visited.size < maxVisited && visited.add(edge.entryBId)) {
            next.add(edge.entryBId)
        }
    }
    return next
}

internal suspend fun RocheDao.getLiveLinkedComponentSiblingIds(entryId: String): List<String> {
    val clean = entryId.trim()
    if (clean.isEmpty()) return emptyList()
    val component = collectLiveLinkedComponentIds(listOf(clean))
    return component.asSequence().filter { it != clean }.sorted().toList()
}
