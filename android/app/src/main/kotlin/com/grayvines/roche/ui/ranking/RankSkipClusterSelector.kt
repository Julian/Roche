package com.grayvines.roche.ui.ranking

import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.FocusedRankSessionConfig
import com.grayvines.roche.data.catalog.RankCandidatePoolSnapshot
import com.grayvines.roche.data.catalog.RankClusterQuery
import com.grayvines.roche.ranking.EpRankingEngine
import com.grayvines.roche.ranking.RankClusterCandidate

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
        val isFullWidth: Boolean,
        val selected: EpRankingEngine.SelectedCluster,
        val skippedOpponents: Set<String>,
    ) {
        val isIdeal: Boolean
            get() = quality == CandidateQuality.FRESH && isFullWidth
    }

    private data class SearchContext(
        val session: ActiveRankSessionUiState,
        val snapshot: RankCandidatePoolSnapshot,
        val currentSet: Set<String>,
        val currentOpponents: Set<String>,
        val combinedSkipped: Set<String>,
        val visitedClusters: List<Set<String>>,
        val nextExcluded: Set<String>,
        val focusedSkipConfig: FocusedRankSessionConfig,
    )

    suspend fun selectAlternate(
        catalog: CatalogStore,
        session: ActiveRankSessionUiState,
        activeEntryIds: List<String>,
        manualExcludedIds: Set<String>,
    ): RankSkipClusterSelection? {
        val currentSet = activeEntryIds.ifEmpty { session.cluster.map { it.entryId } }.toSet()
        val nextExcluded = session.excludedOpponents + manualExcludedIds
        val samplePadding = currentSet.size + session.skippedOpponents.size + nextExcluded.size
        val snapshot =
            catalog.loadRankCandidatePoolSnapshot(
                collectionIdOrSlug = session.collectionIdOrSlug,
                focusEntryId = session.focusEntryId,
                excludedSamplePadding = samplePadding,
            ) ?: return null
        val resolvedFocusId = snapshot.resolvedFocusId
        val currentOpponents = currentSet.filterTo(LinkedHashSet()) { it != resolvedFocusId }
        val ctx =
            SearchContext(
                session = session,
                snapshot = snapshot,
                currentSet = currentSet,
                currentOpponents = currentOpponents,
                combinedSkipped = session.skippedOpponents + currentOpponents,
                visitedClusters = session.skippedClusters + listOf(currentSet),
                nextExcluded = nextExcluded,
                focusedSkipConfig = session.toFocusedRankConfig(bypassSettlement = true),
            )
        val primaryMatch = pickSkipForExclusionBase(catalog, ctx, baseExcluded = nextExcluded)
        val relaxedMatch =
            if (primaryMatch?.isIdeal != true && nextExcluded != manualExcludedIds) {
                pickSkipForExclusionBase(catalog, ctx, baseExcluded = manualExcludedIds)
            } else {
                null
            }
        val match = primaryMatch.preferBetter(relaxedMatch) ?: return null
        val hydrated =
            catalog.hydrateRankCandidates(
                winningIds = match.selected.orderedIds,
                priorityIds = match.selected.priorityIds,
                scores = snapshot.scores,
            )
        if (hydrated.size < EpRankingEngine.MIN_K) return null
        return buildSelection(ctx, match, hydrated)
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

    private fun pickSkipForExclusionBase(
        catalog: CatalogStore,
        ctx: SearchContext,
        baseExcluded: Set<String>,
    ): CandidateMatch? {
        val desiredK = computeDesiredK(ctx, baseExcluded)
        if (desiredK < EpRankingEngine.MIN_K) return null
        val tiers =
            listOf(
                    ctx.combinedSkipped + baseExcluded to ctx.combinedSkipped,
                    ctx.currentOpponents + baseExcluded to ctx.currentOpponents,
                )
                .distinctBy { it.first }
        var bestFallback: CandidateMatch? = null

        val confusablePass =
            pickFullSwapPass(
                catalog = catalog,
                ctx = ctx,
                attempts = tiers,
                minConfusability = EpRankingEngine.MIN_CONFUSABILITY,
                desiredK = desiredK,
                initialBest = bestFallback,
            )
        if (confusablePass?.isIdeal == true) return confusablePass
        bestFallback = bestFallback.preferBetter(confusablePass)

        val relaxedPass =
            pickFullSwapPass(
                catalog = catalog,
                ctx = ctx,
                attempts = tiers,
                minConfusability = 0.0,
                desiredK = desiredK,
                initialBest = bestFallback,
            )
        if (relaxedPass?.isIdeal == true) return relaxedPass
        bestFallback = bestFallback.preferBetter(relaxedPass)

        val partialPass = pickPartialSwap(catalog, ctx, baseExcluded, desiredK, bestFallback)
        return bestFallback.preferBetter(partialPass)
    }

    private fun computeDesiredK(ctx: SearchContext, baseExcluded: Set<String>): Int {
        val focusId = ctx.snapshot.resolvedFocusId
        val eligibleCount =
            ctx.snapshot.memberIds.count { id -> id == focusId || id !in baseExcluded }
        return minOf(
            ctx.session.targetClusterSize.coerceAtLeast(EpRankingEngine.MIN_K),
            eligibleCount,
        )
    }

    private fun pickFullSwapPass(
        catalog: CatalogStore,
        ctx: SearchContext,
        attempts: List<Pair<Set<String>, Set<String>>>,
        minConfusability: Double,
        desiredK: Int,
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
                    desiredK = desiredK,
                    retries = retriesPerTier,
                    initialBest = best,
                )
            if (tierResult?.isIdeal == true) return tierResult
            best = best.preferBetter(tierResult)
        }
        return best
    }

    private fun probeFullSwapTier(
        catalog: CatalogStore,
        ctx: SearchContext,
        excluded: Set<String>,
        nextSkipped: Set<String>,
        minConfusability: Double,
        desiredK: Int,
        retries: Int,
        initialBest: CandidateMatch?,
    ): CandidateMatch? {
        var best = initialBest
        for (retry in 0 until retries) {
            val selected =
                catalog.selectClusterIdsFromSnapshot(
                    snapshot = ctx.snapshot,
                    query =
                        RankClusterQuery(
                            focusEntryId = ctx.snapshot.resolvedFocusId,
                            roundIndex = ctx.session.roundIndex,
                            forceRandomNext = true,
                            maxK = ctx.session.targetClusterSize,
                            excludedOpponentIds = excluded,
                            minConfusability = minConfusability,
                            unrestrictedRandomSeed = retry > 0,
                            focused = ctx.focusedSkipConfig,
                        ),
                )
            if (
                selected.orderedIds.size < EpRankingEngine.MIN_K &&
                    (minConfusability <= 0.0 || retry > 0)
            ) {
                break
            }
            val match = evaluateFullSwapCandidate(ctx, selected, nextSkipped, desiredK)
            if (match?.isIdeal == true) return match
            best = best.preferBetter(match)
        }
        return best
    }

    private fun evaluateFullSwapCandidate(
        ctx: SearchContext,
        selected: EpRankingEngine.SelectedCluster,
        nextSkipped: Set<String>,
        desiredK: Int,
    ): CandidateMatch? {
        val ids = selected.orderedIds.toHashSet()
        return if (ids.size >= EpRankingEngine.MIN_K && ids != ctx.currentSet) {
            classifyCandidate(ctx, selected, ids, nextSkipped, desiredK)
        } else {
            null
        }
    }

    private fun pickPartialSwap(
        catalog: CatalogStore,
        ctx: SearchContext,
        baseExcluded: Set<String>,
        desiredK: Int,
        initialBest: CandidateMatch?,
    ): CandidateMatch? {
        var best = initialBest
        for (dropId in ctx.currentOpponents) {
            val selected =
                catalog.selectClusterIdsFromSnapshot(
                    snapshot = ctx.snapshot,
                    query =
                        RankClusterQuery(
                            focusEntryId = ctx.snapshot.resolvedFocusId,
                            roundIndex = ctx.session.roundIndex,
                            forceRandomNext = true,
                            maxK = ctx.session.targetClusterSize,
                            excludedOpponentIds = baseExcluded + dropId,
                            minConfusability = 0.0,
                            unrestrictedRandomSeed = true,
                            focused = ctx.focusedSkipConfig,
                        ),
                )
            val ids = selected.orderedIds.toHashSet()
            if (selected.orderedIds.size < desiredK && ids.all { it in ctx.currentSet }) {
                continue
            }
            val hasNewItem =
                ids.size >= EpRankingEngine.MIN_K &&
                    ids != ctx.currentSet &&
                    ids.any { it !in ctx.currentSet }
            if (hasNewItem) {
                val match = classifyCandidate(ctx, selected, ids, setOf(dropId), desiredK)
                if (match.isIdeal) return match
                best = best.preferBetter(match)
            }
        }
        return best
    }

    private fun classifyCandidate(
        ctx: SearchContext,
        selected: EpRankingEngine.SelectedCluster,
        ids: Set<String>,
        nextSkippedOpponents: Set<String>,
        desiredK: Int,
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
            isFullWidth = ids.size >= desiredK,
            selected = selected,
            skippedOpponents = nextSkippedOpponents,
        )
    }

    private fun CandidateMatch?.preferBetter(candidate: CandidateMatch?): CandidateMatch? =
        when {
            candidate == null -> this
            this == null -> candidate
            candidate.quality.ordinal != this.quality.ordinal ->
                if (candidate.quality.ordinal < this.quality.ordinal) candidate else this
            candidate.isFullWidth != this.isFullWidth ->
                if (candidate.isFullWidth) candidate else this
            candidate.selected.orderedIds.size > this.selected.orderedIds.size -> candidate
            else -> this
        }

    private fun buildSelection(
        ctx: SearchContext,
        match: CandidateMatch,
        cluster: List<RankClusterCandidate>,
    ): RankSkipClusterSelection {
        val chosenIds = cluster.mapTo(HashSet()) { it.entryId }
        val nextSkippedClusters =
            if (match.quality == CandidateQuality.REPEAT) {
                listOf(ctx.currentSet)
            } else {
                ctx.visitedClusters.takeLast(MAX_SKIPPED_CLUSTER_HISTORY)
            }
        return RankSkipClusterSelection(
            cluster = cluster,
            skippedOpponents = match.skippedOpponents,
            skippedClusters = nextSkippedClusters,
            excludedOpponents = ctx.nextExcluded - chosenIds,
        )
    }
}
