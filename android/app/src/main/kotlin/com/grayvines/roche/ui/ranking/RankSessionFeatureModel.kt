package com.grayvines.roche.ui.ranking

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.STARRED_SLUG
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.CollectionRankMeta
import com.grayvines.roche.data.catalog.FocusedRankSessionConfig
import com.grayvines.roche.data.catalog.ProvisionalFocusRank
import com.grayvines.roche.data.catalog.RankCandidatePoolSnapshot
import com.grayvines.roche.data.catalog.RankClusterQuery
import com.grayvines.roche.data.catalog.RankSettlementSummary
import com.grayvines.roche.data.catalog.formatKindFilteredCollectionTitle
import com.grayvines.roche.data.catalog.resolveImplicitWantKindFilter
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ranking.EpRankingEngine
import com.grayvines.roche.ranking.RankClusterCandidate
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal interface RankSessionMetadataEnricher {
    suspend fun claimNeedyEntryIds(entryIds: List<String>): List<String>

    suspend fun enrichClaimedEntries(entryIds: List<String>)
}

internal class RankSessionFeatureModel(
    private val scope: CoroutineScope,
    private val catalog: CatalogStore,
    private val settingsRepository: SettingsRepository,
    private val onShowStatusMessage: (String) -> Unit,
    private val onSessionOpened: () -> Unit = {},
    private val runSerialized: suspend (suspend () -> Unit) -> Unit = { block -> block() },
    private val metadataEnricher: RankSessionMetadataEnricher? = null,
    private val entriesStampFlow: Flow<Long>? = null,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val _session = MutableStateFlow<ActiveRankSessionUiState?>(null)
    val session: StateFlow<ActiveRankSessionUiState?> = _session.asStateFlow()
    private var nextSessionId: Long = 1L
    private val sessionJobsLock = Any()
    private val sessionJobs = ArrayList<Job>()

    fun dispatch(action: RankSessionAction) {
        when (action) {
            RankSessionAction.Close -> closeSession()
            RankSessionAction.DismissInlineNotice -> dismissInlineNotice()
            else -> scope.launch { runSerialized { executeRankAction(action) } }
        }
    }

    fun closeSession() {
        _session.value = null
        cancelSessionBackgroundJobs()
    }

    fun dismissInlineNotice() {
        _session.update { it?.copy(inlineNotice = null) }
    }

    private fun cancelSessionBackgroundJobs() {
        val jobsToCancel =
            synchronized(sessionJobsLock) { sessionJobs.toList().also { sessionJobs.clear() } }
        jobsToCancel.forEach(Job::cancel)
    }

    private fun trackSessionJob(sessionId: Long, job: Job) {
        val stale =
            synchronized(sessionJobsLock) {
                val active = _session.value?.sessionId == sessionId
                if (active) {
                    sessionJobs.removeAll { it.isCompleted }
                    sessionJobs.add(job)
                }
                !active
            }
        if (stale) job.cancel()
    }

    private fun startEntriesRefreshObserver(sessionId: Long) {
        val stampFlow = entriesStampFlow ?: return
        val job = scope.launch {
            stampFlow.drop(1).collect {
                val live = _session.value
                if (live != null && live.sessionId == sessionId) {
                    val ids = collectSessionCandidateIds(live).toSet()
                    if (ids.isNotEmpty()) {
                        refreshActiveSessionMetadata(sessionId, ids)
                    }
                }
            }
        }
        trackSessionJob(sessionId, job)
    }

    suspend fun startSession(
        collectionIdOrSlug: String,
        focusEntryId: String?,
        kindFilter: EntryKind? = null,
    ) {
        when (openSessionOutcome(collectionIdOrSlug, focusEntryId, kindFilter)) {
            RankSessionOpenOutcome.OPENED -> Unit
            RankSessionOpenOutcome.BLOCKED_STARRED ->
                onShowStatusMessage("Starred cannot be ranked")
            RankSessionOpenOutcome.BLOCKED_MIXED_KIND ->
                onShowStatusMessage("Filter by Media Type to rank a mixed-kind list")
            RankSessionOpenOutcome.INSUFFICIENT_ENTRIES ->
                onShowStatusMessage("Need at least 2 entries in this list to compare")
        }
    }

    suspend fun openSession(
        collectionIdOrSlug: String,
        focusEntryId: String?,
        kindFilter: EntryKind? = null,
    ): Boolean =
        openSessionOutcome(collectionIdOrSlug, focusEntryId, kindFilter) ==
            RankSessionOpenOutcome.OPENED

    private suspend fun openSessionOutcome(
        collectionIdOrSlug: String,
        focusEntryId: String?,
        kindFilter: EntryKind?,
    ): RankSessionOpenOutcome {
        if (isStarredCollectionTarget(collectionIdOrSlug)) {
            return RankSessionOpenOutcome.BLOCKED_STARRED
        }
        val canonicalFocusId = focusEntryId?.let { catalog.followMergedId(it) ?: it }
        val target =
            resolveRankSessionTarget(catalog, collectionIdOrSlug, canonicalFocusId, kindFilter)
        if (target.failure != null) return target.failure
        val preferredK = readPreferredClusterSize()
        val initialRoundCap = EpRankingEngine.focusedSafetyRoundCap(preferredK)
        val cluster =
            catalog.selectNextRankCluster(
                collectionIdOrSlug = collectionIdOrSlug,
                focusEntryId = canonicalFocusId,
                roundIndex = 0,
                maxK = preferredK,
                focused = FocusedRankSessionConfig(roundCap = initialRoundCap),
                kindFilter = target.effectiveKindFilter,
            )
        val nextSession =
            buildInitialRankSession(
                catalog = catalog,
                sessionId = nextSessionId++,
                collectionIdOrSlug = collectionIdOrSlug,
                focusEntryId = canonicalFocusId,
                kindFilter = target.effectiveKindFilter,
                rankMeta = target.rankMeta,
                preferredK = preferredK,
                initialRoundCap = initialRoundCap,
                cluster = cluster,
            )
        if (nextSession == null) return RankSessionOpenOutcome.INSUFFICIENT_ENTRIES
        cancelSessionBackgroundJobs()
        _session.value = nextSession
        onSessionOpened()
        startEntriesRefreshObserver(nextSession.sessionId)
        scheduleMetadataEnrichment(nextSession)
        return RankSessionOpenOutcome.OPENED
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
        val reloaded =
            withContext(computeDispatcher) {
                reloadClusterForResizedK(catalog, session, clampedK)
            }
        updateLiveRankSession(session) { cur ->
            cur.copy(
                roundCap = session.roundCap,
                targetClusterSize = clampedK,
                loadedMaxK = if (reloaded.isNotEmpty()) reloaded.size else cur.loadedMaxK,
                cluster = reloaded.ifEmpty { cur.cluster },
                skippedOpponents = emptySet(),
                inlineNotice = null,
                settlement = null,
            )
        }
        _session.value?.let(::scheduleMetadataEnrichment)
    }

    suspend fun submitCluster(
        ordering: List<List<String>>,
        excludedEntryIds: Set<String> = emptySet(),
        expectedRoundIndex: Int? = null,
    ) {
        val session = _session.value ?: return
        if (expectedRoundIndex != null && expectedRoundIndex != session.roundIndex) return
        updateLiveRankSession(session) { it.copy(isSubmitting = true, inlineNotice = null) }
        try {
            val compId = runSuspendCatching {
                catalog.recordComparison(
                    ordering = ordering,
                    scopeCollectionId = session.scopeCollectionId,
                )
            }
                .getOrElse { err ->
                    showSessionInlineNotice(session, "Invalid ordering (${err.message ?: "error"})")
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
                        excludedOpponents = nextExcluded,
                        history = session.history + undoStep,
                        isSubmitting = false,
                    ),
                forceRandomNext = false,
            )
        } finally {
            updateLiveRankSession(session) { it.copy(isSubmitting = false) }
        }
    }

    suspend fun skipCluster(
        activeEntryIds: List<String> = emptyList(),
        manualExcludedIds: Set<String> = emptySet(),
    ) {
        val session = _session.value ?: return
        val chosen =
            withContext(computeDispatcher) {
                RankSkipClusterSelector.selectAlternate(
                    catalog = catalog,
                    session = session,
                    activeEntryIds = activeEntryIds,
                    manualExcludedIds = manualExcludedIds,
                )
            }
        if (chosen == null) {
            val notice =
                RankSkipClusterSelector.buildNoAlternateNotice(
                    session = session,
                    activeEntryIds = activeEntryIds,
                    manualExcludedIds = manualExcludedIds,
                )
            showSessionInlineNotice(session, notice)
            return
        }
        updateLiveRankSession(session) { cur ->
            cur.copy(
                loadedMaxK = chosen.cluster.size,
                cluster = chosen.cluster,
                skippedOpponents = chosen.skippedOpponents,
                skippedClusters = chosen.skippedClusters,
                excludedOpponents = chosen.excludedOpponents,
                skipCount = cur.skipCount + 1,
                inlineNotice = null,
                settlement = null,
            )
        }
        _session.value?.let(::scheduleMetadataEnrichment)
    }

    suspend fun undoLastRound() {
        val session = _session.value ?: return
        val lastStep = session.history.lastOrNull() ?: return
        runSuspendCatching { catalog.deleteComparison(lastStep.comparisonId) }
            .onFailure { err ->
                showSessionInlineNotice(session, "Could not undo round (${err.message ?: "error"})")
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
                catalog.resolveProvisionalFocusRank(
                    collectionIdOrSlug = session.collectionIdOrSlug,
                    focusEntryId = it,
                    kindFilter = session.kindFilter,
                )
            }
        val refreshedPreviousCluster = catalog.refreshRankCandidates(lastStep.previousCluster)
        updateLiveRankSession(session) { cur ->
            cur.copy(
                roundIndex = lastStep.previousRoundIndex,
                roundCap =
                    if (lastStep.previousRoundCap > 0) lastStep.previousRoundCap else cur.roundCap,
                minRoundsBeforeSettle = lastStep.previousMinRoundsBeforeSettle,
                targetClusterSize = restoredK,
                loadedMaxK = lastStep.previousLoadedMaxK,
                cluster = refreshedPreviousCluster,
                judgedClusters = lastStep.previousJudgedClusters,
                skippedOpponents = emptySet(),
                excludedOpponents = lastStep.previousExcludedOpponents,
                history = cur.history.dropLast(1),
                inlineNotice = null,
                settlement = null,
                provisionalRank = provisionalRank,
            )
        }
        _session.value?.let(::scheduleMetadataEnrichment)
    }

    suspend fun finishEarly() {
        val session = _session.value ?: return
        val settlement =
            session.focusEntryId?.let {
                catalog.resolveEntrySettlement(
                    entryId = it,
                    preferredCollectionIdOrSlug = session.collectionIdOrSlug,
                    kindFilter = session.kindFilter,
                )
            }
        if (settlement != null) {
            updateLiveRankSession(session) { cur ->
                cur.copy(
                    cluster = emptyList(),
                    inlineNotice = null,
                    settlement = settlement,
                    provisionalRank = settlement.toProvisionalFocusRankOrNull(),
                )
            }
            _session.value?.let(::scheduleMetadataEnrichment)
        } else {
            _session.value = null
            cancelSessionBackgroundJobs()
        }
    }

    suspend fun keepRefining() {
        val session = _session.value ?: return
        val maxRounds = EpRankingEngine.MAX_FOCUSED_CUSTOM_ROUNDS
        if (session.roundIndex >= maxRounds) {
            showSessionInlineNotice(session, "Maximum refinement rounds reached")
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
            withContext(computeDispatcher) {
                selectClusterWithFallback(
                    catalog = catalog,
                    session = refinedSession,
                    roundIndex = session.roundIndex,
                    forceRandomNext = false,
                    bypassSettlement = true,
                )
            }
        if (nextCluster.isEmpty()) {
            showSessionInlineNotice(session, "No more entries available to compare")
            return
        }
        val chosenIds = nextCluster.mapTo(HashSet(nextCluster.size)) { it.entryId }
        val provisionalRank =
            session.focusEntryId?.let {
                catalog.resolveProvisionalFocusRank(
                    collectionIdOrSlug = session.collectionIdOrSlug,
                    focusEntryId = it,
                    kindFilter = session.kindFilter,
                )
            }
        updateLiveRankSession(session) { cur ->
            cur.copy(
                roundCap = extendedCap,
                minRoundsBeforeSettle = nextMinRounds,
                loadedMaxK = nextCluster.size,
                cluster = nextCluster,
                judgedClusters = emptyList(),
                skippedOpponents = emptySet(),
                excludedOpponents = cur.excludedOpponents - chosenIds,
                inlineNotice = null,
                settlement = null,
                provisionalRank = provisionalRank,
            )
        }
        _session.value?.let(::scheduleMetadataEnrichment)
    }

    private suspend fun advanceRankSession(
        session: ActiveRankSessionUiState,
        forceRandomNext: Boolean,
    ) {
        val nextRound = session.roundIndex + 1
        val nextCluster =
            withContext(computeDispatcher) {
                selectDeduplicatedNextCluster(
                    catalog = catalog,
                    session = session,
                    nextRound = nextRound,
                    forceRandomNext = forceRandomNext,
                )
            }
        if (nextCluster.isEmpty()) {
            finishOrSettleRankSession(session, nextRound)
            return
        }
        val chosenIds = nextCluster.mapTo(HashSet(nextCluster.size)) { it.entryId }
        val provisionalRank =
            session.focusEntryId?.let {
                catalog.resolveProvisionalFocusRank(
                    collectionIdOrSlug = session.collectionIdOrSlug,
                    focusEntryId = it,
                    kindFilter = session.kindFilter,
                )
            }
        updateLiveRankSession(session) { cur ->
            session.copy(
                roundIndex = nextRound,
                loadedMaxK = nextCluster.size,
                cluster = nextCluster,
                excludedOpponents = session.excludedOpponents - chosenIds,
                inlineNotice = null,
                settlement = null,
                provisionalRank = provisionalRank,
                enrichingEntryIds = cur.enrichingEntryIds,
                isSubmitting = false,
            )
        }
        _session.value?.let(::scheduleMetadataEnrichment)
    }

    private suspend fun finishOrSettleRankSession(
        session: ActiveRankSessionUiState,
        nextRound: Int,
    ) {
        val settlement =
            session.focusEntryId?.let {
                catalog.resolveEntrySettlement(
                    entryId = it,
                    preferredCollectionIdOrSlug = session.collectionIdOrSlug,
                    kindFilter = session.kindFilter,
                )
            }
        if (settlement != null) {
            updateLiveRankSession(session) { cur ->
                session.copy(
                    roundIndex = nextRound,
                    loadedMaxK = 0,
                    cluster = emptyList(),
                    inlineNotice = null,
                    settlement = settlement,
                    provisionalRank = settlement.toProvisionalFocusRankOrNull(),
                    enrichingEntryIds = cur.enrichingEntryIds,
                    isSubmitting = false,
                )
            }
            _session.value?.let(::scheduleMetadataEnrichment)
        } else {
            _session.value = null
            cancelSessionBackgroundJobs()
            onShowStatusMessage("Rankings settled for ${session.collectionTitle}")
        }
    }

    private fun scheduleMetadataEnrichment(session: ActiveRankSessionUiState) {
        val enricher = metadataEnricher ?: return
        val candidateIds = collectSessionCandidateIds(session)
        if (candidateIds.isEmpty()) return
        val expectedSessionId = session.sessionId
        val job = scope.launch {
            val needyIds = runSuspendCatching {
                enricher.claimNeedyEntryIds(candidateIds)
            }
                .getOrDefault(emptyList())
            if (needyIds.isNotEmpty()) {
                val needySet = needyIds.toSet()
                _session.update { cur ->
                    if (cur?.sessionId == expectedSessionId) {
                        cur.copy(enrichingEntryIds = cur.enrichingEntryIds + needySet)
                    } else {
                        cur
                    }
                }
                try {
                    runSuspendCatching { enricher.enrichClaimedEntries(needyIds) }
                    refreshActiveSessionMetadata(expectedSessionId, needySet)
                } finally {
                    _session.update { cur ->
                        if (cur?.sessionId == expectedSessionId) {
                            cur.copy(enrichingEntryIds = cur.enrichingEntryIds - needySet)
                        } else {
                            cur
                        }
                    }
                }
            }
        }
        trackSessionJob(expectedSessionId, job)
    }

    private suspend fun refreshActiveSessionMetadata(
        expectedSessionId: Long,
        enrichedIds: Set<String>,
    ) {
        val cur = _session.value?.takeIf { it.sessionId == expectedSessionId } ?: return
        val reloaded = loadRefreshedSessionMetadata(catalog, cur, enrichedIds)
        _session.update { live ->
            applyRefreshedSessionMetadata(live, expectedSessionId, cur, reloaded)
        }
    }

    private fun showSessionInlineNotice(expected: ActiveRankSessionUiState, message: String) {
        updateLiveRankSession(expected) { cur ->
            cur.copy(
                inlineNotice = message,
                inlineNoticeSequence = cur.inlineNoticeSequence + 1L,
            )
        }
    }

    private fun updateLiveRankSession(
        expected: ActiveRankSessionUiState,
        transform: (ActiveRankSessionUiState) -> ActiveRankSessionUiState,
    ) {
        _session.update { cur ->
            if (cur != null && isMatchingLiveSession(cur, expected)) {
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

internal enum class RankSessionOpenOutcome {
    OPENED,
    BLOCKED_STARRED,
    BLOCKED_MIXED_KIND,
    INSUFFICIENT_ENTRIES,
}

internal data class ResolvedRankSessionTarget(
    val rankMeta: CollectionRankMeta? = null,
    val effectiveKindFilter: EntryKind? = null,
    val failure: RankSessionOpenOutcome? = null,
)

internal suspend fun resolveRankSessionTarget(
    catalog: CatalogStore,
    collectionIdOrSlug: String,
    canonicalFocusId: String?,
    requestedKindFilter: EntryKind?,
): ResolvedRankSessionTarget {
    val initialKindFilter = requestedKindFilter ?: resolveImplicitWantKindFilter(collectionIdOrSlug)
    val initialMeta =
        catalog.resolveCollectionRankMeta(
            collectionIdOrSlug = collectionIdOrSlug,
            includeMemberCount = true,
            kindFilter = initialKindFilter,
        )
    if (initialMeta?.collectionId == STARRED_COLLECTION_ID) {
        return ResolvedRankSessionTarget(failure = RankSessionOpenOutcome.BLOCKED_STARRED)
    }
    if (initialKindFilter != null || initialMeta?.isMixedKindManualList != true) {
        return ResolvedRankSessionTarget(
            rankMeta = initialMeta,
            effectiveKindFilter = initialKindFilter,
        )
    }
    val focusKind = canonicalFocusId?.let { catalog.resolveEntryKind(it) }
    if (focusKind == null) {
        return ResolvedRankSessionTarget(failure = RankSessionOpenOutcome.BLOCKED_MIXED_KIND)
    }
    val scopedMeta =
        catalog.resolveCollectionRankMeta(
            collectionIdOrSlug = collectionIdOrSlug,
            includeMemberCount = true,
            kindFilter = focusKind,
        )
    return ResolvedRankSessionTarget(rankMeta = scopedMeta, effectiveKindFilter = focusKind)
}

internal fun isStarredCollectionTarget(collectionIdOrSlug: String): Boolean {
    val clean = collectionIdOrSlug.trim()
    return clean.equals(STARRED_COLLECTION_ID, ignoreCase = true) ||
        clean.equals(STARRED_SLUG, ignoreCase = true)
}

internal suspend fun buildInitialRankSession(
    catalog: CatalogStore,
    sessionId: Long,
    collectionIdOrSlug: String,
    focusEntryId: String?,
    kindFilter: EntryKind?,
    rankMeta: CollectionRankMeta?,
    preferredK: Int,
    initialRoundCap: Int,
    cluster: List<RankClusterCandidate>,
): ActiveRankSessionUiState? {
    val scopeId = rankMeta?.scopeCollectionId
    val title = resolveRankSessionTitle(rankMeta?.title, kindFilter)
    val memberCount = (rankMeta?.memberCount ?: 0).coerceAtLeast(cluster.size)
    if (cluster.isEmpty()) {
        return buildSettledInitialRankSession(
            catalog = catalog,
            sessionId = sessionId,
            collectionIdOrSlug = collectionIdOrSlug,
            focusEntryId = focusEntryId,
            kindFilter = kindFilter,
            title = title,
            scopeId = scopeId,
            memberCount = memberCount,
            preferredK = preferredK,
            initialRoundCap = initialRoundCap,
        )
    }
    val provisionalRank = focusEntryId?.let {
        catalog.resolveProvisionalFocusRank(
            collectionIdOrSlug = collectionIdOrSlug,
            focusEntryId = it,
            kindFilter = kindFilter,
        )
    }
    return ActiveRankSessionUiState(
        sessionId = sessionId,
        collectionIdOrSlug = collectionIdOrSlug,
        collectionTitle = title,
        scopeCollectionId = scopeId,
        focusEntryId = focusEntryId,
        kindFilter = kindFilter,
        roundIndex = 0,
        roundCap = initialRoundCap,
        minRoundsBeforeSettle = 0,
        targetClusterSize = preferredK,
        loadedMaxK = cluster.size,
        collectionMemberCount = memberCount,
        cluster = cluster,
        settlement = null,
        provisionalRank = provisionalRank,
    )
}

private suspend fun buildSettledInitialRankSession(
    catalog: CatalogStore,
    sessionId: Long,
    collectionIdOrSlug: String,
    focusEntryId: String?,
    kindFilter: EntryKind?,
    title: String,
    scopeId: String?,
    memberCount: Int,
    preferredK: Int,
    initialRoundCap: Int,
): ActiveRankSessionUiState? {
    val settlement =
        focusEntryId
            ?.let {
                catalog.resolveEntrySettlement(
                    entryId = it,
                    preferredCollectionIdOrSlug = collectionIdOrSlug,
                    kindFilter = kindFilter,
                )
            }
            ?.takeIf { it.totalCount >= MIN_RANKABLE_COLLECTION_COUNT }
    return settlement?.let {
        ActiveRankSessionUiState(
            sessionId = sessionId,
            collectionIdOrSlug = collectionIdOrSlug,
            collectionTitle = title,
            scopeCollectionId = scopeId,
            focusEntryId = focusEntryId,
            kindFilter = kindFilter,
            roundIndex = 0,
            roundCap = initialRoundCap,
            minRoundsBeforeSettle = 0,
            targetClusterSize = preferredK,
            loadedMaxK = 0,
            collectionMemberCount = it.totalCount.coerceAtLeast(memberCount),
            cluster = emptyList(),
            settlement = it,
            provisionalRank = it.toProvisionalFocusRankOrNull(),
        )
    }
}

private fun resolveRankSessionTitle(
    rawTitle: String?,
    kindFilter: EntryKind?,
): String = formatKindFilteredCollectionTitle(rawTitle ?: "Rankings", kindFilter)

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
            kindFilter = session.kindFilter,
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
            !isClusterBlocked(
                primary.orderedIds,
                session.judgedClusters,
                session.skippedClusters,
            )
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
            initialColliding = primary,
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

private data class FocusedRetryProbeOutcome(
    val cluster: EpRankingEngine.SelectedCluster?,
    val settlementReason: EpRankingEngine.FocusedSettlementReason?,
)

private fun executeFocusedRetryLoop(
    ctx: FocusedRetryContext,
    baseExcluded: Set<String>,
): EpRankingEngine.SelectedCluster {
    val retryExcluded = seedFocusedRetryExclusions(ctx, baseExcluded)
    val probe = runFocusedRetryProbes(ctx, retryExcluded)
    val fallbackCluster =
        if (
            ctx.useCoveredFallback &&
                !isClusterSkipped(ctx.initialColliding.orderedIds, ctx.session.skippedClusters)
        ) {
            ctx.initialColliding
        } else {
            EpRankingEngine.SelectedCluster(
                orderedIds = emptyList(),
                priorityIds = emptyList(),
                settlementReason = probe.settlementReason,
            )
        }
    return probe.cluster ?: findFocusedDeterministicFallback(ctx, baseExcluded) ?: fallbackCluster
}

private fun seedFocusedRetryExclusions(
    ctx: FocusedRetryContext,
    baseExcluded: Set<String>,
): LinkedHashSet<String> {
    val retryExcluded = LinkedHashSet<String>(baseExcluded)
    if (ctx.session.targetClusterSize == EpRankingEngine.MIN_K) {
        retryExcluded.addAll(
            collectBlockedPairOpponentsForFocus(
                focusId = ctx.focusId,
                judgedClusters = ctx.session.judgedClusters,
                skippedClusters = ctx.session.skippedClusters,
            )
        )
    }
    return retryExcluded
}

private fun runFocusedRetryProbes(
    ctx: FocusedRetryContext,
    retryExcluded: MutableSet<String>,
): FocusedRetryProbeOutcome {
    var coveredIds = ctx.initialColliding.orderedIds
    var relaxed = false
    var resolved: EpRankingEngine.SelectedCluster? = null
    var lastSettlementReason: EpRankingEngine.FocusedSettlementReason? = null
    var stop = false
    var attempt = 0

    while (resolved == null && !stop && attempt < MAX_FOCUSED_COVERED_RETRIES) {
        attempt += 1
        val added = collectCollidingOpponents(coveredIds, ctx.focusId, retryExcluded)
        if (!added && attempt > 1) {
            stop = true
        } else {
            val (cand, nextRelaxed) =
                probeFocusedWithRelaxation(ctx, retryExcluded, alreadyRelaxed = relaxed)
            relaxed = nextRelaxed
            if (cand.orderedIds.size < EpRankingEngine.MIN_K) {
                lastSettlementReason = cand.settlementReason
                stop = true
            } else if (
                !isClusterBlocked(
                    cand.orderedIds,
                    ctx.session.judgedClusters,
                    ctx.session.skippedClusters,
                )
            ) {
                resolved = cand
            } else {
                coveredIds = cand.orderedIds
            }
        }
    }
    return FocusedRetryProbeOutcome(resolved, lastSettlementReason)
}

private fun findFocusedDeterministicFallback(
    ctx: FocusedRetryContext,
    baseExcluded: Set<String>,
): EpRankingEngine.SelectedCluster? =
    RankUnblockedClusterFallback.findUnblocked(
        UnblockedClusterRequest(
            snapshot = ctx.snapshot,
            desiredK = ctx.session.targetClusterSize,
            baseExcluded = baseExcluded,
            skippedClusters = ctx.session.skippedClusters,
            judgedClusters = ctx.session.judgedClusters,
            allowJudgedFallback = ctx.useCoveredFallback,
            requireMinConfusability = !ctx.extendingRefinement,
        )
    )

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
    initialColliding: EpRankingEngine.SelectedCluster,
    forceRandomNext: Boolean,
    baseExcluded: Set<String>,
): EpRankingEngine.SelectedCluster {
    val collidingIds = initialColliding.orderedIds.toSet()
    val epMatch =
        probeGeneralEpRetries(
            catalog = catalog,
            snapshot = snapshot,
            session = session,
            nextRound = nextRound,
            collidingIds = collidingIds,
            forceRandomNext = forceRandomNext,
            baseExcluded = baseExcluded,
        )
    if (epMatch != null) return epMatch
    return findGeneralDeterministicFallback(
        snapshot = snapshot,
        session = session,
        collidingIds = collidingIds,
        forceRandomNext = forceRandomNext,
        baseExcluded = baseExcluded,
    ) ?: EpRankingEngine.SelectedCluster(emptyList(), emptyList())
}

private fun probeGeneralEpRetries(
    catalog: CatalogStore,
    snapshot: RankCandidatePoolSnapshot,
    session: ActiveRankSessionUiState,
    nextRound: Int,
    collidingIds: Set<String>,
    forceRandomNext: Boolean,
    baseExcluded: Set<String>,
): EpRankingEngine.SelectedCluster? {
    val minConfs =
        if (forceRandomNext) {
            listOf(EpRankingEngine.MIN_CONFUSABILITY, 0.0)
        } else {
            listOf(EpRankingEngine.MIN_CONFUSABILITY)
        }
    for (minConf in minConfs) {
        for (attempt in 0..<MAX_NON_FOCUSED_COVERED_RETRIES) {
            val excludedForAttempt = if (attempt == 0) baseExcluded + collidingIds else baseExcluded
            val cand =
                catalog.selectClusterIdsFromSnapshot(
                    snapshot = snapshot,
                    query =
                        RankClusterQuery(
                            focusEntryId = null,
                            roundIndex = nextRound + attempt,
                            forceRandomNext = true,
                            maxK = session.targetClusterSize,
                            excludedOpponentIds = excludedForAttempt,
                            minConfusability = minConf,
                            unrestrictedRandomSeed = true,
                        ),
                )
            if (
                cand.orderedIds.size >= EpRankingEngine.MIN_K &&
                    !isClusterBlocked(
                        cand.orderedIds,
                        session.judgedClusters,
                        session.skippedClusters,
                    )
            ) {
                return cand
            }
        }
    }
    return null
}

private fun findGeneralDeterministicFallback(
    snapshot: RankCandidatePoolSnapshot,
    session: ActiveRankSessionUiState,
    collidingIds: Set<String>,
    forceRandomNext: Boolean,
    baseExcluded: Set<String>,
): EpRankingEngine.SelectedCluster? {
    val strict =
        RankUnblockedClusterFallback.findUnblocked(
            UnblockedClusterRequest(
                snapshot = snapshot,
                desiredK = session.targetClusterSize,
                baseExcluded = baseExcluded,
                softAvoidIds = collidingIds,
                skippedClusters = session.skippedClusters,
                judgedClusters = session.judgedClusters,
                allowJudgedFallback = false,
                requireMinConfusability = true,
            )
        )
    if (strict != null || !forceRandomNext) return strict
    return RankUnblockedClusterFallback.findUnblocked(
        UnblockedClusterRequest(
            snapshot = snapshot,
            desiredK = session.targetClusterSize,
            baseExcluded = baseExcluded,
            softAvoidIds = collidingIds,
            skippedClusters = session.skippedClusters,
            judgedClusters = session.judgedClusters,
            allowJudgedFallback = false,
            requireMinConfusability = false,
        )
    )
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
            kindFilter = session.kindFilter,
        ) ?: return emptyList()
    val focusedConfig = session.toFocusedRankConfig(bypassSettlement = bypassSettlement)
    val chosen =
        selectUsableClusterForFallback(
            catalog = catalog,
            snapshot = snapshot,
            session = session,
            roundIndex = roundIndex,
            forceRandomNext = forceRandomNext,
            focusedConfig = focusedConfig,
        )
    if (chosen.orderedIds.size < EpRankingEngine.MIN_K) return emptyList()
    return catalog.hydrateRankCandidates(
        winningIds = chosen.orderedIds,
        priorityIds = chosen.priorityIds,
        scores = snapshot.scores,
    )
}

private fun selectUsableClusterForFallback(
    catalog: CatalogStore,
    snapshot: RankCandidatePoolSnapshot,
    session: ActiveRankSessionUiState,
    roundIndex: Int,
    forceRandomNext: Boolean,
    focusedConfig: FocusedRankSessionConfig,
): EpRankingEngine.SelectedCluster {
    val exclusionTiers =
        if (session.excludedOpponents.isNotEmpty()) {
            listOf(session.excludedOpponents, emptySet())
        } else {
            listOf(emptySet())
        }
    var chosen: EpRankingEngine.SelectedCluster? = null
    for (excluded in exclusionTiers) {
        if (chosen != null) continue
        val cand =
            catalog.selectClusterIdsFromSnapshot(
                snapshot = snapshot,
                query =
                    RankClusterQuery(
                        focusEntryId = snapshot.resolvedFocusId,
                        roundIndex = roundIndex,
                        forceRandomNext = forceRandomNext,
                        maxK = session.targetClusterSize,
                        excludedOpponentIds = excluded,
                        focused = focusedConfig,
                    ),
            )
        chosen =
            if (
                cand.orderedIds.size >= EpRankingEngine.MIN_K &&
                    !isClusterSkipped(cand.orderedIds, session.skippedClusters)
            ) {
                cand
            } else {
                RankUnblockedClusterFallback.findUnblocked(
                    UnblockedClusterRequest(
                        snapshot = snapshot,
                        desiredK = session.targetClusterSize,
                        baseExcluded = excluded,
                        skippedClusters = session.skippedClusters,
                        judgedClusters = session.judgedClusters,
                        allowJudgedFallback = true,
                        requireMinConfusability = false,
                    )
                )
            }
    }
    return chosen ?: EpRankingEngine.SelectedCluster(emptyList(), emptyList())
}

internal data class RefreshedSessionMetadata(
    val cluster: List<RankClusterCandidate>,
    val settlement: RankSettlementSummary?,
)

internal fun isMatchingLiveSession(
    live: ActiveRankSessionUiState,
    expected: ActiveRankSessionUiState,
): Boolean =
    live.sessionId == expected.sessionId &&
        live.collectionIdOrSlug == expected.collectionIdOrSlug &&
        live.roundIndex == expected.roundIndex

internal suspend fun reloadClusterForResizedK(
    catalog: CatalogStore,
    session: ActiveRankSessionUiState,
    clampedK: Int,
): List<RankClusterCandidate> {
    val initialReload =
        selectDeduplicatedNextCluster(
            catalog = catalog,
            session = session,
            nextRound = session.roundIndex,
            forceRandomNext = false,
            extraExcluded = session.skippedOpponents,
            bypassSettlement = true,
        )
    val withoutSoftSkips =
        if (initialReload.size >= clampedK || session.skippedOpponents.isEmpty()) {
            initialReload
        } else {
            val retry =
                selectDeduplicatedNextCluster(
                    catalog = catalog,
                    session = session,
                    nextRound = session.roundIndex,
                    forceRandomNext = false,
                    extraExcluded = emptySet(),
                    bypassSettlement = true,
                )
            if (retry.size > initialReload.size) retry else initialReload
        }
    return if (withoutSoftSkips.size >= clampedK) {
        withoutSoftSkips
    } else {
        val relaxed =
            selectDeduplicatedNextCluster(
                catalog = catalog,
                session = session,
                nextRound = session.roundIndex,
                forceRandomNext = true,
                extraExcluded = emptySet(),
                bypassSettlement = true,
            )
        if (relaxed.size > withoutSoftSkips.size) relaxed else withoutSoftSkips
    }
}

internal suspend fun loadRefreshedSessionMetadata(
    catalog: CatalogStore,
    cur: ActiveRankSessionUiState,
    enrichedIds: Set<String>,
): RefreshedSessionMetadata {
    val refreshedCluster =
        if (cur.cluster.any { it.entryId in enrichedIds }) {
            runSuspendCatching { catalog.refreshRankCandidates(cur.cluster) }
                .getOrDefault(cur.cluster)
        } else {
            cur.cluster
        }
    val curSettlement = cur.settlement
    val settlementTouched =
        curSettlement != null &&
            (curSettlement.entryId in enrichedIds ||
                curSettlement.neighbors.any { it.entry.id in enrichedIds })
    val refreshedSettlement =
        if (settlementTouched) {
            val reloaded = runSuspendCatching {
                catalog.resolveEntrySettlement(
                    entryId = curSettlement.entryId,
                    preferredCollectionIdOrSlug = cur.collectionIdOrSlug,
                    kindFilter = cur.kindFilter,
                )
            }
                .getOrNull()
            reloaded ?: curSettlement
        } else {
            curSettlement
        }
    return RefreshedSessionMetadata(cluster = refreshedCluster, settlement = refreshedSettlement)
}

internal fun applyRefreshedSessionMetadata(
    live: ActiveRankSessionUiState?,
    expectedSessionId: Long,
    snapshotSession: ActiveRankSessionUiState,
    reloaded: RefreshedSessionMetadata,
): ActiveRankSessionUiState? {
    if (live == null || live.sessionId != expectedSessionId) return live
    val updatedCluster = mergeRefreshedCandidates(live.cluster, reloaded.cluster)
    val sameRound =
        live.collectionIdOrSlug == snapshotSession.collectionIdOrSlug &&
            live.roundIndex == snapshotSession.roundIndex
    val sameSettlement =
        sameRound &&
            live.settlement?.entryId == reloaded.settlement?.entryId &&
            reloaded.settlement != null
    return live.copy(
        cluster = updatedCluster,
        settlement = if (sameSettlement) reloaded.settlement else live.settlement,
    )
}

internal fun collectSessionCandidateIds(session: ActiveRankSessionUiState): List<String> =
    buildList {
        for (candidate in session.cluster) {
            add(candidate.entryId)
        }
        session.settlement?.let { settlement ->
            add(settlement.entryId)
            for (neighbor in settlement.neighbors) {
                add(neighbor.entry.id)
            }
        }
    }
    .distinct()

private fun mergeRefreshedCandidates(
    current: List<RankClusterCandidate>,
    refreshed: List<RankClusterCandidate>,
): List<RankClusterCandidate> {
    if (current.isEmpty() || refreshed.isEmpty()) return current
    val byId = refreshed.associateBy { it.entryId }
    return current.map { cur ->
        val updated = byId[cur.entryId]
        if (updated == null) {
            cur
        } else {
            cur.copy(
                title = updated.title,
                subtitle = updated.subtitle,
                thumbnailUrl = updated.thumbnailUrl,
                musicLaunchSnapshot = updated.musicLaunchSnapshot,
                url = updated.url,
                kind = updated.kind,
                summary = updated.summary,
            )
        }
    }
}
