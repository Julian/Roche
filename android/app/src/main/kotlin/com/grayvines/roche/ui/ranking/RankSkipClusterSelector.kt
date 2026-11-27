package com.grayvines.roche.ui.ranking

import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.ranking.EpRankingEngine
import com.grayvines.roche.ranking.RankClusterCandidate
import com.grayvines.roche.ui.shell.ActiveRankSessionUiState

internal data class RankSkipClusterSelection(
    val cluster: List<RankClusterCandidate>,
    val skippedOpponents: Set<String>,
    val skippedClusters: List<Set<String>>,
    val excludedOpponents: Set<String>,
)

internal object RankSkipClusterSelector {
    private const val MAX_GENERAL_SKIP_RETRIES = 4
    private const val MAX_SKIPPED_CLUSTER_HISTORY = 16

    private enum class CandidateQuality {
        FRESH,
        UNVISITED,
        REPEAT,
    }

    private data class CandidateMatch(
        val quality: CandidateQuality,
        val cluster: List<RankClusterCandidate>,
        val skippedOpponents: Set<String>,
    )

    private data class SearchContext(
        val session: ActiveRankSessionUiState,
        val currentSet: Set<String>,
        val currentOpponents: Set<String>,
        val combinedSkipped: Set<String>,
        val visitedClusters: List<Set<String>>,
        val nextExcluded: Set<String>,
    )

    suspend fun selectAlternate(
        catalog: CatalogStore,
        session: ActiveRankSessionUiState,
        activeEntryIds: List<String>,
        manualExcludedIds: Set<String>,
    ): RankSkipClusterSelection? {
        val resolvedFocusId = session.focusEntryId?.let { catalog.followMergedId(it) ?: it }
        val currentSet = activeEntryIds.ifEmpty { session.cluster.map { it.entryId } }.toSet()
        val currentOpponents = currentSet.filterTo(LinkedHashSet()) { it != resolvedFocusId }
        val nextExcluded = session.excludedOpponents + manualExcludedIds
        val ctx =
            SearchContext(
                session = session,
                currentSet = currentSet,
                currentOpponents = currentOpponents,
                combinedSkipped = session.skippedOpponents + currentOpponents,
                visitedClusters = session.skippedClusters + listOf(currentSet),
                nextExcluded = nextExcluded,
            )
        val primaryMatch = pickSkipForExclusionBase(catalog, ctx, baseExcluded = nextExcluded)
        val match =
            primaryMatch
                ?: if (nextExcluded != manualExcludedIds) {
                    pickSkipForExclusionBase(catalog, ctx, baseExcluded = manualExcludedIds)
                } else {
                    null
                }
        return match?.let { buildSelection(ctx, it) }
    }

    fun buildNoAlternateNotice(
        session: ActiveRankSessionUiState,
        activeEntryIds: List<String>,
        manualExcludedIds: Set<String>,
    ): String {
        val currentSet = activeEntryIds.ifEmpty { session.cluster.map { it.entryId } }.toSet()
        val nextExcluded = session.excludedOpponents + manualExcludedIds
        val allAccountedFor = session.collectionMemberCount <= (currentSet + nextExcluded).size
        return when {
            currentSet.size > EpRankingEngine.MIN_K &&
                allAccountedFor &&
                nextExcluded.isEmpty() -> {
                "All items are shown — lower Compare size to swap items"
            }
            currentSet.size > EpRankingEngine.MIN_K && allAccountedFor -> {
                "No other items available — lower Compare size or restore excluded items"
            }
            allAccountedFor && nextExcluded.isNotEmpty() -> {
                "No other items available — restore excluded items to swap"
            }
            else -> {
                "No other combinations to compare right now"
            }
        }
    }

    private suspend fun pickSkipForExclusionBase(
        catalog: CatalogStore,
        ctx: SearchContext,
        baseExcluded: Set<String>,
    ): CandidateMatch? {
        val tiers =
            listOf(
                    ctx.combinedSkipped + baseExcluded to ctx.combinedSkipped,
                    ctx.currentOpponents + baseExcluded to ctx.currentOpponents,
                )
                .distinctBy { it.first }
        var bestFallback: CandidateMatch? = null

        val confusablePass =
            pickFullSwapPass(catalog, ctx, tiers, EpRankingEngine.MIN_CONFUSABILITY, bestFallback)
        if (confusablePass?.quality == CandidateQuality.FRESH) return confusablePass
        bestFallback = bestFallback.preferBetter(confusablePass)

        val relaxedPass = pickFullSwapPass(catalog, ctx, tiers, 0.0, bestFallback)
        if (relaxedPass?.quality == CandidateQuality.FRESH) return relaxedPass
        bestFallback = bestFallback.preferBetter(relaxedPass)

        val partialPass = pickPartialSwap(catalog, ctx, baseExcluded, bestFallback)
        return bestFallback.preferBetter(partialPass)
    }

    private suspend fun pickFullSwapPass(
        catalog: CatalogStore,
        ctx: SearchContext,
        attempts: List<Pair<Set<String>, Set<String>>>,
        minConfusability: Double,
        initialBest: CandidateMatch?,
    ): CandidateMatch? {
        val retriesPerTier = if (ctx.session.focusEntryId == null) MAX_GENERAL_SKIP_RETRIES else 1
        var best = initialBest
        for ((excluded, nextSkipped) in attempts) {
            val tierResult =
                probeFullSwapTier(
                    catalog = catalog,
                    ctx = ctx,
                    excluded = excluded,
                    nextSkipped = nextSkipped,
                    minConfusability = minConfusability,
                    retries = retriesPerTier,
                    initialBest = best,
                )
            if (tierResult?.quality == CandidateQuality.FRESH) return tierResult
            best = best.preferBetter(tierResult)
        }
        return best
    }

    @Suppress("LongParameterList")
    private suspend fun probeFullSwapTier(
        catalog: CatalogStore,
        ctx: SearchContext,
        excluded: Set<String>,
        nextSkipped: Set<String>,
        minConfusability: Double,
        retries: Int,
        initialBest: CandidateMatch?,
    ): CandidateMatch? {
        var best = initialBest
        for (retry in 0 until retries) {
            val cluster =
                catalog.selectNextRankCluster(
                    collectionIdOrSlug = ctx.session.collectionIdOrSlug,
                    focusEntryId = ctx.session.focusEntryId,
                    roundIndex = ctx.session.roundIndex,
                    forceRandomNext = true,
                    maxK = ctx.session.targetClusterSize,
                    excludedOpponentIds = excluded,
                    minConfusability = minConfusability,
                    unrestrictedRandomSeed = retry > 0,
                )
            if (cluster.isEmpty() && (minConfusability <= 0.0 || retry > 0)) {
                break
            }
            val match = evaluateFullSwapCandidate(ctx, cluster, nextSkipped)
            if (match?.quality == CandidateQuality.FRESH) return match
            best = best.preferBetter(match)
        }
        return best
    }

    private fun evaluateFullSwapCandidate(
        ctx: SearchContext,
        cluster: List<RankClusterCandidate>,
        nextSkipped: Set<String>,
    ): CandidateMatch? {
        val ids = cluster.mapTo(HashSet()) { it.entryId }
        return if (ids.size >= EpRankingEngine.MIN_K && ids != ctx.currentSet) {
            classifyCandidate(ctx, cluster, ids, nextSkipped)
        } else {
            null
        }
    }

    private suspend fun pickPartialSwap(
        catalog: CatalogStore,
        ctx: SearchContext,
        baseExcluded: Set<String>,
        initialBest: CandidateMatch?,
    ): CandidateMatch? {
        var best = initialBest
        val targetK = ctx.session.targetClusterSize.coerceAtLeast(EpRankingEngine.MIN_K)
        for (dropId in ctx.currentOpponents) {
            val cluster =
                catalog.selectNextRankCluster(
                    collectionIdOrSlug = ctx.session.collectionIdOrSlug,
                    focusEntryId = ctx.session.focusEntryId,
                    roundIndex = ctx.session.roundIndex,
                    forceRandomNext = true,
                    maxK = ctx.session.targetClusterSize,
                    excludedOpponentIds = baseExcluded + dropId,
                    minConfusability = 0.0,
                    unrestrictedRandomSeed = true,
                )
            val ids = cluster.mapTo(HashSet()) { it.entryId }
            if (cluster.size < targetK && ids.all { it in ctx.currentSet }) {
                break
            }
            val hasNewItem =
                ids.size >= EpRankingEngine.MIN_K &&
                    ids != ctx.currentSet &&
                    ids.any { it !in ctx.currentSet }
            if (hasNewItem) {
                val match = classifyCandidate(ctx, cluster, ids, setOf(dropId))
                if (match.quality == CandidateQuality.FRESH) return match
                best = best.preferBetter(match)
            }
        }
        return best
    }

    private fun classifyCandidate(
        ctx: SearchContext,
        cluster: List<RankClusterCandidate>,
        ids: Set<String>,
        nextSkippedOpponents: Set<String>,
    ): CandidateMatch {
        val wasVisited = ctx.visitedClusters.any { it == ids }
        val wasJudged = ctx.session.judgedClusters.any { prev -> prev.containsAll(ids) }
        val quality =
            when {
                !wasVisited && !wasJudged -> CandidateQuality.FRESH
                !wasVisited -> CandidateQuality.UNVISITED
                else -> CandidateQuality.REPEAT
            }
        return CandidateMatch(
            quality = quality,
            cluster = cluster,
            skippedOpponents = nextSkippedOpponents,
        )
    }

    private fun CandidateMatch?.preferBetter(candidate: CandidateMatch?): CandidateMatch? =
        when {
            candidate == null -> this
            this == null -> candidate
            candidate.quality.ordinal < this.quality.ordinal -> candidate
            else -> this
        }

    private fun buildSelection(
        ctx: SearchContext,
        match: CandidateMatch,
    ): RankSkipClusterSelection {
        val chosenIds = match.cluster.mapTo(HashSet()) { it.entryId }
        val nextSkippedClusters =
            if (match.quality == CandidateQuality.REPEAT) {
                listOf(ctx.currentSet)
            } else {
                ctx.visitedClusters.takeLast(MAX_SKIPPED_CLUSTER_HISTORY)
            }
        return RankSkipClusterSelection(
            cluster = match.cluster,
            skippedOpponents = match.skippedOpponents,
            skippedClusters = nextSkippedClusters,
            excludedOpponents = ctx.nextExcluded - chosenIds,
        )
    }
}
