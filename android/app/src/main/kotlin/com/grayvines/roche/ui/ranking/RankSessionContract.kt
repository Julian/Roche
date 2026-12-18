package com.grayvines.roche.ui.ranking

import com.grayvines.roche.data.catalog.ProvisionalFocusRank
import com.grayvines.roche.data.catalog.RankSettlementSummary
import com.grayvines.roche.ranking.EpRankingEngine
import com.grayvines.roche.ranking.RankClusterCandidate

internal const val MAX_FOCUSED_RANK_ROUNDS = 5

data class RankRoundUndoStep(
    val comparisonId: String,
    val previousRoundIndex: Int,
    val previousCluster: List<RankClusterCandidate>,
    val previousJudgedClusters: List<Set<String>>,
    val previousExcludedOpponents: Set<String> = emptySet(),
    val previousTargetClusterSize: Int = EpRankingEngine.MAX_K_DEFAULT,
    val previousLoadedMaxK: Int = EpRankingEngine.MAX_K_DEFAULT,
)

data class ActiveRankSessionUiState(
    val collectionIdOrSlug: String,
    val collectionTitle: String,
    val scopeCollectionId: String? = null,
    val focusEntryId: String? = null,
    val roundIndex: Int = 0,
    val roundCap: Int = MAX_FOCUSED_RANK_ROUNDS,
    val skipCount: Int = 0,
    val targetClusterSize: Int = EpRankingEngine.MAX_K_DEFAULT,
    val loadedMaxK: Int = targetClusterSize,
    val collectionMemberCount: Int = EpRankingEngine.MAX_K_DEFAULT,
    val cluster: List<RankClusterCandidate> = emptyList(),
    val judgedClusters: List<Set<String>> = emptyList(),
    val skippedOpponents: Set<String> = emptySet(),
    val skippedClusters: List<Set<String>> = emptyList(),
    val excludedOpponents: Set<String> = emptySet(),
    val history: List<RankRoundUndoStep> = emptyList(),
    val settlement: RankSettlementSummary? = null,
    val provisionalRank: ProvisionalFocusRank? = null,
    val inlineNotice: String? = null,
    val inlineNoticeSequence: Long = 0L,
)

internal fun ActiveRankSessionUiState.maxSelectableClusterSize(): Int =
    collectionMemberCount.coerceAtLeast(cluster.size).coerceAtMost(EpRankingEngine.MAX_K_DEFAULT)

sealed interface RankSessionAction {
    data object Close : RankSessionAction

    data object DismissInlineNotice : RankSessionAction

    data class StartSession(
        val collectionIdOrSlug: String,
        val focusEntryId: String? = null,
    ) : RankSessionAction

    data class SubmitCluster(
        val ordering: List<List<String>>,
        val excludedEntryIds: Set<String> = emptySet(),
    ) : RankSessionAction

    data class SetClusterSize(
        val clusterSize: Int,
        val reloadCluster: Boolean = false,
        val manualExcludedIds: Set<String> = emptySet(),
    ) : RankSessionAction

    data class SkipCluster(
        val activeEntryIds: List<String> = emptyList(),
        val manualExcludedIds: Set<String> = emptySet(),
    ) : RankSessionAction

    data object UndoLastRound : RankSessionAction

    data object FinishEarly : RankSessionAction

    data object KeepRefining : RankSessionAction
}

internal suspend fun RankSessionFeatureModel.executeRankAction(action: RankSessionAction) {
    when (action) {
        is RankSessionAction.StartSession ->
            startSession(action.collectionIdOrSlug, action.focusEntryId)
        is RankSessionAction.SubmitCluster ->
            submitCluster(action.ordering, action.excludedEntryIds)
        is RankSessionAction.SetClusterSize ->
            setClusterSize(action.clusterSize, action.reloadCluster, action.manualExcludedIds)
        is RankSessionAction.SkipCluster ->
            skipCluster(action.activeEntryIds, action.manualExcludedIds)
        RankSessionAction.UndoLastRound -> undoLastRound()
        RankSessionAction.FinishEarly -> finishEarly()
        RankSessionAction.KeepRefining -> keepRefining()
        RankSessionAction.Close,
        RankSessionAction.DismissInlineNotice -> Unit
    }
}
