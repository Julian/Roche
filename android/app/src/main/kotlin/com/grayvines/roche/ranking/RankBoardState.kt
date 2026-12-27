package com.grayvines.roche.ranking

import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.model.EntryKind
import uniffi.roche_core.RankDropZone as CoreRankDropZone
import uniffi.roche_core_ffi.rankBoardDropOnto
import uniffi.roche_core_ffi.rankBoardMoveDown
import uniffi.roche_core_ffi.rankBoardMoveUp
import uniffi.roche_core_ffi.rankBoardRows
import uniffi.roche_core_ffi.rankBoardToggleTieAll
import uniffi.roche_core_ffi.rankBoardToggleTieWithAbove

data class RankClusterCandidate(
    val entryId: String,
    val title: String,
    val subtitle: String,
    val thumbnailUrl: String?,
    val mean: Double,
    val variance: Double,
    val selectionPriority: Int = 0,
    val musicLaunchSnapshot: CollectionDrawSnapshot? = null,
    val url: String? = null,
    val kind: EntryKind = EntryKind.ARTICLE,
    val summary: String? = null,
)

internal data class RankBoardState(
    val buckets: List<List<RankClusterCandidate>>,
    val excluded: List<RankClusterCandidate> = emptyList(),
    val manuallyExcludedIds: Set<String> = emptySet(),
) {
    val isEmpty: Boolean
        get() = buckets.isEmpty()

    val size: Int
        get() = buckets.sumOf { it.size }

    val totalCandidateCount: Int
        get() = size + excluded.size

    val isAllTied: Boolean
        get() = buckets.size == 1 && size >= EpRankingEngine.MIN_K

    fun rows(): List<RankBoardRowState> {
        if (buckets.isEmpty()) return emptyList()
        val byId = indexCandidatesById()
        return rankBoardRows(toOrderingGroups()).mapNotNull { row ->
            byId[row.entryId]?.let { candidate ->
                RankBoardRowState(
                    candidate = candidate,
                    flatIndex = row.flatIndex.toInt(),
                    displayRank = row.displayRank.toInt(),
                    isTiedWithAbove = row.isTiedWithAbove,
                    canMoveUp = row.canMoveUp,
                    canMoveDown = row.canMoveDown,
                )
            }
        }
    }

    fun displayRanks(): List<Int> = rows().map { it.displayRank }

    fun toOrderingGroups(): List<List<String>> =
        buckets.filter { it.isNotEmpty() }.map { bucket -> bucket.map { it.entryId } }

    fun canExclude(entryId: String, focusEntryId: String? = null): Boolean =
        size > EpRankingEngine.MIN_K &&
            entryId != focusEntryId &&
            findBucketCoords(buckets, entryId) != null

    fun exclude(entryId: String, focusEntryId: String? = null): RankBoardState {
        if (!canExclude(entryId, focusEntryId)) return this
        val (bIdx, iIdx) = findBucketCoords(buckets, entryId) ?: return this
        val next = buckets.map { it.toMutableList() }.toMutableList()
        val removed = next[bIdx].removeAt(iIdx)
        if (next[bIdx].isEmpty()) {
            next.removeAt(bIdx)
        }
        val nextExcluded =
            if (excluded.any { it.entryId == removed.entryId }) excluded else excluded + removed
        return copy(
            buckets = next,
            excluded = nextExcluded,
            manuallyExcludedIds = manuallyExcludedIds + removed.entryId,
        )
    }

    fun restore(entryId: String): RankBoardState {
        val candidate = excluded.firstOrNull { it.entryId == entryId } ?: return this
        val next = buckets.map { it.toMutableList() }.toMutableList()
        insertCandidateByScore(next, candidate)
        return copy(
            buckets = next,
            excluded = excluded.filterNot { it.entryId == entryId },
            manuallyExcludedIds = manuallyExcludedIds - entryId,
        )
    }

    fun restoreAll(): RankBoardState {
        if (excluded.isEmpty()) return this
        val next = buckets.map { it.toMutableList() }.toMutableList()
        for (candidate in excluded) {
            insertCandidateByScore(next, candidate)
        }
        return copy(
            buckets = next,
            excluded = emptyList(),
            manuallyExcludedIds = emptySet(),
        )
    }

    fun resizeTo(targetK: Int, focusEntryId: String? = null): RankBoardState {
        val clampedTarget = targetK.coerceAtLeast(EpRankingEngine.MIN_K)
        return when {
            clampedTarget < size -> shrinkTo(clampedTarget, focusEntryId)
            clampedTarget > size -> growFromTrimmed(clampedTarget)
            else -> this
        }
    }

    /**
     * Replaces candidate metadata (artwork, title, subtitle, summary, kind) in-place while
     * preserving the user's current bucket ordering, ties, and exclusions.
     */
    fun refreshCandidates(updated: List<RankClusterCandidate>): RankBoardState {
        if (updated.isEmpty()) return this
        val byId = updated.associateBy { it.entryId }
        var changed = false
        val nextBuckets = buckets.map { bucket ->
            bucket.map { cur ->
                val fresh = byId[cur.entryId]
                if (fresh != null && fresh != cur) {
                    changed = true
                    fresh.copy(selectionPriority = cur.selectionPriority)
                } else {
                    cur
                }
            }
        }
        val nextExcluded = excluded.map { cur ->
            val fresh = byId[cur.entryId]
            if (fresh != null && fresh != cur) {
                changed = true
                fresh.copy(selectionPriority = cur.selectionPriority)
            } else {
                cur
            }
        }
        return if (changed) copy(buckets = nextBuckets, excluded = nextExcluded) else this
    }

    private fun shrinkTo(targetK: Int, focusEntryId: String?): RankBoardState {
        val activeFlat = buckets.flatten()
        val removable =
            activeFlat
                .withIndex()
                .filter { (_, c) -> c.entryId != focusEntryId }
                .sortedWith(
                    compareByDescending<IndexedValue<RankClusterCandidate>> {
                            it.value.selectionPriority
                        }
                        .thenByDescending { it.index }
                )
        val dropCount = (size - targetK).coerceAtMost(removable.size)
        if (dropCount <= 0) return this
        val toDrop = removable.take(dropCount).map { it.value }
        val dropIds = toDrop.mapTo(HashSet()) { it.entryId }
        val nextBuckets =
            buckets.map { b -> b.filterNot { it.entryId in dropIds } }.filter { it.isNotEmpty() }
        val nextExcluded =
            excluded + toDrop.filter { c -> excluded.none { it.entryId == c.entryId } }
        return copy(buckets = nextBuckets, excluded = nextExcluded)
    }

    private fun growFromTrimmed(targetK: Int): RankBoardState {
        val trimmed =
            excluded.filter { it.entryId !in manuallyExcludedIds }.sortedBy { it.selectionPriority }
        val addCount = (targetK - size).coerceAtMost(trimmed.size)
        if (addCount <= 0) return this
        val toRestore = trimmed.take(addCount)
        val restoreIds = toRestore.mapTo(HashSet()) { it.entryId }
        val next = buckets.map { it.toMutableList() }.toMutableList()
        for (candidate in toRestore) {
            insertCandidateByScore(next, candidate)
        }
        return copy(
            buckets = next,
            excluded = excluded.filterNot { it.entryId in restoreIds },
        )
    }

    fun moveUp(entryId: String): RankBoardState = transformBuckets { idBuckets ->
        rankBoardMoveUp(idBuckets, entryId)
    }

    fun moveDown(entryId: String): RankBoardState = transformBuckets { idBuckets ->
        rankBoardMoveDown(idBuckets, entryId)
    }

    fun toggleTieWithAbove(entryId: String): RankBoardState = transformBuckets { idBuckets ->
        rankBoardToggleTieWithAbove(idBuckets, entryId)
    }

    fun toggleTieAll(): RankBoardState = transformBuckets(::rankBoardToggleTieAll)

    fun dropOnto(entryId: String, target: RankDropTarget): RankBoardState {
        if (target.bucketIndex !in buckets.indices) return this
        return transformBuckets { idBuckets ->
            rankBoardDropOnto(
                buckets = idBuckets,
                entryId = entryId,
                targetBucketIndex = target.bucketIndex.toUInt(),
                zone = target.zone.toCore(),
            )
        }
    }

    private fun indexCandidatesById(): Map<String, RankClusterCandidate> {
        val byId = HashMap<String, RankClusterCandidate>(size)
        for (bucket in buckets) {
            for (candidate in bucket) {
                byId[candidate.entryId] = candidate
            }
        }
        return byId
    }

    private fun transformBuckets(
        transform: (List<List<String>>) -> List<List<String>>
    ): RankBoardState {
        if (buckets.isEmpty()) return this
        val byId = indexCandidatesById()
        val idBuckets = toOrderingGroups()
        val nextIdBuckets = transform(idBuckets)
        if (nextIdBuckets == idBuckets) return this
        val nextBuckets = nextIdBuckets.mapNotNull { group ->
            group.mapNotNull(byId::get).takeIf { it.isNotEmpty() }
        }
        return copy(buckets = nextBuckets)
    }

    internal companion object {
        fun fromCandidates(
            items: List<RankClusterCandidate>,
            tiedWithAboveIds: Set<String> = emptySet(),
        ): RankBoardState {
            if (items.isEmpty()) return RankBoardState(emptyList())
            val buckets = mutableListOf<MutableList<RankClusterCandidate>>()
            items.forEachIndexed { idx, item ->
                if (idx == 0 || item.entryId !in tiedWithAboveIds) {
                    buckets.add(mutableListOf(item))
                } else {
                    buckets.last().add(item)
                }
            }
            return RankBoardState(buckets)
        }
    }
}

internal enum class RankDropZone {
    BEFORE,
    TIE,
    AFTER;

    fun toCore(): CoreRankDropZone =
        when (this) {
            BEFORE -> CoreRankDropZone.BEFORE
            TIE -> CoreRankDropZone.TIE
            AFTER -> CoreRankDropZone.AFTER
        }
}

internal data class RankDropTarget(
    val bucketIndex: Int,
    val zone: RankDropZone,
)

internal fun insertCandidateByScore(
    buckets: MutableList<MutableList<RankClusterCandidate>>,
    candidate: RankClusterCandidate,
) {
    val insertIdx = buckets.indexOfFirst { bucket ->
        val head = bucket.firstOrNull()
        head != null && shouldInsertBefore(candidate, head)
    }
    if (insertIdx >= 0) {
        buckets.add(insertIdx, mutableListOf(candidate))
    } else {
        buckets.add(mutableListOf(candidate))
    }
}

private fun shouldInsertBefore(
    candidate: RankClusterCandidate,
    head: RankClusterCandidate,
): Boolean =
    candidate.mean > head.mean || candidate.mean == head.mean && candidate.entryId < head.entryId

internal fun resolveRankDropTarget(
    pointerY: Float,
    sourceBucketIndex: Int,
    bucketBounds: List<Pair<Float, Float>>,
): RankDropTarget? =
    when {
        bucketBounds.isEmpty() -> null
        pointerY < bucketBounds.first().first -> RankDropTarget(0, RankDropZone.BEFORE)
        pointerY > bucketBounds.last().second ->
            RankDropTarget(bucketBounds.lastIndex, RankDropZone.AFTER)
        else -> resolveInteriorDropTarget(pointerY, sourceBucketIndex, bucketBounds)
    }

private fun resolveInteriorDropTarget(
    pointerY: Float,
    sourceBucketIndex: Int,
    bucketBounds: List<Pair<Float, Float>>,
): RankDropTarget {
    val hitIndex = bucketBounds.indexOfFirst { (top, bottom) -> pointerY in top..bottom }
    if (hitIndex >= 0) {
        return resolveZoneWithinBucket(
            pointerY,
            hitIndex,
            sourceBucketIndex,
            bucketBounds[hitIndex],
        )
    }
    val nextIndex = bucketBounds.indexOfFirst { (top, _) -> pointerY < top }.coerceAtLeast(1)
    val midpoint =
        (bucketBounds[nextIndex - 1].second + bucketBounds[nextIndex].first) * DROP_MIDPOINT
    return if (pointerY < midpoint) {
        RankDropTarget(nextIndex - 1, RankDropZone.AFTER)
    } else {
        RankDropTarget(nextIndex, RankDropZone.BEFORE)
    }
}

private fun resolveZoneWithinBucket(
    pointerY: Float,
    bucketIndex: Int,
    sourceBucketIndex: Int,
    bounds: Pair<Float, Float>,
): RankDropTarget {
    val height = (bounds.second - bounds.first).coerceAtLeast(1f)
    val frac = ((pointerY - bounds.first) / height).coerceIn(0f, 1f)
    val canTie = bucketIndex != sourceBucketIndex
    val zone =
        when {
            frac < DROP_EDGE_THRESHOLD -> RankDropZone.BEFORE
            frac > 1f - DROP_EDGE_THRESHOLD -> RankDropZone.AFTER
            canTie -> RankDropZone.TIE
            frac < DROP_MIDPOINT -> RankDropZone.BEFORE
            else -> RankDropZone.AFTER
        }
    return RankDropTarget(bucketIndex, zone)
}

private const val DROP_EDGE_THRESHOLD = 0.33f
private const val DROP_MIDPOINT = 0.5f

internal data class RankBoardRowState(
    val candidate: RankClusterCandidate,
    val flatIndex: Int,
    val displayRank: Int,
    val isTiedWithAbove: Boolean,
    val canMoveUp: Boolean,
    val canMoveDown: Boolean,
)

internal fun findBucketCoords(
    buckets: List<List<RankClusterCandidate>>,
    entryId: String,
): Pair<Int, Int>? {
    var coords: Pair<Int, Int>? = null
    for ((bIdx, bucket) in buckets.withIndex()) {
        val iIdx = bucket.indexOfFirst { it.entryId == entryId }
        if (iIdx >= 0) {
            coords = bIdx to iIdx
            break
        }
    }
    return coords
}
