package com.grayvines.roche.ui.ranking

import com.grayvines.roche.data.catalog.RankCandidatePoolSnapshot
import com.grayvines.roche.ranking.EpRankingEngine
import kotlin.math.abs
import kotlin.math.sqrt

internal data class UnblockedClusterRequest(
    val snapshot: RankCandidatePoolSnapshot,
    val desiredK: Int,
    val baseExcluded: Set<String>,
    val softAvoidIds: Set<String> = emptySet(),
    val skippedClusters: List<Set<String>> = emptyList(),
    val judgedClusters: List<Set<String>> = emptyList(),
    val allowJudgedFallback: Boolean = false,
    val requireMinConfusability: Boolean = false,
)

internal fun isClusterSkipped(
    ids: Collection<String>,
    skippedClusters: List<Set<String>>,
): Boolean {
    if (ids.isEmpty() || skippedClusters.isEmpty()) return false
    val idSet = if (ids is Set<String>) ids else ids.toHashSet()
    return skippedClusters.any { it.size == idSet.size && it == idSet }
}

internal fun isClusterJudged(
    ids: Collection<String>,
    judgedClusters: List<Set<String>>,
): Boolean = ids.isNotEmpty() && judgedClusters.any { prev -> prev.containsAll(ids) }

internal fun isClusterBlocked(
    ids: Collection<String>,
    judgedClusters: List<Set<String>>,
    skippedClusters: List<Set<String>>,
): Boolean = isClusterJudged(ids, judgedClusters) || isClusterSkipped(ids, skippedClusters)

internal fun collectBlockedPairOpponentsForFocus(
    focusId: String,
    judgedClusters: List<Set<String>>,
    skippedClusters: List<Set<String>>,
): Set<String> {
    val blocked = LinkedHashSet<String>()
    judgedClusters.forEach { cluster -> addOtherClusterMembers(cluster, focusId, blocked) }
    skippedClusters
        .filter { it.size == EpRankingEngine.MIN_K }
        .forEach { cluster -> addOtherClusterMembers(cluster, focusId, blocked) }
    return blocked
}

private fun addOtherClusterMembers(
    cluster: Set<String>,
    focusId: String,
    out: MutableSet<String>,
) {
    if (focusId in cluster) {
        cluster.filterTo(out) { it != focusId }
    }
}

private class BlockedClusterMatcher(
    private val skippedClusters: List<Set<String>>,
    private val judgedClusters: List<Set<String>>,
    private val blockJudged: Boolean,
) {
    private val blockedPairs: HashSet<Pair<String, String>> = buildBlockedPairs()

    private fun buildBlockedPairs(): HashSet<Pair<String, String>> {
        val pairs = HashSet<Pair<String, String>>()
        for (cluster in skippedClusters) {
            if (cluster.size == EpRankingEngine.MIN_K) {
                addAllPairs(cluster, pairs)
            }
        }
        if (blockJudged) {
            for (cluster in judgedClusters) {
                if (cluster.size >= EpRankingEngine.MIN_K) {
                    addAllPairs(cluster, pairs)
                }
            }
        }
        return pairs
    }

    private fun addAllPairs(cluster: Set<String>, out: MutableSet<Pair<String, String>>) {
        val list = cluster.toList()
        for (i in list.indices) {
            for (j in i + 1 until list.size) {
                out.add(canonicalPair(list[i], list[j]))
            }
        }
    }

    fun isPairBlocked(a: String, b: String): Boolean = canonicalPair(a, b) in blockedPairs

    fun isSetBlocked(ids: Set<String>): Boolean =
        isClusterSkipped(ids, skippedClusters) ||
            blockJudged && isClusterJudged(ids, judgedClusters)

    private fun canonicalPair(a: String, b: String): Pair<String, String> =
        if (a <= b) a to b else b to a
}

private data class MeanSortedEntry(
    val eligibleIdx: Int,
    val mean: Double,
    val variance: Double,
)

private data class PeerNeighbor(
    val eligibleIdx: Int,
    val avoided: Boolean,
    val gap: Double,
)

private class MeanNeighborIndex(
    val eligible: List<String>,
    private val scores: Map<String, EpRankingEngine.Score>,
) {
    private val meanSorted: List<MeanSortedEntry>
    private val meanPos: IntArray
    private val maxVariance: Double

    init {
        val entries = ArrayList<MeanSortedEntry>(eligible.size)
        var maxVar = 0.0
        for (i in eligible.indices) {
            val s = scoreOf(scores, eligible[i])
            if (s.mean.isFinite() && s.variance.isFinite()) {
                val v = s.variance.coerceAtLeast(0.0)
                entries.add(MeanSortedEntry(i, s.mean, v))
                if (v > maxVar) maxVar = v
            }
        }
        entries.sortWith(compareBy<MeanSortedEntry> { it.mean }.thenBy { eligible[it.eligibleIdx] })
        meanSorted = entries
        meanPos = IntArray(eligible.size) { -1 }
        for (pos in meanSorted.indices) {
            meanPos[meanSorted[pos].eligibleIdx] = pos
        }
        maxVariance = maxVar
    }

    fun nearestPeers(
        seedIdx: Int,
        softAvoidIds: Set<String>,
        requireMinConf: Boolean,
        maxPeers: Int,
    ): List<PeerNeighbor> {
        val center = meanPos[seedIdx]
        if (center < 0) return emptyList()
        val seedId = eligible[seedIdx]
        val seedScore = scoreOf(scores, seedId)
        val maxDiff =
            if (requireMinConf) {
                MIN_CONFUSABILITY_Z_THRESHOLD *
                    sqrt(seedScore.variance.coerceAtLeast(0.0) + maxVariance) + MEAN_BOUND_EPSILON
            } else {
                Double.POSITIVE_INFINITY
            }
        val collected =
            expandNeighborsAroundCenter(
                center = center,
                seedId = seedId,
                seedScore = seedScore,
                maxDiff = maxDiff,
                softAvoidIds = softAvoidIds,
                requireMinConf = requireMinConf,
                maxPeers = maxPeers,
            )
        collected.sortWith(
            compareBy<PeerNeighbor> { it.avoided }
                .thenBy { it.gap }
                .thenBy { eligible[it.eligibleIdx] }
        )
        return if (collected.size > maxPeers) collected.subList(0, maxPeers) else collected
    }

    private class RadialCursor(
        var left: Int,
        var right: Int,
        var scanned: Int = 0,
        val nonAvoidedGaps: ArrayList<Double> = ArrayList(),
    )

    private fun expandNeighborsAroundCenter(
        center: Int,
        seedId: String,
        seedScore: EpRankingEngine.Score,
        maxDiff: Double,
        softAvoidIds: Set<String>,
        requireMinConf: Boolean,
        maxPeers: Int,
    ): ArrayList<PeerNeighbor> {
        val peers = ArrayList<PeerNeighbor>(maxPeers.coerceAtMost(MAX_COMBINATION_POOL))
        val cursor = RadialCursor(left = center, right = center + 1)
        val denomFloor = sqrt(seedScore.variance.coerceAtLeast(0.0) + maxVariance)
        val scanCap = if (requireMinConf) Int.MAX_VALUE else maxPeers * RELAXED_SCAN_MULTIPLIER
        while (
            canExpandCursor(
                cursor = cursor,
                scanCap = scanCap,
                requireMinConf = requireMinConf,
                collectedCount = peers.size,
                maxPeers = maxPeers,
                seedMean = seedScore.mean,
                denomFloor = denomFloor,
            )
        ) {
            stepRadialCursor(
                cursor = cursor,
                seedId = seedId,
                seedScore = seedScore,
                maxDiff = maxDiff,
                softAvoidIds = softAvoidIds,
                requireMinConf = requireMinConf,
                maxPeers = maxPeers,
                out = peers,
            )
        }
        return peers
    }

    private fun canExpandCursor(
        cursor: RadialCursor,
        scanCap: Int,
        requireMinConf: Boolean,
        collectedCount: Int,
        maxPeers: Int,
        seedMean: Double,
        denomFloor: Double,
    ): Boolean {
        val hasMore = cursor.left > 0 || cursor.right < meanSorted.size
        val underPeerLimit = requireMinConf || collectedCount < maxPeers
        val radialPruned =
            hasMore &&
                maxPeers > 0 &&
                cursor.nonAvoidedGaps.size >= maxPeers &&
                isRadialLowerBoundPruned(cursor, seedMean, denomFloor)
        return hasMore && cursor.scanned < scanCap && underPeerLimit && !radialPruned
    }

    private fun isRadialLowerBoundPruned(
        cursor: RadialCursor,
        seedMean: Double,
        denomFloor: Double,
    ): Boolean {
        val kthGap = cursor.nonAvoidedGaps.last()
        if (kthGap <= 0.0) return true
        val takeLeft = shouldTakeLeft(cursor.left, cursor.right, seedMean)
        val nextDiff =
            if (takeLeft) {
                abs(seedMean - meanSorted[cursor.left - 1].mean)
            } else {
                abs(meanSorted[cursor.right].mean - seedMean)
            }
        val lowerBound =
            when {
                denomFloor > 0.0 -> nextDiff / denomFloor
                nextDiff == 0.0 -> 0.0
                else -> Double.POSITIVE_INFINITY
            }
        return lowerBound > kthGap
    }

    private fun stepRadialCursor(
        cursor: RadialCursor,
        seedId: String,
        seedScore: EpRankingEngine.Score,
        maxDiff: Double,
        softAvoidIds: Set<String>,
        requireMinConf: Boolean,
        maxPeers: Int,
        out: MutableList<PeerNeighbor>,
    ) {
        val takeLeft = shouldTakeLeft(cursor.left, cursor.right, seedScore.mean)
        val entry = if (takeLeft) meanSorted[--cursor.left] else meanSorted[cursor.right++]
        if (abs(entry.mean - seedScore.mean) > maxDiff) {
            if (takeLeft) cursor.left = 0 else cursor.right = meanSorted.size
        } else {
            cursor.scanned += 1
            maybeAddPeer(
                entry = entry,
                seedId = seedId,
                seedScore = seedScore,
                softAvoidIds = softAvoidIds,
                requireMinConf = requireMinConf,
                maxPeers = maxPeers,
                nonAvoidedGaps = cursor.nonAvoidedGaps,
                out = out,
            )
        }
    }

    private fun shouldTakeLeft(left: Int, right: Int, seedMean: Double): Boolean =
        when {
            left <= 0 -> false
            right >= meanSorted.size -> true
            else ->
                abs(seedMean - meanSorted[left - 1].mean) <= abs(meanSorted[right].mean - seedMean)
        }

    private fun maybeAddPeer(
        entry: MeanSortedEntry,
        seedId: String,
        seedScore: EpRankingEngine.Score,
        softAvoidIds: Set<String>,
        requireMinConf: Boolean,
        maxPeers: Int,
        nonAvoidedGaps: ArrayList<Double>,
        out: MutableList<PeerNeighbor>,
    ) {
        val candId = eligible[entry.eligibleIdx]
        if (candId == seedId) return
        val gap = standardizedGap(seedScore, scoreOf(scores, candId))
        if (requireMinConf && gap > MIN_CONFUSABILITY_Z_THRESHOLD) return
        val avoided = candId in softAvoidIds
        out.add(PeerNeighbor(entry.eligibleIdx, avoided, gap))
        if (!avoided && maxPeers > 0) {
            recordBoundedNonAvoidedGap(nonAvoidedGaps, gap, maxPeers)
        }
    }

    private fun recordBoundedNonAvoidedGap(
        gaps: ArrayList<Double>,
        gap: Double,
        maxPeers: Int,
    ) {
        var idx = gaps.size
        while (idx > 0 && gaps[idx - 1] > gap) {
            idx -= 1
        }
        if (gaps.size < maxPeers) {
            gaps.add(idx, gap)
        } else if (idx < maxPeers) {
            gaps.removeAt(gaps.lastIndex)
            gaps.add(idx, gap)
        }
    }

    companion object {
        private const val MEAN_BOUND_EPSILON = 1e-9
        private const val RELAXED_SCAN_MULTIPLIER = 4
        private const val MAX_COMBINATION_POOL = 20
        private const val MIN_CONFUSABILITY_Z_THRESHOLD = 1.0364333894937898
    }
}

/**
 * Deterministic confusability-aware fallback selector used when stochastic EP retries collide with
 * already-skipped or already-judged clusters in the active session.
 *
 * Uses radial mean-sorted window expansion so strict confusable fallback scans all eligible items
 * in O(N log N) without blind spots or pair-allocation storms, and never re-shows a skipped pair.
 */
internal object RankUnblockedClusterFallback {
    // Standard normal quantile z such that 1 - Phi(z) == 0.15 == EpRankingEngine.MIN_CONFUSABILITY.
    private const val MIN_CONFUSABILITY_Z_THRESHOLD = 1.0364333894937898
    private const val MAX_RELAXED_PAIR_SEEDS = 64
    private const val MAX_COMBINATION_POOL = 20
    private const val MAX_NEIGHBORHOOD_PEERS = 16
    private const val MAX_COMBINATION_CHECKS = 512

    fun findUnblocked(req: UnblockedClusterRequest): EpRankingEngine.SelectedCluster? {
        val focusId = req.snapshot.resolvedFocusId
        val eligible =
            req.snapshot.memberIds
                .filter { id -> id == focusId || id !in req.baseExcluded }
                .distinct()
        val targetK = req.desiredK.coerceAtMost(eligible.size)
        if (targetK < EpRankingEngine.MIN_K) return null

        val fresh = findWithPolicy(req, eligible, focusId, targetK, blockJudged = true)
        if (fresh != null || !req.allowJudgedFallback) return fresh
        return findWithPolicy(req, eligible, focusId, targetK, blockJudged = false)
    }

    private fun findWithPolicy(
        req: UnblockedClusterRequest,
        eligible: List<String>,
        focusId: String?,
        targetK: Int,
        blockJudged: Boolean,
    ): EpRankingEngine.SelectedCluster? {
        val matcher = BlockedClusterMatcher(req.skippedClusters, req.judgedClusters, blockJudged)
        return if (focusId != null) {
            findFocusedUnblocked(req, eligible, focusId, targetK, matcher)
        } else {
            findGeneralUnblocked(req, eligible, targetK, matcher)
        }
    }

    private fun findFocusedUnblocked(
        req: UnblockedClusterRequest,
        eligible: List<String>,
        focusId: String,
        targetK: Int,
        matcher: BlockedClusterMatcher,
    ): EpRankingEngine.SelectedCluster? {
        val scores = req.snapshot.scores
        val focusScore = scoreOf(scores, focusId)
        val opponents =
            eligible
                .asSequence()
                .filter { it != focusId }
                .filter { opp ->
                    !req.requireMinConfusability ||
                        standardizedGap(focusScore, scoreOf(scores, opp)) <=
                            MIN_CONFUSABILITY_Z_THRESHOLD
                }
                .sortedWith(
                    compareBy<String> { it in req.softAvoidIds }
                        .thenBy { standardizedGap(focusScore, scoreOf(scores, it)) }
                        .thenBy { it }
                )
                .toList()
        if (opponents.isEmpty()) return null

        val needed = (targetK - 1).coerceAtMost(opponents.size)
        if (needed > 1) {
            val tuple = findFocusedTuple(focusId, opponents, needed, scores, matcher)
            if (tuple != null || !req.requireMinConfusability) return tuple
        }
        val match = opponents.firstOrNull { opp -> !matcher.isPairBlocked(focusId, opp) }
        return match?.let { buildSelectedCluster(listOf(focusId, it), scores) }
    }

    private fun findFocusedTuple(
        focusId: String,
        opponents: List<String>,
        needed: Int,
        scores: Map<String, EpRankingEngine.Score>,
        matcher: BlockedClusterMatcher,
    ): EpRankingEngine.SelectedCluster? {
        val pool = opponents.take(MAX_COMBINATION_POOL)
        val picked =
            findFirstUnblockedCombination(pool, needed) { subset ->
                val full = HashSet<String>(subset.size + 1)
                full.add(focusId)
                full.addAll(subset)
                !matcher.isSetBlocked(full)
            }
        return picked?.let { buildSelectedCluster(listOf(focusId) + it, scores) }
    }

    private fun findGeneralUnblocked(
        req: UnblockedClusterRequest,
        eligible: List<String>,
        targetK: Int,
        matcher: BlockedClusterMatcher,
    ): EpRankingEngine.SelectedCluster? {
        val scores = req.snapshot.scores
        val orderedSeeds =
            eligible.sortedWith(
                compareBy<String> { it in req.softAvoidIds }
                    .thenByDescending { scoreOf(scores, it).variance }
                    .thenBy { it }
            )
        val index = MeanNeighborIndex(orderedSeeds, scores)
        if (targetK == EpRankingEngine.MIN_K) {
            return findGeneralUnblockedPair(req, index, matcher)
        }
        return findGeneralUnblockedTuple(req, index, targetK, matcher)
    }

    private data class ScoredPair(
        val first: String,
        val second: String,
        val avoidCount: Int,
        val gap: Double,
    )

    private class PairSearchState(
        var best: ScoredPair? = null,
        var checks: Int = 0,
    )

    private fun findGeneralUnblockedPair(
        req: UnblockedClusterRequest,
        index: MeanNeighborIndex,
        matcher: BlockedClusterMatcher,
    ): EpRankingEngine.SelectedCluster? {
        val scores = req.snapshot.scores
        val seedLimit = resolveSeedLimit(index.eligible.size, req.requireMinConfusability)
        val state = PairSearchState()
        for (seedIdx in 0 until seedLimit) {
            val seed = index.eligible[seedIdx]
            val seedAvoid = if (seed in req.softAvoidIds) 1 else 0
            val best = state.best
            val optimalReached = best != null && best.avoidCount == 0 && best.gap <= 0.0
            val exhausted =
                optimalReached ||
                    state.checks >= MAX_COMBINATION_CHECKS ||
                    best != null && seedAvoid > best.avoidCount
            if (exhausted) break
            scanPeersForSeed(seedIdx, seed, seedAvoid, req, index, matcher, state)
        }
        val found = state.best
        return when {
            found != null -> buildSelectedCluster(listOf(found.first, found.second), scores)
            req.requireMinConfusability -> null
            else -> sweepRelaxedPair(index.eligible, scores, matcher)
        }
    }

    private fun resolveSeedLimit(eligibleSize: Int, requireMinConf: Boolean): Int =
        if (requireMinConf) eligibleSize else eligibleSize.coerceAtMost(MAX_RELAXED_PAIR_SEEDS)

    private fun scanPeersForSeed(
        seedIdx: Int,
        seed: String,
        seedAvoid: Int,
        req: UnblockedClusterRequest,
        index: MeanNeighborIndex,
        matcher: BlockedClusterMatcher,
        state: PairSearchState,
    ) {
        val peers =
            index.nearestPeers(
                seedIdx = seedIdx,
                softAvoidIds = req.softAvoidIds,
                requireMinConf = req.requireMinConfusability,
                maxPeers = MAX_NEIGHBORHOOD_PEERS,
            )
        for (peer in peers) {
            if (state.checks >= MAX_COMBINATION_CHECKS) break
            val partner = index.eligible[peer.eligibleIdx]
            val avoidCount = seedAvoid + if (peer.avoided) 1 else 0
            if (isBetterPair(state.best, avoidCount, peer.gap)) {
                state.checks += 1
                if (!matcher.isPairBlocked(seed, partner)) {
                    state.best = ScoredPair(seed, partner, avoidCount, peer.gap)
                }
            }
        }
    }

    private fun isBetterPair(current: ScoredPair?, avoidCount: Int, gap: Double): Boolean =
        current == null ||
            avoidCount < current.avoidCount ||
            avoidCount == current.avoidCount && gap < current.gap

    private fun sweepRelaxedPair(
        eligible: List<String>,
        scores: Map<String, EpRankingEngine.Score>,
        matcher: BlockedClusterMatcher,
    ): EpRankingEngine.SelectedCluster? {
        val limit = eligible.size.coerceAtMost(MAX_RELAXED_PAIR_SEEDS)
        var checks = 0
        var matched: Pair<String, String>? = null
        var i = 0
        while (i < limit && matched == null && checks < MAX_COMBINATION_CHECKS) {
            var j = i + 1
            while (j < limit && matched == null && checks < MAX_COMBINATION_CHECKS) {
                checks += 1
                if (!matcher.isPairBlocked(eligible[i], eligible[j])) {
                    matched = eligible[i] to eligible[j]
                }
                j += 1
            }
            i += 1
        }
        return matched?.let { (a, b) -> buildSelectedCluster(listOf(a, b), scores) }
    }

    private fun findGeneralUnblockedTuple(
        req: UnblockedClusterRequest,
        index: MeanNeighborIndex,
        targetK: Int,
        matcher: BlockedClusterMatcher,
    ): EpRankingEngine.SelectedCluster? {
        val scores = req.snapshot.scores
        val neighborhoodMatch = searchNeighborhoodTuple(req, index, targetK, matcher)
        return when {
            neighborhoodMatch != null -> neighborhoodMatch
            req.requireMinConfusability -> findGeneralUnblockedPair(req, index, matcher)
            else -> sweepRelaxedTuple(index.eligible, targetK, scores, matcher)
        }
    }

    private fun sweepRelaxedTuple(
        eligible: List<String>,
        targetK: Int,
        scores: Map<String, EpRankingEngine.Score>,
        matcher: BlockedClusterMatcher,
    ): EpRankingEngine.SelectedCluster? {
        val sweepPool = eligible.take(MAX_COMBINATION_POOL)
        return findFirstUnblockedCombination(sweepPool, targetK) { subset ->
                !matcher.isSetBlocked(subset.toHashSet())
            }
            ?.let { buildSelectedCluster(it, scores) }
    }

    private fun searchNeighborhoodTuple(
        req: UnblockedClusterRequest,
        index: MeanNeighborIndex,
        targetK: Int,
        matcher: BlockedClusterMatcher,
    ): EpRankingEngine.SelectedCluster? {
        val neededPeers = targetK - 1
        val seedLimit = resolveSeedLimit(index.eligible.size, req.requireMinConfusability)
        var remainingChecks = MAX_COMBINATION_CHECKS
        var found: EpRankingEngine.SelectedCluster? = null
        var seedIdx = 0
        while (seedIdx < seedLimit && remainingChecks > 0 && found == null) {
            val seed = index.eligible[seedIdx]
            val peers =
                index.nearestPeers(
                    seedIdx = seedIdx,
                    softAvoidIds = req.softAvoidIds,
                    requireMinConf = req.requireMinConfusability,
                    maxPeers = MAX_NEIGHBORHOOD_PEERS,
                )
            if (peers.size >= neededPeers) {
                val peerIds = peers.map { index.eligible[it.eligibleIdx] }
                val (pickedPeers, used) =
                    findFirstUnblockedCombinationBounded(peerIds, neededPeers, remainingChecks) {
                        sub ->
                        val full = HashSet<String>(sub.size + 1)
                        full.add(seed)
                        full.addAll(sub)
                        !matcher.isSetBlocked(full)
                    }
                remainingChecks -= used
                if (pickedPeers != null) {
                    found = buildSelectedCluster(listOf(seed) + pickedPeers, req.snapshot.scores)
                }
            }
            seedIdx += 1
        }
        return found
    }

    private fun findFirstUnblockedCombination(
        pool: List<String>,
        k: Int,
        predicate: (List<String>) -> Boolean,
    ): List<String>? =
        findFirstUnblockedCombinationBounded(pool, k, MAX_COMBINATION_CHECKS, predicate).first

    private fun findFirstUnblockedCombinationBounded(
        pool: List<String>,
        k: Int,
        maxChecks: Int,
        predicate: (List<String>) -> Boolean,
    ): Pair<List<String>?, Int> {
        val n = pool.size
        if (k <= 0 || k > n || maxChecks <= 0) return null to 0
        val indices = IntArray(k) { it }
        var checks = 0
        while (checks < maxChecks) {
            checks += 1
            val subset = List(k) { i -> pool[indices[i]] }
            if (predicate(subset)) return subset to checks
            if (!advanceCombinationIndices(indices, n, k)) break
        }
        return null to checks
    }

    private fun advanceCombinationIndices(indices: IntArray, n: Int, k: Int): Boolean {
        var pos = k - 1
        while (pos >= 0 && indices[pos] == n - k + pos) {
            pos -= 1
        }
        if (pos < 0) return false
        indices[pos] += 1
        for (i in pos + 1 until k) {
            indices[i] = indices[i - 1] + 1
        }
        return true
    }

    private fun buildSelectedCluster(
        priorityIds: List<String>,
        scores: Map<String, EpRankingEngine.Score>,
    ): EpRankingEngine.SelectedCluster {
        val orderedIds =
            priorityIds.sortedWith(
                compareByDescending<String> { scoreOf(scores, it).mean }.thenBy { it }
            )
        return EpRankingEngine.SelectedCluster(
            orderedIds = orderedIds,
            priorityIds = priorityIds,
            settlementReason = null,
        )
    }
}

internal fun scoreOf(
    scores: Map<String, EpRankingEngine.Score>,
    id: String,
): EpRankingEngine.Score = scores[id] ?: EpRankingEngine.Score()

private fun EpRankingEngine.Score.hasFiniteValues(): Boolean =
    mean.isFinite() && variance.isFinite()

internal fun standardizedGap(a: EpRankingEngine.Score, b: EpRankingEngine.Score): Double {
    if (!a.hasFiniteValues() || !b.hasFiniteValues()) {
        return Double.POSITIVE_INFINITY
    }
    val varA = a.variance.coerceAtLeast(0.0)
    val varB = b.variance.coerceAtLeast(0.0)
    val denom = sqrt(varA + varB)
    return if (denom <= 0.0) {
        if (a.mean == b.mean) 0.0 else Double.POSITIVE_INFINITY
    } else {
        abs(a.mean - b.mean) / denom
    }
}
