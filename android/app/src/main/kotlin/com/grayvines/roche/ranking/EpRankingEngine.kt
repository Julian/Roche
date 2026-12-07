@file:Suppress("MagicNumber", "TooManyFunctions")

package com.grayvines.roche.ranking

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

object EpRankingEngine {
    const val EP_SOLVER_VERSION: Int = 1
    const val PRIOR_ALPHA: Double = 1.0
    const val COLD_START_VARIANCE: Double = 1.0 / PRIOR_ALPHA
    const val MIN_K: Int = 2
    const val MAX_K_DEFAULT: Int = 5
    const val MAX_COMPARISON_WIDTH: Int = 64
    const val MIN_CONFUSABILITY: Double = 0.15
    const val RANDOM_SEED_EVERY: Int = 5
    const val N_QUANTILES: Int = 5
    val TIER_LETTERS: CharArray = charArrayOf('D', 'C', 'B', 'A', 'S')
    const val MEAN_TIE_EPSILON: Double = 1e-5

    private const val ZERO_MEAN_SNAP: Double = 1e-12
    private const val DEFAULT_MAX_ITER: Int = 100
    private val MACHINE_EPSILON: Double = Math.ulp(1.0)

    data class Score(
        val mean: Double = 0.0,
        val variance: Double = COLD_START_VARIANCE,
    )

    data class SelectedCluster(
        val orderedIds: List<String>,
        val priorityIds: List<String>,
    )

    data class EpComponent(
        val items: List<String>,
        val pairs: List<Pair<Int, Int>>,
    )

    fun tierLabel(quantile: Int): Char =
        if (quantile in 0 until N_QUANTILES) TIER_LETTERS[quantile] else 'S'

    fun validateOrdering(ordering: List<List<String>>): Result<Unit> {
        val errorMsg = findOrderingValidationError(ordering)
        return if (errorMsg != null) {
            Result.failure(IllegalArgumentException(errorMsg))
        } else {
            Result.success(Unit)
        }
    }

    private fun findOrderingValidationError(ordering: List<List<String>>): String? {
        if (ordering.any { it.isEmpty() }) return "tie groups must be non-empty"
        val seen = HashSet<String>()
        var duplicateOrBlank: String? = null
        var total = 0
        for (rawId in ordering.flatten()) {
            val trimmed = rawId.trim()
            val entryError =
                when {
                    trimmed.isEmpty() -> "entry IDs in ordering cannot be empty"
                    !seen.add(trimmed) -> "ordering must not repeat entry ID '$trimmed'"
                    else -> null
                }
            total += 1
            val stepError =
                entryError
                    ?: if (total > MAX_COMPARISON_WIDTH) {
                        "a comparison cannot include more than $MAX_COMPARISON_WIDTH entries"
                    } else {
                        null
                    }
            if (stepError != null) {
                duplicateOrBlank = stepError
                break
            }
        }
        return duplicateOrBlank
            ?: if (total < MIN_K) "a comparison needs at least $MIN_K entries" else null
    }

    fun toPairs(ordering: List<List<String>>): List<Pair<String, String>> {
        val pairs = ArrayList<Pair<String, String>>()
        appendStrictPairs(ordering, pairs)
        appendTiePairs(ordering, pairs)
        return pairs
    }

    private fun appendStrictPairs(
        ordering: List<List<String>>,
        pairs: MutableList<Pair<String, String>>,
    ) {
        for (gi in ordering.indices) {
            val winners = ordering[gi]
            for (lj in gi + 1 until ordering.size) {
                appendCrossGroupPairs(winners, ordering[lj], pairs)
            }
        }
    }

    private fun appendCrossGroupPairs(
        winners: List<String>,
        losers: List<String>,
        pairs: MutableList<Pair<String, String>>,
    ) {
        for (w in winners) {
            for (l in losers) {
                if (w != l) pairs.add(w to l)
            }
        }
    }

    private fun appendTiePairs(
        ordering: List<List<String>>,
        pairs: MutableList<Pair<String, String>>,
    ) {
        for (group in ordering) {
            appendIntraGroupTiePairs(group, pairs)
        }
    }

    private fun appendIntraGroupTiePairs(
        group: List<String>,
        pairs: MutableList<Pair<String, String>>,
    ) {
        for (i in group.indices) {
            val a = group[i]
            for (j in i + 1 until group.size) {
                val b = group[j]
                if (a != b) {
                    pairs.add(a to b)
                    pairs.add(b to a)
                }
            }
        }
    }

    fun extractEpComponents(
        itemIds: List<String>,
        orderings: List<List<List<String>>>,
    ): List<EpComponent> {
        val rawPairs =
            if (itemIds.isEmpty() || orderings.isEmpty()) {
                emptyList()
            } else {
                orderings
                    .filter { ord -> ord.sumOf { it.size } <= MAX_COMPARISON_WIDTH }
                    .flatMap(::toPairs)
            }
        if (rawPairs.isEmpty()) return emptyList()
        val (compItems, nodeLoc) = collectTargetComponents(itemIds, buildAdjacency(rawPairs))
        if (compItems.isEmpty()) return emptyList()
        val compPairs = partitionPairsByComponent(rawPairs, nodeLoc, compItems.size)
        return compItems.indices.mapNotNull { idx ->
            val pairs = compPairs[idx]
            if (pairs.isEmpty()) null else EpComponent(items = compItems[idx], pairs = pairs)
        }
    }

    private fun collectTargetComponents(
        itemIds: List<String>,
        adj: Map<String, List<String>>,
    ): Pair<List<List<String>>, Map<String, Long>> {
        val visited = HashSet<String>()
        val compItems = ArrayList<List<String>>()
        val nodeLoc = HashMap<String, Long>()
        for (seed in itemIds.toHashSet().sorted()) {
            if (seed !in visited && seed in adj) {
                val comp = collectConnectedComponent(seed, adj, visited)
                val compIdx = compItems.size
                comp.forEachIndexed { localIdx, id ->
                    nodeLoc[id] = compIdx.toLong() shl 32 or (localIdx.toLong() and 0xFFFF_FFFFL)
                }
                compItems.add(comp)
            }
        }
        return compItems to nodeLoc
    }

    private fun partitionPairsByComponent(
        rawPairs: List<Pair<String, String>>,
        nodeLoc: Map<String, Long>,
        compCount: Int,
    ): List<List<Pair<Int, Int>>> {
        val compPairs = List(compCount) { ArrayList<Pair<Int, Int>>() }
        for ((w, l) in rawPairs) {
            val wLoc = nodeLoc[w]
            val lLoc = nodeLoc[l]
            if (wLoc != null && lLoc != null) {
                appendIfSameComponent(compPairs, wLoc, lLoc)
            }
        }
        return compPairs
    }

    private fun appendIfSameComponent(
        compPairs: List<MutableList<Pair<Int, Int>>>,
        wLoc: Long,
        lLoc: Long,
    ) {
        val wComp = (wLoc ushr 32).toInt()
        val lComp = (lLoc ushr 32).toInt()
        val wIdx = wLoc.toInt()
        val lIdx = lLoc.toInt()
        if (wComp == lComp && wIdx != lIdx) {
            compPairs[wComp].add(wIdx to lIdx)
        }
    }

    fun solveEpComponent(component: EpComponent): List<Score>? {
        val n = component.items.size
        val invalid =
            n == 0 ||
                component.pairs.isEmpty() ||
                component.pairs.any { (a, b) -> a == b || a < 0 || b < 0 || a >= n || b >= n }
        if (invalid) return null
        val solved =
            EpGaussianMath.epPairwiseComponent(n, component.pairs, PRIOR_ALPHA, DEFAULT_MAX_ITER)
                ?: return null
        val (means, variances) = solved
        return List(n) { i ->
            val cleanMean = if (abs(means[i]) < ZERO_MEAN_SNAP) 0.0 else means[i]
            Score(mean = cleanMean, variance = variances[i])
        }
    }

    fun inferScores(
        itemIds: List<String>,
        orderings: List<List<List<String>>>,
    ): Map<String, Score> {
        val scores = LinkedHashMap<String, Score>(itemIds.size)
        for (id in itemIds) {
            scores[id] = Score()
        }
        val targetSet = itemIds.toHashSet()
        for (component in extractEpComponents(itemIds, orderings)) {
            val solved = solveEpComponent(component) ?: continue
            for (i in component.items.indices) {
                val id = component.items[i]
                if (id in targetSet) {
                    scores[id] = solved[i]
                }
            }
        }
        return scores
    }

    private fun buildAdjacency(rawPairs: List<Pair<String, String>>): Map<String, List<String>> {
        val adj = HashMap<String, MutableList<String>>()
        for ((w, l) in rawPairs) {
            adj.getOrPut(w) { ArrayList() }.add(l)
            adj.getOrPut(l) { ArrayList() }.add(w)
        }
        return adj
    }

    private fun collectConnectedComponent(
        seed: String,
        adj: Map<String, List<String>>,
        visited: MutableSet<String>,
    ): List<String> {
        val comp = ArrayList<String>()
        val stack = ArrayDeque<String>()
        stack.addLast(seed)
        visited.add(seed)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            comp.add(cur)
            for (nb in adj[cur].orEmpty()) {
                if (visited.add(nb)) {
                    stack.addLast(nb)
                }
            }
        }
        comp.sort()
        return comp
    }

    fun confusability(a: Score, b: Score): Double {
        val diffVar = a.variance + b.variance
        if (diffVar <= 0.0) {
            return if (abs(a.mean - b.mean) <= MACHINE_EPSILON) 0.5 else 0.0
        }
        val z = abs(a.mean - b.mean) / sqrt(diffVar)
        return 0.5 * EpGaussianMath.codyErfc(z / EpGaussianMath.SQRT2)
    }

    fun codyErfc(x: Double): Double = EpGaussianMath.codyErfc(x)

    @Suppress("LongParameterList")
    fun selectCluster(
        scores: Map<String, Score>,
        itemIds: List<String>,
        maxK: Int = MAX_K_DEFAULT,
        forceRandomSeed: Boolean = false,
        seedPool: Collection<String>? = null,
        random: Random = Random.Default,
    ): List<String> =
        selectClusterPrioritized(
                scores = scores,
                itemIds = itemIds,
                maxK = maxK,
                forceRandomSeed = forceRandomSeed,
                seedPool = seedPool,
                random = random,
            )
            .orderedIds

    @Suppress("LongParameterList")
    fun selectClusterPrioritized(
        scores: Map<String, Score>,
        itemIds: List<String>,
        maxK: Int = MAX_K_DEFAULT,
        forceRandomSeed: Boolean = false,
        seedPool: Collection<String>? = null,
        random: Random = Random.Default,
        minConfusability: Double = MIN_CONFUSABILITY,
        unrestrictedRandomSeed: Boolean = false,
    ): SelectedCluster {
        val cap = max(maxK, MIN_K)
        val candidates = resolveSeedCandidates(itemIds, seedPool)
        if (candidates.isEmpty()) return SelectedCluster(emptyList(), emptyList())

        val seedId =
            pickSeedCandidate(
                candidates = candidates,
                scores = scores,
                cap = cap,
                forceRandomSeed = forceRandomSeed,
                random = random,
                unrestrictedRandomSeed = unrestrictedRandomSeed,
            )
        val seedScore = scores[seedId] ?: Score()
        val neighbors =
            itemIds
                .filter { it != seedId }
                .map { id ->
                    val candScore = scores[id] ?: Score()
                    Triple(confusability(seedScore, candScore), random.nextDouble(), id)
                }
                .sortedWith { a, b ->
                    val c0 = b.first.compareTo(a.first)
                    if (c0 != 0) c0 else b.second.compareTo(a.second)
                }

        val priorityIds = ArrayList<String>(cap)
        priorityIds.add(seedId)
        for ((conf, _, candId) in neighbors) {
            if (priorityIds.size >= cap || conf < minConfusability) break
            priorityIds.add(candId)
        }
        val orderedIds = priorityIds.sortedWith { a, b ->
            val ma = (scores[a] ?: Score()).mean
            val mb = (scores[b] ?: Score()).mean
            val cmp = mb.compareTo(ma)
            if (cmp != 0) cmp else a.compareTo(b)
        }
        return SelectedCluster(orderedIds = orderedIds, priorityIds = priorityIds)
    }

    private fun resolveSeedCandidates(
        itemIds: List<String>,
        seedPool: Collection<String>?,
    ): List<String> {
        if (itemIds.isEmpty()) return emptyList()
        val pool = seedPool ?: return itemIds
        val poolSet = pool.toHashSet()
        return itemIds.filter { it in poolSet }
    }

    @Suppress("LongParameterList")
    private fun pickSeedCandidate(
        candidates: List<String>,
        scores: Map<String, Score>,
        cap: Int,
        forceRandomSeed: Boolean,
        random: Random,
        unrestrictedRandomSeed: Boolean = false,
    ): String {
        if (forceRandomSeed) {
            return if (unrestrictedRandomSeed) {
                candidates[random.nextInt(candidates.size)]
            } else {
                val ranked =
                    candidates
                        .map { id ->
                            val variance = (scores[id] ?: Score()).variance
                            Triple(variance, random.nextDouble(), id)
                        }
                        .sortedWith { a, b ->
                            val c0 = b.first.compareTo(a.first)
                            if (c0 != 0) c0 else b.second.compareTo(a.second)
                        }
                        .take(max(cap, MAX_K_DEFAULT))
                ranked[random.nextInt(ranked.size)].third
            }
        }
        var bestVar = Double.NEGATIVE_INFINITY
        var bestTie = Double.NEGATIVE_INFINITY
        var bestId = candidates.first()
        for (id in candidates) {
            val variance = (scores[id] ?: Score()).variance
            val tie = random.nextDouble()
            val better = variance > bestVar || variance == bestVar && tie > bestTie
            if (better) {
                bestVar = variance
                bestTie = tie
                bestId = id
            }
        }
        return bestId
    }

    fun rescaleToQuantiles(
        scores: Map<String, Score>,
        nQuantiles: Int = N_QUANTILES,
    ): Map<String, Int> {
        if (scores.isEmpty() || nQuantiles <= 0) return emptyMap()
        val sortedIds =
            scores.keys.sortedWith { a, b ->
                val ma = scores.getValue(a).mean
                val mb = scores.getValue(b).mean
                val cmp = ma.compareTo(mb)
                if (cmp != 0) cmp else a.compareTo(b)
            }
        val n = sortedIds.size
        if (n == 1) {
            return mapOf(sortedIds[0] to nQuantiles - 1)
        }
        val buckets = LinkedHashMap<String, Int>(n)
        var i = 0
        while (i < n) {
            val baseMean = scores.getValue(sortedIds[i]).mean
            var j = i + 1
            while (
                j < n && abs(scores.getValue(sortedIds[j]).mean - baseMean) <= MEAN_TIE_EPSILON
            ) {
                j += 1
            }
            val midpoint = (i + j - 1).toDouble() / 2.0
            val rawBucket = floor(midpoint / (n - 1).toDouble() * nQuantiles.toDouble()).toInt()
            val bucket = min(rawBucket, nQuantiles - 1).coerceAtLeast(0)
            for (k in i until j) {
                buckets[sortedIds[k]] = bucket
            }
            i = j
        }
        return buckets
    }

    fun rankIdsByScore(
        itemIds: List<String>,
        scores: Map<String, Score>,
    ): List<String> = itemIds.sortedWith { a, b ->
        val ma = (scores[a] ?: Score()).mean
        val mb = (scores[b] ?: Score()).mean
        val cmp = mb.compareTo(ma)
        if (cmp != 0) cmp else a.compareTo(b)
    }

    fun displayScoreOutOfTen(mean: Double, minMean: Double, maxMean: Double): Double {
        val span = maxMean - minMean
        return if (span <= MEAN_TIE_EPSILON) {
            5.0
        } else {
            ((mean - minMean) / span * 10.0).coerceIn(0.0, 10.0)
        }
    }
}
