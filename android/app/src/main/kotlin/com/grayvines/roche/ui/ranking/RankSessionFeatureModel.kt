package com.grayvines.roche.ui.ranking

import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.CollectionRankMeta
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.ranking.EpRankingEngine
import com.grayvines.roche.ranking.RankClusterCandidate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal class RankSessionFeatureModel(
    private val scope: CoroutineScope,
    private val catalog: CatalogStore,
    private val settingsRepository: SettingsRepository,
    private val onShowStatusMessage: (String) -> Unit,
    private val onSessionOpened: () -> Unit = {},
    private val runSerialized: suspend (suspend () -> Unit) -> Unit = { block -> block() },
) {
    private val _session = MutableStateFlow<ActiveRankSessionUiState?>(null)
    val session: StateFlow<ActiveRankSessionUiState?> = _session.asStateFlow()

    fun dispatch(action: RankSessionAction) {
        when (action) {
            RankSessionAction.Close -> closeSession()
            RankSessionAction.DismissInlineNotice -> dismissInlineNotice()
            else -> scope.launch { runSerialized { executeRankAction(action) } }
        }
    }

    fun closeSession() {
        _session.value = null
    }

    fun dismissInlineNotice() {
        _session.update { it?.copy(inlineNotice = null) }
    }

    suspend fun startSession(collectionIdOrSlug: String, focusEntryId: String?) {
        if (!openSession(collectionIdOrSlug, focusEntryId)) {
            onShowStatusMessage("Need at least 2 entries in this list to compare")
        }
    }

    suspend fun openSession(collectionIdOrSlug: String, focusEntryId: String?): Boolean {
        val rankMeta = catalog.resolveCollectionRankMeta(collectionIdOrSlug)
        val preferredK = readPreferredClusterSize()
        val cluster =
            catalog.selectNextRankCluster(
                collectionIdOrSlug = collectionIdOrSlug,
                focusEntryId = focusEntryId,
                roundIndex = 0,
                maxK = preferredK,
            )
        val nextSession =
            buildInitialRankSession(
                collectionIdOrSlug = collectionIdOrSlug,
                focusEntryId = focusEntryId,
                rankMeta = rankMeta,
                preferredK = preferredK,
                cluster = cluster,
            )
        if (nextSession != null) {
            _session.value = nextSession
            onSessionOpened()
        }
        return nextSession != null
    }

    private suspend fun buildInitialRankSession(
        collectionIdOrSlug: String,
        focusEntryId: String?,
        rankMeta: CollectionRankMeta?,
        preferredK: Int,
        cluster: List<RankClusterCandidate>,
    ): ActiveRankSessionUiState? {
        val title = rankMeta?.title ?: "Rankings"
        val scopeId = rankMeta?.scopeCollectionId
        val memberCount = (rankMeta?.memberCount ?: 0).coerceAtLeast(cluster.size)
        if (cluster.isNotEmpty()) {
            val provisionalRank = focusEntryId?.let {
                catalog.resolveProvisionalFocusRank(
                    collectionIdOrSlug = collectionIdOrSlug,
                    focusEntryId = it,
                )
            }
            return ActiveRankSessionUiState(
                collectionIdOrSlug = collectionIdOrSlug,
                collectionTitle = title,
                scopeCollectionId = scopeId,
                focusEntryId = focusEntryId,
                roundIndex = 0,
                targetClusterSize = preferredK,
                loadedMaxK = preferredK,
                collectionMemberCount = memberCount,
                cluster = cluster,
                settlement = null,
                provisionalRank = provisionalRank,
            )
        }
        val settlement =
            focusEntryId
                ?.let { catalog.resolveEntrySettlement(it, collectionIdOrSlug) }
                ?.takeIf { it.totalCount >= MIN_RANKABLE_COLLECTION_COUNT }
        return settlement?.let {
            ActiveRankSessionUiState(
                collectionIdOrSlug = collectionIdOrSlug,
                collectionTitle = title,
                scopeCollectionId = scopeId,
                focusEntryId = focusEntryId,
                roundIndex = 0,
                targetClusterSize = preferredK,
                loadedMaxK = preferredK,
                collectionMemberCount = it.totalCount.coerceAtLeast(memberCount),
                cluster = emptyList(),
                settlement = it,
            )
        }
    }

    suspend fun setClusterSize(
        clusterSize: Int,
        reloadCluster: Boolean,
        manualExcludedIds: Set<String> = emptySet(),
    ) {
        val clampedK = clusterSize.coerceIn(EpRankingEngine.MIN_K, EpRankingEngine.MAX_K_DEFAULT)
        var captured: ActiveRankSessionUiState? = null
        _session.update { cur ->
            cur?.let {
                val nextExcluded =
                    if (reloadCluster) {
                        it.excludedOpponents + manualExcludedIds
                    } else {
                        it.excludedOpponents
                    }
                it.copy(
                        targetClusterSize = clampedK,
                        excludedOpponents = nextExcluded,
                        inlineNotice = null,
                    )
                    .also { next -> captured = next }
            }
        }
        runSuspendCatching { settingsRepository.update { it.copy(rankClusterSize = clampedK) } }
        val session = captured ?: return
        if (!reloadCluster) return
        val initialReload =
            selectDeduplicatedNextCluster(
                session = session,
                nextRound = session.roundIndex,
                forceRandomNext = false,
                extraExcluded = session.skippedOpponents,
            )
        val reloaded =
            if (initialReload.isNotEmpty() || session.skippedOpponents.isEmpty()) {
                initialReload
            } else {
                selectDeduplicatedNextCluster(
                    session = session,
                    nextRound = session.roundIndex,
                    forceRandomNext = false,
                    extraExcluded = emptySet(),
                )
            }
        updateLiveRankSession(session) { cur ->
            cur.copy(
                targetClusterSize = clampedK,
                loadedMaxK = clampedK,
                cluster = reloaded.ifEmpty { cur.cluster },
                skippedClusters = emptyList(),
                inlineNotice = null,
                settlement = null,
            )
        }
    }

    suspend fun submitCluster(
        ordering: List<List<String>>,
        excludedEntryIds: Set<String> = emptySet(),
    ) {
        val session = _session.value ?: return
        val compId = runSuspendCatching {
            catalog.recordComparison(
                ordering = ordering,
                scopeCollectionId = session.scopeCollectionId,
            )
        }
            .getOrElse { err ->
                onShowStatusMessage("Invalid ordering (${err.message ?: "error"})")
                return
            }
        val judgedSet = ordering.flatten().toSet()
        val nextExcluded = session.excludedOpponents + excludedEntryIds - judgedSet
        val undoStep =
            RankRoundUndoStep(
                comparisonId = compId,
                previousRoundIndex = session.roundIndex,
                previousCluster = session.cluster,
                previousJudgedClusters = session.judgedClusters,
                previousExcludedOpponents = session.excludedOpponents,
                previousTargetClusterSize = session.targetClusterSize,
                previousLoadedMaxK = session.loadedMaxK,
            )
        advanceRankSession(
            session =
                session.copy(
                    judgedClusters = session.judgedClusters + listOf(judgedSet),
                    skippedOpponents = emptySet(),
                    skippedClusters = emptyList(),
                    excludedOpponents = nextExcluded,
                    history = session.history + undoStep,
                ),
            forceRandomNext = false,
        )
    }

    suspend fun skipCluster(
        activeEntryIds: List<String> = emptyList(),
        manualExcludedIds: Set<String> = emptySet(),
    ) {
        val session = _session.value ?: return
        val chosen =
            RankSkipClusterSelector.selectAlternate(
                catalog = catalog,
                session = session,
                activeEntryIds = activeEntryIds,
                manualExcludedIds = manualExcludedIds,
            )
        if (chosen == null) {
            val notice =
                RankSkipClusterSelector.buildNoAlternateNotice(
                    session = session,
                    activeEntryIds = activeEntryIds,
                    manualExcludedIds = manualExcludedIds,
                )
            updateLiveRankSession(session) { cur ->
                cur.copy(
                    inlineNotice = notice,
                    inlineNoticeSequence = cur.inlineNoticeSequence + 1L,
                )
            }
            return
        }
        updateLiveRankSession(session) { cur ->
            cur.copy(
                loadedMaxK = cur.targetClusterSize,
                cluster = chosen.cluster,
                skippedOpponents = chosen.skippedOpponents,
                skippedClusters = chosen.skippedClusters,
                excludedOpponents = chosen.excludedOpponents,
                skipCount = cur.skipCount + 1,
                inlineNotice = null,
                settlement = null,
            )
        }
    }

    suspend fun undoLastRound() {
        val session = _session.value ?: return
        val lastStep = session.history.lastOrNull() ?: return
        runSuspendCatching { catalog.deleteComparison(lastStep.comparisonId) }
            .onFailure { err ->
                onShowStatusMessage("Could not undo round (${err.message ?: "error"})")
                return
            }
        val restoredK =
            lastStep.previousTargetClusterSize.coerceIn(
                EpRankingEngine.MIN_K,
                EpRankingEngine.MAX_K_DEFAULT,
            )
        if (restoredK != session.targetClusterSize) {
            runSuspendCatching {
                settingsRepository.update { it.copy(rankClusterSize = restoredK) }
            }
        }
        val provisionalRank =
            session.focusEntryId?.let {
                catalog.resolveProvisionalFocusRank(session.collectionIdOrSlug, it)
            }
        updateLiveRankSession(session) { cur ->
            cur.copy(
                roundIndex = lastStep.previousRoundIndex,
                targetClusterSize = restoredK,
                loadedMaxK = lastStep.previousLoadedMaxK,
                cluster = lastStep.previousCluster,
                judgedClusters = lastStep.previousJudgedClusters,
                skippedOpponents = emptySet(),
                skippedClusters = emptyList(),
                excludedOpponents = lastStep.previousExcludedOpponents,
                history = cur.history.dropLast(1),
                inlineNotice = null,
                settlement = null,
                provisionalRank = provisionalRank,
            )
        }
    }

    suspend fun finishEarly() {
        val session = _session.value ?: return
        val settlement =
            session.focusEntryId?.let {
                catalog.resolveEntrySettlement(it, session.collectionIdOrSlug)
            }
        if (settlement != null) {
            updateLiveRankSession(session) { cur ->
                cur.copy(
                    cluster = emptyList(),
                    skippedClusters = emptyList(),
                    inlineNotice = null,
                    settlement = settlement,
                )
            }
        } else {
            _session.value = null
        }
    }

    suspend fun keepRefining() {
        val session = _session.value ?: return
        val extendedCap = session.roundIndex + MAX_FOCUSED_RANK_ROUNDS
        val nextCluster =
            selectClusterWithFallback(
                session = session,
                roundIndex = session.roundIndex,
                forceRandomNext = true,
            )
        if (nextCluster.isEmpty()) {
            onShowStatusMessage("No more entries available to compare")
            return
        }
        updateLiveRankSession(session) { cur ->
            cur.copy(
                roundCap = extendedCap,
                loadedMaxK = cur.targetClusterSize,
                cluster = nextCluster,
                judgedClusters = emptyList(),
                skippedOpponents = emptySet(),
                skippedClusters = emptyList(),
                inlineNotice = null,
                settlement = null,
            )
        }
    }

    private suspend fun advanceRankSession(
        session: ActiveRankSessionUiState,
        forceRandomNext: Boolean,
    ) {
        val nextRound = session.roundIndex + 1
        val nextCluster = selectDeduplicatedNextCluster(session, nextRound, forceRandomNext)
        if (nextCluster.isNotEmpty()) {
            val provisionalRank =
                session.focusEntryId?.let {
                    catalog.resolveProvisionalFocusRank(session.collectionIdOrSlug, it)
                }
            updateLiveRankSession(session) {
                session.copy(
                    roundIndex = nextRound,
                    loadedMaxK = session.targetClusterSize,
                    cluster = nextCluster,
                    inlineNotice = null,
                    settlement = null,
                    provisionalRank = provisionalRank,
                )
            }
            return
        }
        val settlement =
            session.focusEntryId?.let {
                catalog.resolveEntrySettlement(it, session.collectionIdOrSlug)
            }
        if (settlement != null) {
            updateLiveRankSession(session) {
                session.copy(
                    roundIndex = nextRound,
                    cluster = emptyList(),
                    skippedClusters = emptyList(),
                    inlineNotice = null,
                    settlement = settlement,
                )
            }
        } else {
            _session.value = null
            onShowStatusMessage("Rankings settled for ${session.collectionTitle}")
        }
    }

    private suspend fun selectDeduplicatedNextCluster(
        session: ActiveRankSessionUiState,
        nextRound: Int,
        forceRandomNext: Boolean,
        extraExcluded: Set<String> = emptySet(),
    ): List<RankClusterCandidate> {
        if (session.focusEntryId != null && nextRound >= session.roundCap) {
            return emptyList()
        }
        val primaryPass =
            findUncoveredClusterPass(
                session = session,
                nextRound = nextRound,
                forceRandomNext = forceRandomNext,
                baseExcluded = session.excludedOpponents + extraExcluded,
            )
        if (primaryPass.isNotEmpty() || session.excludedOpponents.isEmpty()) {
            return primaryPass
        }
        return findUncoveredClusterPass(
            session = session,
            nextRound = nextRound,
            forceRandomNext = forceRandomNext,
            baseExcluded = extraExcluded,
        )
    }

    private suspend fun findUncoveredClusterPass(
        session: ActiveRankSessionUiState,
        nextRound: Int,
        forceRandomNext: Boolean,
        baseExcluded: Set<String>,
    ): List<RankClusterCandidate> {
        val primary =
            catalog.selectNextRankCluster(
                collectionIdOrSlug = session.collectionIdOrSlug,
                focusEntryId = session.focusEntryId,
                roundIndex = nextRound,
                forceRandomNext = forceRandomNext,
                maxK = session.targetClusterSize,
                excludedOpponentIds = baseExcluded,
            )
        if (primary.isEmpty() || !isAlreadyCoveredCluster(primary, session.judgedClusters)) {
            return primary
        }
        return if (session.focusEntryId != null) {
            retryFocusedUncoveredCluster(session, nextRound, primary, baseExcluded)
        } else {
            retryGeneralUncoveredCluster(session, nextRound, baseExcluded)
        }
    }

    private suspend fun retryFocusedUncoveredCluster(
        session: ActiveRankSessionUiState,
        nextRound: Int,
        colliding: List<RankClusterCandidate>,
        baseExcluded: Set<String>,
    ): List<RankClusterCandidate> {
        val focusId = session.focusEntryId ?: return emptyList()
        val previouslyFaced =
            session.judgedClusters
                .filter { focusId in it }
                .flatten()
                .filterTo(HashSet()) { it != focusId }
        val collidingOpponents = colliding.mapTo(HashSet()) { it.entryId }.apply { remove(focusId) }
        val fresh =
            catalog.selectNextRankCluster(
                collectionIdOrSlug = session.collectionIdOrSlug,
                focusEntryId = focusId,
                roundIndex = nextRound,
                forceRandomNext = false,
                maxK = session.targetClusterSize,
                excludedOpponentIds = baseExcluded + previouslyFaced + collidingOpponents,
            )
        return fresh
            .takeUnless {
                it.isEmpty() || isAlreadyCoveredCluster(it, session.judgedClusters)
            }
            .orEmpty()
    }

    private suspend fun retryGeneralUncoveredCluster(
        session: ActiveRankSessionUiState,
        nextRound: Int,
        baseExcluded: Set<String>,
    ): List<RankClusterCandidate> {
        for (attempt in 0 until MAX_NON_FOCUSED_COVERED_RETRIES) {
            val cand =
                catalog.selectNextRankCluster(
                    collectionIdOrSlug = session.collectionIdOrSlug,
                    focusEntryId = null,
                    roundIndex = nextRound + attempt,
                    forceRandomNext = true,
                    maxK = session.targetClusterSize,
                    excludedOpponentIds = baseExcluded,
                )
            if (cand.isNotEmpty() && !isAlreadyCoveredCluster(cand, session.judgedClusters)) {
                return cand
            }
        }
        return emptyList()
    }

    private suspend fun selectClusterWithFallback(
        session: ActiveRankSessionUiState,
        roundIndex: Int,
        forceRandomNext: Boolean,
    ): List<RankClusterCandidate> {
        val primary =
            catalog.selectNextRankCluster(
                collectionIdOrSlug = session.collectionIdOrSlug,
                focusEntryId = session.focusEntryId,
                roundIndex = roundIndex,
                forceRandomNext = forceRandomNext,
                maxK = session.targetClusterSize,
                excludedOpponentIds = session.excludedOpponents,
            )
        if (primary.isNotEmpty() || session.excludedOpponents.isEmpty()) {
            return primary
        }
        return catalog.selectNextRankCluster(
            collectionIdOrSlug = session.collectionIdOrSlug,
            focusEntryId = session.focusEntryId,
            roundIndex = roundIndex,
            forceRandomNext = forceRandomNext,
            maxK = session.targetClusterSize,
            excludedOpponentIds = emptySet(),
        )
    }

    private fun updateLiveRankSession(
        expected: ActiveRankSessionUiState,
        transform: (ActiveRankSessionUiState) -> ActiveRankSessionUiState,
    ) {
        _session.update { cur ->
            if (
                cur != null &&
                    cur.collectionIdOrSlug == expected.collectionIdOrSlug &&
                    cur.roundIndex == expected.roundIndex
            ) {
                transform(cur)
            } else {
                cur
            }
        }
    }

    private suspend fun readPreferredClusterSize(): Int {
        val current =
            settingsRepository.latestSettings
                ?: runSuspendCatching { settingsRepository.prewarm() }.getOrNull()
        return (current?.rankClusterSize ?: EpRankingEngine.MAX_K_DEFAULT).coerceIn(
            EpRankingEngine.MIN_K,
            EpRankingEngine.MAX_K_DEFAULT,
        )
    }

    private fun isAlreadyCoveredCluster(
        cluster: List<RankClusterCandidate>,
        judgedClusters: List<Set<String>>,
    ): Boolean {
        val ids = cluster.map { it.entryId }
        return ids.isNotEmpty() && judgedClusters.any { prev -> prev.containsAll(ids) }
    }

    private companion object {
        private const val MIN_RANKABLE_COLLECTION_COUNT = 2
        private const val MAX_NON_FOCUSED_COVERED_RETRIES = 4
    }
}
