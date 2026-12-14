@file:Suppress("MagicNumber")

package com.grayvines.roche.ranking

import kotlin.random.Random
import uniffi.roche_core_ffi.FfiClusterSelectOptions
import uniffi.roche_core_ffi.FfiEpComponent
import uniffi.roche_core_ffi.FfiEpPair
import uniffi.roche_core_ffi.FfiScore
import uniffi.roche_core_ffi.RankingException
import uniffi.roche_core_ffi.rankingConfusability
import uniffi.roche_core_ffi.rankingExtractEpComponents
import uniffi.roche_core_ffi.rankingInferScores
import uniffi.roche_core_ffi.rankingRescaleToQuantiles
import uniffi.roche_core_ffi.rankingRescaleToQuantilesWithUncompared
import uniffi.roche_core_ffi.rankingSelectClusterPrioritized
import uniffi.roche_core_ffi.rankingSolveEpComponent
import uniffi.roche_core_ffi.rankingTierLabel
import uniffi.roche_core_ffi.rankingValidateOrdering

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

    data class QuantilesWithUncompared(
        val compared: Map<String, Int>,
        val uncompared: Int?,
    )

    private val cachedTierLabels: CharArray by lazy {
        CharArray(N_QUANTILES) { idx -> rankingTierLabel(idx.toUInt())[0] }
    }

    private val overflowTierLabel: Char by lazy { rankingTierLabel(N_QUANTILES.toUInt())[0] }

    fun tierLabel(quantile: Int): Char =
        if (quantile in 0 until N_QUANTILES) cachedTierLabels[quantile] else overflowTierLabel

    fun validateOrdering(ordering: List<List<String>>): Result<Unit> =
        try {
            rankingValidateOrdering(ordering)
            Result.success(Unit)
        } catch (err: RankingException.InvalidOrdering) {
            Result.failure(IllegalArgumentException(err.reason))
        }

    fun extractEpComponents(
        itemIds: List<String>,
        orderings: List<List<List<String>>>,
    ): List<EpComponent> {
        if (itemIds.isEmpty() || orderings.isEmpty()) return emptyList()
        return rankingExtractEpComponents(itemIds, orderings).map { comp ->
            EpComponent(
                items = comp.items,
                pairs = comp.pairs.map { it.winnerIdx.toInt() to it.loserIdx.toInt() },
            )
        }
    }

    fun solveEpComponent(component: EpComponent): List<Score>? {
        val invalid =
            component.items.isEmpty() ||
                component.pairs.isEmpty() ||
                component.pairs.any { (a, b) -> a < 0 || b < 0 }
        if (invalid) return null
        val ffiComponent =
            FfiEpComponent(
                items = component.items,
                pairs = component.pairs.map { (w, l) -> FfiEpPair(w.toUInt(), l.toUInt()) },
            )
        return rankingSolveEpComponent(ffiComponent)?.map { it.toScore() }
    }

    fun inferScores(
        itemIds: List<String>,
        orderings: List<List<List<String>>>,
    ): Map<String, Score> {
        val raw = rankingInferScores(itemIds, orderings)
        val out = LinkedHashMap<String, Score>(itemIds.size)
        for (id in itemIds) {
            out[id] = raw[id]?.toScore() ?: Score()
        }
        return out
    }

    fun confusability(a: Score, b: Score): Double = rankingConfusability(a.toFfi(), b.toFfi())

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
        if (itemIds.isEmpty()) return SelectedCluster(emptyList(), emptyList())
        val seed = if (random === Random.Default) null else random.nextLong().toULong()
        val selected =
            rankingSelectClusterPrioritized(
                scores = scores.mapValues { (_, score) -> score.toFfi() },
                itemIds = itemIds,
                maxK = maxK.coerceAtLeast(MIN_K).toUInt(),
                forceRandomSeed = forceRandomSeed,
                seedPool = seedPool?.toList(),
                options =
                    FfiClusterSelectOptions(
                        minConfusability = minConfusability,
                        unrestrictedRandomSeed = unrestrictedRandomSeed,
                        seed = seed,
                    ),
            )
        return SelectedCluster(
            orderedIds = selected.orderedIds,
            priorityIds = selected.priorityIds,
        )
    }

    fun rescaleToQuantiles(
        scores: Map<String, Score>,
        nQuantiles: Int = N_QUANTILES,
    ): Map<String, Int> {
        if (scores.isEmpty() || nQuantiles <= 0) return emptyMap()
        return rankingRescaleToQuantiles(
                scores = scores.mapValues { (_, score) -> score.toFfi() },
                nQuantiles = nQuantiles.toUInt(),
            )
            .mapValues { (_, bucket) -> bucket.toInt() }
    }

    fun rescaleToQuantilesWithUncompared(
        comparedScores: Map<String, Score>,
        uncomparedCount: Int,
        nQuantiles: Int = N_QUANTILES,
    ): QuantilesWithUncompared {
        val safeUncompared = uncomparedCount.coerceAtLeast(0)
        if (comparedScores.isEmpty() && safeUncompared == 0 || nQuantiles <= 0) {
            return QuantilesWithUncompared(emptyMap(), null)
        }
        val result =
            rankingRescaleToQuantilesWithUncompared(
                comparedScores = comparedScores.mapValues { (_, score) -> score.toFfi() },
                uncomparedCount = safeUncompared.toUInt(),
                nQuantiles = nQuantiles.toUInt(),
            )
        return QuantilesWithUncompared(
            compared = result.compared.mapValues { (_, bucket) -> bucket.toInt() },
            uncompared = result.uncompared?.toInt(),
        )
    }

    fun displayScoreOutOfTen(mean: Double, minMean: Double, maxMean: Double): Double {
        val span = maxMean - minMean
        return if (span <= MEAN_TIE_EPSILON) {
            5.0
        } else {
            ((mean - minMean) / span * 10.0).coerceIn(0.0, 10.0)
        }
    }

    private fun Score.toFfi(): FfiScore = FfiScore(mean = mean, variance = variance)

    private fun FfiScore.toScore(): Score = Score(mean = mean, variance = variance)
}
