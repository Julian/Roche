package com.grayvines.roche.ui.ranking

import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.CollectionRankMeta
import com.grayvines.roche.data.catalog.FocusedRankSessionConfig
import com.grayvines.roche.data.catalog.ProvisionalFocusRank
import com.grayvines.roche.data.catalog.RankCandidatePoolSnapshot
import com.grayvines.roche.data.catalog.RankClusterQuery
import com.grayvines.roche.data.catalog.RankSettlementSummary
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
        val canonicalFocusId = focusEntryId?.let { catalog.followMergedId(it) ?: it }
        val rankMeta = catalog.resolveCollectionRankMeta(collectionIdOrSlug)
        val preferredK = readPreferredClusterSize()
        val initialRoundCap = EpRankingEngine.focusedSafetyRoundCap(preferredK)
        val cluster =
            catalog.selectNextRankCluster(
                collectionIdOrSlug = collectionIdOrSlug,
                focusEntryId = canonicalFocusId,
                roundIndex = 0,
                maxK = preferredK,
                focused = FocusedRankSessionConfig(roundCap = initialRoundCap),
            )
        val nextSession =
            buildInitialRankSession(
                collectionIdOrSlug = collectionIdOrSlug,
                focusEntryId = canonicalFocusId,
                rankMeta = rankMeta,
                preferredK = preferredK,
                initialRoundCap = initialRoundCap,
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
        initialRoundCap: Int,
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
                roundCap = initialRoundCap,
                minRoundsBeforeSettle = 0,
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
                roundCap = initialRoundCap,
                minRoundsBeforeSettle = 0,
                targetClusterSize = preferredK,
                loadedMaxK = preferredK,
                collectionMemberCount = it.totalCount.coerceAtLeast(memberCount),
                cluster = emptyList(),
                settlement = it,
                provisionalRank = it.toProvisionalFocusRankOrNull(),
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
                        roundCap = it.resolvedResizedRoundCap(clampedK),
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
                catalog = catalog,
                session = session,
                nextRound = session.roundIndex,
                forceRandomNext = false,
                extraExcluded = session.skippedOpponents,
                bypassSettlement = true,
            )
        val reloaded =
            if (initialReload.size >= clampedK || session.skippedOpponents.isEmpty()) {
                initialReload
            } else {
                val fallbackReload =
                    selectDeduplicatedNextCluster(
                        catalog = catalog,
                        session = session,
                        nextRound = session.roundIndex,
                        forceRandomNext = false,
                        extraExcluded = emptySet(),
                        bypassSettlement = true,
                    )
                if (fallbackReload.size > initialReload.size) fallbackReload else initialReload
            }
        updateLiveRankSession(session) { cur ->
            cur.copy(
                roundCap = session.roundCap,
                targetClusterSize = clampedK,
                loadedMaxK = if (reloaded.isNotEmpty()) reloaded.size else cur.loadedMaxK,
                cluster = reloaded.ifEmpty { cur.cluster },
                skippedOpponents = emptySet(),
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
                previousRoundCap = session.roundCap,
                previousMinRoundsBeforeSettle = session.minRoundsBeforeSettle,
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
                roundCap =
                    if (lastStep.previousRoundCap > 0) lastStep.previousRoundCap else cur.roundCap,
                minRoundsBeforeSettle = lastStep.previousMinRoundsBeforeSettle,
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
                    provisionalRank = settlement.toProvisionalFocusRankOrNull(),
                )
            }
        } else {
            _session.value = null
        }
    }

    suspend fun keepRefining() {
        val session = _session.value ?: return
        val maxRounds = EpRankingEngine.MAX_FOCUSED_CUSTOM_ROUNDS
        if (session.roundIndex >= maxRounds) {
            onShowStatusMessage("Maximum refinement rounds reached")
            return
        }
        val extendedCap =
            (session.roundIndex + EpRankingEngine.FOCUSED_REFINE_EXTENSION_ROUNDS).coerceAtMost(
                maxRounds
            )
        val nextMinRounds =
            (session.roundIndex + EpRankingEngine.FOCUSED_REFINE_MIN_EXTRA_ROUNDS).coerceAtMost(
                extendedCap
            )
        val refinedSession =
            session.copy(
                roundCap = extendedCap,
                minRoundsBeforeSettle = nextMinRounds,
                judgedClusters = emptyList(),
            )
        val nextCluster =
            selectClusterWithFallback(
                catalog = catalog,
                session = refinedSession,
                roundIndex = session.roundIndex,
                forceRandomNext = false,
                bypassSettlement = true,
            )
        if (nextCluster.isEmpty()) {
            onShowStatusMessage("No more entries available to compare")
            return
        }
        val provisionalRank =
            session.focusEntryId?.let {
                catalog.resolveProvisionalFocusRank(session.collectionIdOrSlug, it)
            }
        updateLiveRankSession(session) { cur ->
            cur.copy(
                roundCap = extendedCap,
                minRoundsBeforeSettle = nextMinRounds,
                loadedMaxK = cur.targetClusterSize,
                cluster = nextCluster,
                judgedClusters = emptyList(),
                skippedOpponents = emptySet(),
                skippedClusters = emptyList(),
                inlineNotice = null,
                settlement = null,
                provisionalRank = provisionalRank,
            )
        }
    }

    private suspend fun advanceRankSession(
        session: ActiveRankSessionUiState,
        forceRandomNext: Boolean,
    ) {
        val nextRound = session.roundIndex + 1
        val nextCluster =
            selectDeduplicatedNextCluster(
                catalog = catalog,
                session = session,
                nextRound = nextRound,
                forceRandomNext = forceRandomNext,
            )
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
                    provisionalRank = settlement.toProvisionalFocusRankOrNull(),
                )
            }
        } else {
            _session.value = null
            onShowStatusMessage("Rankings settled for ${session.collectionTitle}")
        }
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
}

private const val MIN_RANKABLE_COLLECTION_COUNT = 2
private const val MAX_NON_FOCUSED_COVERED_RETRIES = 4
private const val MAX_FOCUSED_COVERED_RETRIES = 12

internal fun RankSettlementSummary.toProvisionalFocusRankOrNull(): ProvisionalFocusRank? = takeIf {
    it.isCompared
}
    ?.let {
        ProvisionalFocusRank(
            rank = it.rank,
            totalCount = it.totalCount,
            tier = it.tier,
            comparedCount = it.comparedCount,
            isCompared = it.isCompared,
        )
    }

internal suspend fun selectDeduplicatedNextCluster(
    catalog: CatalogStore,
    session: ActiveRankSessionUiState,
    nextRound: Int,
    forceRandomNext: Boolean,
    extraExcluded: Set<String> = emptySet(),
    bypassSettlement: Boolean = false,
): List<RankClusterCandidate> {
    val hitCap =
        !bypassSettlement &&
            session.focusEntryId != null &&
            session.roundCap > 0 &&
            nextRound >= session.roundCap
    if (hitCap) return emptyList()
    val baseExcluded = session.excludedOpponents + extraExcluded
    val snapshot =
        catalog.loadRankCandidatePoolSnapshot(
            collectionIdOrSlug = session.collectionIdOrSlug,
            focusEntryId = session.focusEntryId,
            excludedSamplePadding = baseExcluded.size,
        ) ?: return emptyList()
    val primaryPass =
        findUncoveredClusterPass(
            catalog = catalog,
            snapshot = snapshot,
            session = session,
            nextRound = nextRound,
            forceRandomNext = forceRandomNext,
            baseExcluded = baseExcluded,
            bypassSettlement = bypassSettlement,
            allowCoveredFallback = session.excludedOpponents.isEmpty(),
        )
    val chosen =
        if (
            shouldFallbackWithoutExclusions(
                snapshot = snapshot,
                session = session,
                primaryPass = primaryPass,
                baseExcluded = baseExcluded,
                bypassSettlement = bypassSettlement,
            )
        ) {
            findUncoveredClusterPass(
                catalog = catalog,
                snapshot = snapshot,
                session = session,
                nextRound = nextRound,
                forceRandomNext = forceRandomNext,
                baseExcluded = extraExcluded,
                bypassSettlement = bypassSettlement,
                allowCoveredFallback = true,
            )
        } else {
            primaryPass
        }
    if (chosen.orderedIds.size < EpRankingEngine.MIN_K) return emptyList()
    return catalog.hydrateRankCandidates(
        winningIds = chosen.orderedIds,
        priorityIds = chosen.priorityIds,
        scores = snapshot.scores,
    )
}

private fun shouldFallbackWithoutExclusions(
    snapshot: RankCandidatePoolSnapshot,
    session: ActiveRankSessionUiState,
    primaryPass: EpRankingEngine.SelectedCluster,
    baseExcluded: Set<String>,
    bypassSettlement: Boolean,
): Boolean {
    val needsRetry =
        primaryPass.orderedIds.size < EpRankingEngine.MIN_K &&
            session.excludedOpponents.isNotEmpty()
    val focusId = snapshot.resolvedFocusId ?: session.focusEntryId
    val reasonAllowsFallback =
        when (primaryPass.settlementReason) {
            null,
            EpRankingEngine.FocusedSettlementReason.INSUFFICIENT_ITEMS -> true
            EpRankingEngine.FocusedSettlementReason.NO_CONFUSABLE_PEERS ->
                focusId != null &&
                    allUnfacedOpponentsExcluded(snapshot, session, focusId, baseExcluded)
            else -> false
        }
    return needsRetry && (focusId == null || bypassSettlement || reasonAllowsFallback)
}

private fun allUnfacedOpponentsExcluded(
    snapshot: RankCandidatePoolSnapshot,
    session: ActiveRankSessionUiState,
    focusId: String,
    baseExcluded: Set<String>,
): Boolean {
    val faced = session.sessionFacedIds().toHashSet()
    return snapshot.memberIds.all { id -> id == focusId || id in faced || id in baseExcluded }
}

private fun findUncoveredClusterPass(
    catalog: CatalogStore,
    snapshot: RankCandidatePoolSnapshot,
    session: ActiveRankSessionUiState,
    nextRound: Int,
    forceRandomNext: Boolean,
    baseExcluded: Set<String>,
    bypassSettlement: Boolean,
    allowCoveredFallback: Boolean,
): EpRankingEngine.SelectedCluster {
    val primary =
        catalog.selectClusterIdsFromSnapshot(
            snapshot = snapshot,
            query =
                RankClusterQuery(
                    focusEntryId = snapshot.resolvedFocusId,
                    roundIndex = nextRound,
                    forceRandomNext = forceRandomNext,
                    maxK = session.targetClusterSize,
                    excludedOpponentIds = baseExcluded,
                    focused = session.toFocusedRankConfig(bypassSettlement = bypassSettlement),
                ),
        )
    if (
        primary.orderedIds.size < EpRankingEngine.MIN_K ||
            !isAlreadyCoveredIds(primary.orderedIds, session.judgedClusters)
    ) {
        return primary
    }
    return if (session.focusEntryId != null) {
        retryFocusedUncoveredCluster(
            catalog = catalog,
            snapshot = snapshot,
            session = session,
            nextRound = nextRound,
            initialColliding = primary,
            baseExcluded = baseExcluded,
            bypassSettlement = bypassSettlement,
            allowCoveredFallback = allowCoveredFallback,
        )
    } else {
        retryGeneralUncoveredCluster(
            catalog = catalog,
            snapshot = snapshot,
            session = session,
            nextRound = nextRound,
            forceRandomNext = forceRandomNext,
            baseExcluded = baseExcluded,
        )
    }
}

private data class FocusedRetryContext(
    val catalog: CatalogStore,
    val snapshot: RankCandidatePoolSnapshot,
    val session: ActiveRankSessionUiState,
    val focusId: String,
    val nextRound: Int,
    val initialColliding: EpRankingEngine.SelectedCluster,
    val bypassSettlement: Boolean,
    val extendingRefinement: Boolean,
    val useCoveredFallback: Boolean,
)

private fun retryFocusedUncoveredCluster(
    catalog: CatalogStore,
    snapshot: RankCandidatePoolSnapshot,
    session: ActiveRankSessionUiState,
    nextRound: Int,
    initialColliding: EpRankingEngine.SelectedCluster,
    baseExcluded: Set<String>,
    bypassSettlement: Boolean,
    allowCoveredFallback: Boolean,
): EpRankingEngine.SelectedCluster {
    val focusId =
        snapshot.resolvedFocusId
            ?: session.focusEntryId
            ?: return EpRankingEngine.SelectedCluster(emptyList(), emptyList())
    val extendingRefinement = bypassSettlement || nextRound < session.minRoundsBeforeSettle
    val useCoveredFallback = extendingRefinement && allowCoveredFallback
    val ctx =
        FocusedRetryContext(
            catalog = catalog,
            snapshot = snapshot,
            session = session,
            focusId = focusId,
            nextRound = nextRound,
            initialColliding = initialColliding,
            bypassSettlement = bypassSettlement,
            extendingRefinement = extendingRefinement,
            useCoveredFallback = useCoveredFallback,
        )
    return executeFocusedRetryLoop(ctx, baseExcluded)
}

private fun executeFocusedRetryLoop(
    ctx: FocusedRetryContext,
    baseExcluded: Set<String>,
): EpRankingEngine.SelectedCluster {
    val fallbackCluster =
        if (ctx.useCoveredFallback) {
            ctx.initialColliding
        } else {
            EpRankingEngine.SelectedCluster(emptyList(), emptyList())
        }
    val retryExcluded = LinkedHashSet<String>(baseExcluded)
    var coveredIds = ctx.initialColliding.orderedIds
    var relaxed = false
    var resolved: EpRankingEngine.SelectedCluster? = null
    var attempt = 0

    while (resolved == null && attempt < MAX_FOCUSED_COVERED_RETRIES) {
        attempt += 1
        val added = collectCollidingOpponents(coveredIds, ctx.focusId, retryExcluded)
        if (!added) {
            resolved = fallbackCluster
        } else {
            val (cand, nextRelaxed) =
                probeFocusedWithRelaxation(ctx, retryExcluded, alreadyRelaxed = relaxed)
            relaxed = nextRelaxed
            resolved = classifyFocusedRetryCandidate(ctx, cand)
            if (resolved == null) coveredIds = cand.orderedIds
        }
    }
    return resolved ?: fallbackCluster
}

private fun classifyFocusedRetryCandidate(
    ctx: FocusedRetryContext,
    cand: EpRankingEngine.SelectedCluster,
): EpRankingEngine.SelectedCluster? =
    when {
        cand.orderedIds.size < EpRankingEngine.MIN_K ->
            if (ctx.useCoveredFallback) ctx.initialColliding else cand
        !isAlreadyCoveredIds(cand.orderedIds, ctx.session.judgedClusters) -> cand
        else -> null
    }

private fun probeFocusedWithRelaxation(
    ctx: FocusedRetryContext,
    excludedIds: Set<String>,
    alreadyRelaxed: Boolean,
): Pair<EpRankingEngine.SelectedCluster, Boolean> {
    val minConf = if (alreadyRelaxed) 0.0 else EpRankingEngine.MIN_CONFUSABILITY
    val bypass = alreadyRelaxed || ctx.bypassSettlement
    val initial = selectFocusedProbe(ctx, excludedIds, minConf, bypass)
    val shouldRelax =
        initial.orderedIds.size < EpRankingEngine.MIN_K &&
            ctx.extendingRefinement &&
            !alreadyRelaxed
    return if (shouldRelax) {
        selectFocusedProbe(ctx, excludedIds, minConfusability = 0.0, bypassSettlement = true) to
            true
    } else {
        initial to alreadyRelaxed
    }
}

private fun collectCollidingOpponents(
    coveredIds: List<String>,
    focusId: String,
    outExcluded: MutableSet<String>,
): Boolean {
    var addedAny = false
    for (id in coveredIds) {
        if (id != focusId && outExcluded.add(id)) {
            addedAny = true
        }
    }
    return addedAny
}

private fun selectFocusedProbe(
    ctx: FocusedRetryContext,
    excludedIds: Set<String>,
    minConfusability: Double,
    bypassSettlement: Boolean,
): EpRankingEngine.SelectedCluster =
    ctx.catalog.selectClusterIdsFromSnapshot(
        snapshot = ctx.snapshot,
        query =
            RankClusterQuery(
                focusEntryId = ctx.focusId,
                roundIndex = ctx.nextRound,
                forceRandomNext = false,
                maxK = ctx.session.targetClusterSize,
                excludedOpponentIds = excludedIds,
                minConfusability = minConfusability,
                focused = ctx.session.toFocusedRankConfig(bypassSettlement = bypassSettlement),
            ),
    )

private fun retryGeneralUncoveredCluster(
    catalog: CatalogStore,
    snapshot: RankCandidatePoolSnapshot,
    session: ActiveRankSessionUiState,
    nextRound: Int,
    forceRandomNext: Boolean,
    baseExcluded: Set<String>,
): EpRankingEngine.SelectedCluster {
    val minConfs =
        if (forceRandomNext) {
            listOf(EpRankingEngine.MIN_CONFUSABILITY, 0.0)
        } else {
            listOf(EpRankingEngine.MIN_CONFUSABILITY)
        }
    for (minConf in minConfs) {
        repeat(MAX_NON_FOCUSED_COVERED_RETRIES) { attempt ->
            val cand =
                catalog.selectClusterIdsFromSnapshot(
                    snapshot = snapshot,
                    query =
                        RankClusterQuery(
                            focusEntryId = null,
                            roundIndex = nextRound + attempt,
                            forceRandomNext = true,
                            maxK = session.targetClusterSize,
                            excludedOpponentIds = baseExcluded,
                            minConfusability = minConf,
                            unrestrictedRandomSeed = true,
                        ),
                )
            if (
                cand.orderedIds.size >= EpRankingEngine.MIN_K &&
                    !isAlreadyCoveredIds(cand.orderedIds, session.judgedClusters)
            ) {
                return cand
            }
        }
    }
    return EpRankingEngine.SelectedCluster(emptyList(), emptyList())
}

internal suspend fun selectClusterWithFallback(
    catalog: CatalogStore,
    session: ActiveRankSessionUiState,
    roundIndex: Int,
    forceRandomNext: Boolean,
    bypassSettlement: Boolean,
): List<RankClusterCandidate> {
    val snapshot =
        catalog.loadRankCandidatePoolSnapshot(
            collectionIdOrSlug = session.collectionIdOrSlug,
            focusEntryId = session.focusEntryId,
            excludedSamplePadding = session.excludedOpponents.size,
        ) ?: return emptyList()
    val focusedConfig = session.toFocusedRankConfig(bypassSettlement = bypassSettlement)
    val primary =
        catalog.selectClusterIdsFromSnapshot(
            snapshot = snapshot,
            query =
                RankClusterQuery(
                    focusEntryId = snapshot.resolvedFocusId,
                    roundIndex = roundIndex,
                    forceRandomNext = forceRandomNext,
                    maxK = session.targetClusterSize,
                    excludedOpponentIds = session.excludedOpponents,
                    focused = focusedConfig,
                ),
        )
    val chosen =
        if (
            primary.orderedIds.size >= EpRankingEngine.MIN_K || session.excludedOpponents.isEmpty()
        ) {
            primary
        } else {
            catalog.selectClusterIdsFromSnapshot(
                snapshot = snapshot,
                query =
                    RankClusterQuery(
                        focusEntryId = snapshot.resolvedFocusId,
                        roundIndex = roundIndex,
                        forceRandomNext = forceRandomNext,
                        maxK = session.targetClusterSize,
                        excludedOpponentIds = emptySet(),
                        focused = focusedConfig,
                    ),
            )
        }
    if (chosen.orderedIds.size < EpRankingEngine.MIN_K) return emptyList()
    return catalog.hydrateRankCandidates(
        winningIds = chosen.orderedIds,
        priorityIds = chosen.priorityIds,
        scores = snapshot.scores,
    )
}

private fun isAlreadyCoveredIds(
    ids: List<String>,
    judgedClusters: List<Set<String>>,
): Boolean = ids.isNotEmpty() && judgedClusters.any { prev -> prev.containsAll(ids) }
