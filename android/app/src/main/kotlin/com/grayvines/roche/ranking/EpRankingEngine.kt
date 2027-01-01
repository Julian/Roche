@file:Suppress("MagicNumber")

package com.grayvines.roche.ranking

import kotlin.random.Random
import uniffi.roche_core.EntryFamiliarity as CoreEntryFamiliarity
import uniffi.roche_core.FocusedSettlementReason as CoreFocusedSettlementReason
import uniffi.roche_core.Score as CoreScore
import uniffi.roche_core_ffi.FfiEpComponent
import uniffi.roche_core_ffi.FfiEpPair
import uniffi.roche_core_ffi.FfiFocusedConstants
import uniffi.roche_core_ffi.FfiFocusedSessionContext
import uniffi.roche_core_ffi.FfiRankClusterRequest
import uniffi.roche_core_ffi.RankingException
import uniffi.roche_core_ffi.rankingExtractEpComponents
import uniffi.roche_core_ffi.rankingFamiliarityCacheVersion
import uniffi.roche_core_ffi.rankingFocusedConstants
import uniffi.roche_core_ffi.rankingFocusedSafetyRoundCap
import uniffi.roche_core_ffi.rankingInferScores
import uniffi.roche_core_ffi.rankingRescaleToQuantiles
import uniffi.roche_core_ffi.rankingRescaleToQuantilesWithUncompared
import uniffi.roche_core_ffi.rankingSelectRankCluster
import uniffi.roche_core_ffi.rankingSolveEpComponent
import uniffi.roche_core_ffi.rankingValidateOrdering

object EpRankingEngine {
    const val PRIOR_ALPHA: Double = 1.0
    const val COLD_START_VARIANCE: Double = 1.0 / PRIOR_ALPHA
    const val MIN_K: Int = 2
    const val MAX_K_DEFAULT: Int = 5
    const val MAX_COMPARISON_WIDTH: Int = 64
    const val MIN_CONFUSABILITY: Double = 0.15
    const val N_QUANTILES: Int = 5
    val TIER_LETTERS: CharArray = charArrayOf('D', 'C', 'B', 'A', 'S')
    const val MEAN_TIE_EPSILON: Double = 1e-5

    private val focusedConstants: FfiFocusedConstants by lazy { rankingFocusedConstants() }

    val FOCUSED_REFINE_EXTENSION_ROUNDS: Int
        get() = focusedConstants.refineExtensionRounds.toInt()

    val FOCUSED_REFINE_MIN_EXTRA_ROUNDS: Int
        get() = focusedConstants.refineMinExtraRounds.toInt()

    val MAX_FOCUSED_CUSTOM_ROUNDS: Int
        get() = focusedConstants.maxCustomRounds.toInt()

    val FAMILIARITY_CACHE_VERSION: Long
        get() = rankingFamiliarityCacheVersion()

    data class EntryFamiliarity(
        val playCount: Int = 0,
        val lastConsumedMs: Long? = null,
    )

    enum class FocusedSettlementReason {
        SAFETY_CAP,
        NO_CONFUSABLE_PEERS,
        SETTLED_LOCAL,
        SETTLED_EXTREME,
        INSUFFICIENT_ITEMS,
    }

    data class Score(
        val mean: Double = 0.0,
        val variance: Double = COLD_START_VARIANCE,
    )

    data class FocusedSessionContext(
        val focusId: String,
        val sessionRound: Int = 0,
        val roundCap: Int = 0,
        val minRoundsBeforeSettle: Int = 0,
        val bypassSettlement: Boolean = false,
        val sessionFacedIds: List<String> = emptyList(),
    )

    data class RankClusterRequest(
        val itemIds: List<String>,
        val scores: Map<String, Score>,
        val orderings: List<List<List<String>>> = emptyList(),
        val maxK: Int = MAX_K_DEFAULT,
        val roundIndex: Int = 0,
        val isPriorityScope: Boolean = false,
        val forceRandomSeed: Boolean = false,
        val unrestrictedRandomSeed: Boolean = false,
        val minConfusability: Double = MIN_CONFUSABILITY,
        val seedPool: List<String>? = null,
        val excludedIds: List<String> = emptyList(),
        val recentUncomparedIds: List<String> = emptyList(),
        val familiaritySignals: Map<String, EntryFamiliarity> = emptyMap(),
        val nowMs: Long? = null,
        val focused: FocusedSessionContext? = null,
    )

    data class SelectedCluster(
        val orderedIds: List<String>,
        val priorityIds: List<String>,
        val settlementReason: FocusedSettlementReason? = null,
    )

    data class EpComponent(
        val items: List<String>,
        val pairs: List<Pair<Int, Int>>,
    )

    data class QuantilesWithUncompared(
        val compared: Map<String, Int>,
        val uncompared: Int?,
    )

    fun tierLabel(quantile: Int): Char =
        if (quantile in 0..<N_QUANTILES) TIER_LETTERS[quantile] else 'S'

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

    fun focusedSafetyRoundCap(maxK: Int): Int =
        rankingFocusedSafetyRoundCap(maxK.coerceAtLeast(0).toUInt()).toInt()

    fun selectRankCluster(
        request: RankClusterRequest,
        random: Random = Random.Default,
    ): SelectedCluster {
        if (request.itemIds.isEmpty()) {
            val reason = request.focused?.let { FocusedSettlementReason.INSUFFICIENT_ITEMS }
            return SelectedCluster(emptyList(), emptyList(), reason)
        }
        val seed = if (random === Random.Default) null else random.nextLong().toULong()
        val selected = rankingSelectRankCluster(request = request.toFfi(), seed = seed)
        return SelectedCluster(
            orderedIds = selected.orderedIds,
            priorityIds = selected.priorityIds,
            settlementReason = selected.settlementReason?.toKotlin(),
        )
    }

    fun rescaleToQuantiles(
        scores: Map<String, Score>,
        nQuantiles: Int = N_QUANTILES,
    ): Map<String, Int> {
        if (scores.isEmpty() || nQuantiles <= 0) return emptyMap()
        return rankingRescaleToQuantiles(
                scores = scores.mapValues { (_, score) -> score.toCore() },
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
                comparedScores = comparedScores.mapValues { (_, score) -> score.toCore() },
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

    private fun Score.toCore(): CoreScore = CoreScore(mean = mean, variance = variance)

    private fun CoreScore.toScore(): Score = Score(mean = mean, variance = variance)

    private fun FocusedSessionContext.toFfi(): FfiFocusedSessionContext =
        FfiFocusedSessionContext(
            focusId = focusId,
            sessionRound = sessionRound.coerceAtLeast(0).toUInt(),
            roundCap = roundCap.coerceAtLeast(0).toUInt(),
            minRoundsBeforeSettle = minRoundsBeforeSettle.coerceAtLeast(0).toUInt(),
            bypassSettlement = bypassSettlement,
            sessionFacedIds = sessionFacedIds,
        )

    private fun RankClusterRequest.toFfi(): FfiRankClusterRequest =
        FfiRankClusterRequest(
            itemIds = itemIds,
            scores = scores.mapValues { (_, score) -> score.toCore() },
            orderings = orderings,
            maxK = maxK.coerceAtLeast(MIN_K).toUInt(),
            roundIndex = roundIndex.coerceAtLeast(0).toUInt(),
            isPriorityScope = isPriorityScope,
            forceRandomSeed = forceRandomSeed,
            unrestrictedRandomSeed = unrestrictedRandomSeed,
            minConfusability = minConfusability,
            seedPool = seedPool,
            excludedIds = excludedIds,
            recentUncomparedIds = recentUncomparedIds,
            familiaritySignals =
                familiaritySignals.mapValues { (_, sig) ->
                    CoreEntryFamiliarity(
                        playCount = sig.playCount.coerceAtLeast(0).toUInt(),
                        lastConsumedMs = sig.lastConsumedMs,
                    )
                },
            nowMs = nowMs,
            focused = focused?.toFfi(),
        )

    private fun CoreFocusedSettlementReason.toKotlin(): FocusedSettlementReason =
        when (this) {
            CoreFocusedSettlementReason.SAFETY_CAP -> FocusedSettlementReason.SAFETY_CAP
            CoreFocusedSettlementReason.NO_CONFUSABLE_PEERS ->
                FocusedSettlementReason.NO_CONFUSABLE_PEERS
            CoreFocusedSettlementReason.SETTLED_LOCAL -> FocusedSettlementReason.SETTLED_LOCAL
            CoreFocusedSettlementReason.SETTLED_EXTREME -> FocusedSettlementReason.SETTLED_EXTREME
            CoreFocusedSettlementReason.INSUFFICIENT_ITEMS ->
                FocusedSettlementReason.INSUFFICIENT_ITEMS
        }
}
