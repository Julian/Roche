package com.grayvines.roche.data.sync

import com.grayvines.roche.core.FLAG_LOCAL_HLC
import com.grayvines.roche.core.maxHlc
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.boards.BoardAdapterRegistry
import com.grayvines.roche.data.boards.LocalBoardPoller
import com.grayvines.roche.data.boards.pruneExpiredBoardStatesInDao
import com.grayvines.roche.data.catalog.CatalogSyncPort
import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.LocalSyncFlagEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PeerNodeDto
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.ProblemDetailsException
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.settings.Settings
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal const val MAX_DELTA_CONTINUATION_PAGES = 10_000
internal const val FLAG_LOCAL_THROUGHPUT_WEIGHT = "local_throughput_weight"
internal const val BOARD_PRUNE_INTERVAL_MS = 60L * 60L * 1_000L
internal const val COOPERATIVE_POLL_MAX_CONCURRENCY = 4
private const val MAX_OVERFLOW_PUSH_ROUNDS = 50
private const val NANOS_PER_SECOND = 1_000_000_000.0
private const val INITIAL_PULL_PAGE_NUMBER = 1
private const val CONTINUATION_PAGE_OFFSET = 2
private const val RESET_CURSOR_VALUE = "0"
private const val UNKNOWN_RESET_REASON = "unknown"
private const val NETWORK_ERROR_DETAIL = "network error"
private const val INCOMPLETE_SYNC_ERROR = "Sync failed: server changes did not finish syncing"
private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_FORBIDDEN = 403
private val NOOP_ENTITY_STAGE: (SyncEntityKind) -> Unit = {}

internal class IncompleteSyncException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

internal data class FeedPollSample(
    val itemsProcessed: Int,
    val elapsedSeconds: Double,
)

internal class BoardPruneThrottle(
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val minIntervalMs: Long = BOARD_PRUNE_INTERVAL_MS,
) {
    private val lock = Any()
    private var lastPrunedAtMs: Long = Long.MIN_VALUE
    private var executions: Int = 0

    internal val pruneExecutions: Int
        get() = synchronized(lock) { executions }

    fun reset() {
        synchronized(lock) { lastPrunedAtMs = Long.MIN_VALUE }
    }

    suspend fun pruneIfDue(dao: RocheDao, writeLock: DbWriteLock): Int {
        val nowMs = clockMs()
        val due =
            synchronized(lock) {
                lastPrunedAtMs == Long.MIN_VALUE ||
                    nowMs - lastPrunedAtMs >= minIntervalMs ||
                    nowMs < lastPrunedAtMs
            }
        if (!due) return 0
        val pruned =
            if (dao.hasAnyBoardItemStates()) {
                synchronized(lock) { executions += 1 }
                writeLock.withBackgroundWriteTx(dao) {
                    pruneExpiredBoardStatesInDao(dao, Instant.ofEpochMilli(nowMs))
                }
            } else {
                0
            }
        synchronized(lock) { lastPrunedAtMs = nowMs }
        return pruned
    }
}

internal data class CooperativePollOutcome(
    val polledFeedsCount: Int,
    val attemptedFeedsCount: Int,
    val measuredWeight: Double?,
    val hasAutoDownloadCandidates: Boolean = false,
    val samples: List<FeedPollSample> = emptyList(),
)

internal data class SinglePeerSyncResult(
    val response: PeerSyncResponseDto,
    val sentEntryIds: Set<String> = emptySet(),
    val byteOverflowEntryIds: Set<String> = emptySet(),
    val countOverflowEntryIds: Set<String> = emptySet(),
    val droppedEntryIdsOn413: Set<String> = emptySet(),
    val sentBoardSnapshotIds: Set<String> = emptySet(),
    val deferredBoardSnapshotIds: Set<String> = emptySet(),
    val droppedBoardSnapshotIdsOn413: Set<String> = emptySet(),
    val droppedBoardSnapshotMaxItemCount: Int = 0,
    val skippedLocalOnlyEntryIds: Set<String> = emptySet(),
    val clearedAnyLocalOnlyDirty: Boolean = false,
    val hasMoreDeferredOverflow: Boolean = false,
    val sentAnyPayload: Boolean = false,
    val serverMaxPayloadBytes: Long? = null,
    val had413Retry: Boolean = false,
    val acceptedSplitBudgetBytes: Int? = null,
    val acceptedSplitMaxEntries: Int? = null,
    val hasAutoDownloadChanges: Boolean = false,
)

internal data class SyncAndPollResult(
    val delta: SyncDelta = SyncDelta.Empty,
    val hasAutoDownloadChanges: Boolean = false,
)

internal fun parseSyncSeqCursor(rawCursor: String?): Long =
    rawCursor?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L

internal fun shouldAdvanceSyncSeq(previousCursor: String?, candidateSeq: Long): Boolean {
    if (candidateSeq < 0L) return false
    val prevParsed = previousCursor?.trim()?.takeIf { it.isNotEmpty() }?.toLongOrNull()
    return prevParsed == null || candidateSeq >= prevParsed
}

internal data class SyncCycleOutcome(
    val settings: Settings,
    val latestPeers: List<PeerNodeDto>,
    val caughtUp: Boolean = true,
    val incompleteReason: String? = null,
    val hasAutoDownloadChanges: Boolean = false,
) {
    val pullIncomplete: Boolean
        get() = incompleteReason != null
}

internal class PeerSyncCoordinator(
    private val dao: RocheDao,
    private val serverApi: RocheServerApi,
    private val writeLock: DbWriteLock,
    private val publicWebFetcher: PublicWebFetcher = PublicWebFetcher(),
    private val networkTier: NetworkTier = NetworkTier.WIFI,
    private val catalogStore: CatalogSyncPort? = null,
    private val onPeersUpdated: (List<PeerNodeDto>) -> Unit = {},
    private val onSyncCursorUpdated: suspend (String) -> Unit = {},
    private val onMultiPagePullActiveChanged: (Boolean) -> Unit = {},
    private val onProgressUpdated: (SyncProgressState) -> Unit = {},
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val boardPruneThrottle: BoardPruneThrottle = BoardPruneThrottle(clockMs),
    private val membershipDigestCache: MembershipDigestCache = MembershipDigestCache(),
) {
    private val env =
        PeerSyncEnv(
            dao = dao,
            serverApi = serverApi,
            writeLock = writeLock,
            publicWebFetcher = publicWebFetcher,
            networkTier = networkTier,
            catalogStore = catalogStore,
            onPeersUpdated = onPeersUpdated,
            onSyncCursorUpdated = onSyncCursorUpdated,
            onMultiPagePullActiveChanged = onMultiPagePullActiveChanged,
            clockMs = clockMs,
            membershipDigestCache = membershipDigestCache,
        )

    init {
        require(catalogStore == null || catalogStore.writeLock === writeLock) {
            "CatalogStore must share writeLock"
        }
    }

    internal suspend fun syncAndCooperativePoll(
        currentSettings: Settings,
        initialWeightOverride: Double? = null,
        sinceSeqOverride: Long? = null,
        includeCooperativePoll: Boolean = true,
        allowReconcile: Boolean = true,
        trackDelta: Boolean = true,
    ): SyncAndPollResult? =
        withContext(Dispatchers.Default) {
            syncAndPollInternal(
                currentSettings = currentSettings,
                initialWeightOverride = initialWeightOverride,
                sinceSeqOverride = sinceSeqOverride,
                includeCooperativePoll = includeCooperativePoll,
                allowReconcile = allowReconcile,
                trackDelta = trackDelta,
            )
        }

    private suspend fun syncAndPollInternal(
        currentSettings: Settings,
        initialWeightOverride: Double?,
        sinceSeqOverride: Long?,
        includeCooperativePoll: Boolean,
        allowReconcile: Boolean,
        trackDelta: Boolean,
    ): SyncAndPollResult? {
        val tracker = SyncProgressTracker(onUpdate = onProgressUpdated)
        val deltaAccumulator = if (trackDelta) SyncDeltaAccumulator() else null
        return try {
            tracker.startConnecting()
            catalogStore?.ensureSystemSeeded()
            boardPruneThrottle.pruneIfDue(dao, writeLock)
            val initialCycle =
                runFullSyncCycle(
                    env = env,
                    currentSettings = currentSettings,
                    weightOverride = initialWeightOverride,
                    sinceSeqOverride = sinceSeqOverride,
                    allowReconcile = allowReconcile,
                    tracker = tracker,
                    deltaAccumulator = deltaAccumulator,
                ) ?: return null
            if (initialCycle.pullIncomplete) {
                throw IncompleteSyncException(
                    initialCycle.incompleteReason ?: INCOMPLETE_SYNC_ERROR
                )
            }
            val pollAutoDownloadChanges =
                if (includeCooperativePoll && networkTier != NetworkTier.OFFLINE) {
                    runCooperativePollAndPostSync(env, initialCycle, tracker, deltaAccumulator)
                } else {
                    false
                }
            SyncAndPollResult(
                delta = deltaAccumulator?.snapshot() ?: SyncDelta.Empty,
                hasAutoDownloadChanges =
                    initialCycle.hasAutoDownloadChanges || pollAutoDownloadChanges,
            )
        } finally {
            tracker.finish()
        }
    }
}

internal data class PeerSyncEnv(
    val dao: RocheDao,
    val serverApi: RocheServerApi,
    val writeLock: DbWriteLock,
    val publicWebFetcher: PublicWebFetcher,
    val networkTier: NetworkTier,
    val catalogStore: CatalogSyncPort?,
    val onPeersUpdated: (List<PeerNodeDto>) -> Unit,
    val onSyncCursorUpdated: suspend (String) -> Unit,
    val onMultiPagePullActiveChanged: (Boolean) -> Unit,
    val clockMs: () -> Long = System::currentTimeMillis,
    val membershipDigestCache: MembershipDigestCache? = null,
    val throttleGuard: MultiPageThrottleGuard =
        MultiPageThrottleGuard(onMultiPagePullActiveChanged),
)

internal data class CombinedCooperativePollOutcome(
    val feedOutcome: CooperativePollOutcome,
    val boardOutcome: CooperativePollOutcome,
    val measuredWeight: Double?,
) {
    val polledCount: Int
        get() = feedOutcome.polledFeedsCount + boardOutcome.polledFeedsCount

    val attemptedCount: Int
        get() = feedOutcome.attemptedFeedsCount + boardOutcome.attemptedFeedsCount

    val hasAutoDownloadCandidates: Boolean
        get() = feedOutcome.hasAutoDownloadCandidates || boardOutcome.hasAutoDownloadCandidates
}

internal suspend fun pollCooperativeFeedsAndBoardsConcurrently(
    dao: RocheDao,
    publicWebFetcher: PublicWebFetcher,
    localPeerId: String,
    activePeers: List<PeerNodeDto>,
    writeLock: DbWriteLock,
    adapterRegistry: BoardAdapterRegistry = BoardAdapterRegistry.default(publicWebFetcher),
    tracker: SyncProgressTracker? = null,
    maxConcurrency: Int = COOPERATIVE_POLL_MAX_CONCURRENCY,
    throttleGuard: MultiPageThrottleGuard? = null,
): CombinedCooperativePollOutcome {
    val batchThrottle = throttleGuard?.let(::CooperativePollBatchThrottle)
    val (feedOutcome, boardOutcome) =
        try {
            runConcurrentFeedAndBoardPolls(
                dao = dao,
                publicWebFetcher = publicWebFetcher,
                localPeerId = localPeerId,
                activePeers = activePeers,
                writeLock = writeLock,
                adapterRegistry = adapterRegistry,
                tracker = tracker,
                maxConcurrency = maxConcurrency,
                batchThrottle = batchThrottle,
            )
        } finally {
            batchThrottle?.close()
        }
    val allSamples = feedOutcome.samples + boardOutcome.samples
    val combinedWeight =
        persistCombinedCooperativeWeight(dao, writeLock, localPeerId, activePeers, allSamples)
    return CombinedCooperativePollOutcome(
        feedOutcome = feedOutcome,
        boardOutcome = boardOutcome,
        measuredWeight = combinedWeight,
    )
}

private suspend fun runConcurrentFeedAndBoardPolls(
    dao: RocheDao,
    publicWebFetcher: PublicWebFetcher,
    localPeerId: String,
    activePeers: List<PeerNodeDto>,
    writeLock: DbWriteLock,
    adapterRegistry: BoardAdapterRegistry,
    tracker: SyncProgressTracker?,
    maxConcurrency: Int,
    batchThrottle: CooperativePollBatchThrottle?,
): Pair<CooperativePollOutcome, CooperativePollOutcome> = coroutineScope {
    val sharedPermits = Semaphore(maxConcurrency.coerceAtLeast(1))
    val feedDeferred = async {
        pollCooperativeFeedsOnDevice(
            dao = dao,
            publicWebFetcher = publicWebFetcher,
            localPeerId = localPeerId,
            activePeers = activePeers,
            writeLock = writeLock,
            permits = sharedPermits,
            persistMeasuredWeight = false,
            onProgressInit = { total -> tracker?.setLocalPollTotal(SyncEntityKind.FEEDS, total) },
            onEntityPolled = { tracker?.onLocalSourcePolled(SyncEntityKind.FEEDS) },
            batchThrottle = batchThrottle,
        )
    }
    val boardDeferred = async {
        pollCooperativeBoardsOnDevice(
            dao = dao,
            publicWebFetcher = publicWebFetcher,
            localPeerId = localPeerId,
            activePeers = activePeers,
            writeLock = writeLock,
            adapterRegistry = adapterRegistry,
            permits = sharedPermits,
            persistMeasuredWeight = false,
            onProgressInit = { total -> tracker?.setLocalPollTotal(SyncEntityKind.BOARDS, total) },
            onEntityPolled = { tracker?.onLocalSourcePolled(SyncEntityKind.BOARDS) },
            batchThrottle = batchThrottle,
        )
    }
    feedDeferred.await() to boardDeferred.await()
}

private suspend fun persistCombinedCooperativeWeight(
    dao: RocheDao,
    writeLock: DbWriteLock,
    localPeerId: String,
    activePeers: List<PeerNodeDto>,
    samples: List<FeedPollSample>,
): Double? {
    if (samples.isEmpty()) return null
    val initialWeight = loadInitialThroughputWeight(dao, localPeerId, activePeers)
    val computed = foldThroughputSamplesIntoEwma(initialWeight, samples)
    persistMeasuredThroughputWeight(dao, writeLock, computed)
    return computed
}

internal suspend fun runCooperativePollAndPostSync(
    env: PeerSyncEnv,
    initialCycle: SyncCycleOutcome,
    tracker: SyncProgressTracker,
    deltaAccumulator: SyncDeltaAccumulator? = null,
): Boolean {
    val combined =
        pollCooperativeFeedsAndBoardsConcurrently(
            dao = env.dao,
            publicWebFetcher = env.publicWebFetcher,
            localPeerId = initialCycle.settings.peerId,
            activePeers = initialCycle.latestPeers,
            writeLock = env.writeLock,
            tracker = tracker,
            throttleGuard = env.throttleGuard,
        )
    var hasAutoDownloadChanges = combined.hasAutoDownloadCandidates
    if (combined.attemptedCount > 0) {
        tracker.resetUploadForNewCycle()
        val postPollCycle =
            runFullSyncCycle(
                env = env,
                currentSettings = initialCycle.settings,
                weightOverride = combined.measuredWeight,
                allowReconcile = false,
                tracker = tracker,
                deltaAccumulator = deltaAccumulator,
            )
        if (postPollCycle?.pullIncomplete == true) {
            throw IncompleteSyncException(postPollCycle.incompleteReason ?: INCOMPLETE_SYNC_ERROR)
        }
        hasAutoDownloadChanges =
            hasAutoDownloadChanges || postPollCycle?.hasAutoDownloadChanges == true
    }
    return hasAutoDownloadChanges
}

private data class SyncCycleRuntime(
    val env: PeerSyncEnv,
    val sessionCache: PeerSyncInSessionCache,
    val cursorSession: SyncCursorSession,
    val tracker: SyncProgressTracker,
    val deltaAccumulator: SyncDeltaAccumulator?,
)

private data class RoundAndContinuationResult(
    val initialRound: SinglePeerSyncResult,
    val continuation: ContinuationOutcome?,
)

private data class FetchedInitialRound(
    val tracked: TrackedOutgoingSyncBatch,
    val roundCall: SyncRoundCallResult,
)

internal suspend fun runFullSyncCycle(
    env: PeerSyncEnv,
    currentSettings: Settings,
    weightOverride: Double?,
    sinceSeqOverride: Long? = null,
    allowMidCycleReset: Boolean = true,
    isResetRetry: Boolean = false,
    allowReconcile: Boolean = true,
    idRemapSink: MutableMap<String, String>? = null,
    tracker: SyncProgressTracker,
    deltaAccumulator: SyncDeltaAccumulator? = null,
    sessionCache: PeerSyncInSessionCache? = null,
    cursorSession: SyncCursorSession? = null,
): SyncCycleOutcome? {
    val resolvedCursor = resolveStartingSyncCursor(env.dao, currentSettings, sinceSeqOverride)
    val ownsCursorSession = cursorSession == null
    val effectiveCursorSession =
        cursorSession ?: SyncCursorSession.fromResolved(currentSettings.serverUrl, resolvedCursor)
    val effectiveSettings =
        if (resolvedCursor.recoveredFromSqlite) {
            currentSettings.copy(lastPeerSyncCursor = resolvedCursor.effectiveCursor)
        } else {
            currentSettings
        }
    val runtime =
        SyncCycleRuntime(
            env = env,
            sessionCache = sessionCache ?: PeerSyncInSessionCache(),
            cursorSession = effectiveCursorSession,
            tracker = tracker,
            deltaAccumulator = deltaAccumulator,
        )
    tracker.startPull(resolvedCursor.startingSinceSeq)
    return try {
        executeFullSyncCycleBody(
            runtime = runtime,
            effectiveSettings = effectiveSettings,
            startingSinceSeq = resolvedCursor.startingSinceSeq,
            weightOverride = weightOverride,
            sinceSeqOverride = sinceSeqOverride,
            allowMidCycleReset = allowMidCycleReset,
            isResetRetry = isResetRetry,
            allowReconcile = allowReconcile,
            idRemapSink = idRemapSink,
        )
    } finally {
        if (ownsCursorSession) {
            effectiveCursorSession.mirrorCommittedCursorOnExit(
                dao = env.dao,
                writeLock = env.writeLock,
                onSyncCursorUpdated = env.onSyncCursorUpdated,
            )
        }
    }
}

private suspend fun executeFullSyncCycleBody(
    runtime: SyncCycleRuntime,
    effectiveSettings: Settings,
    startingSinceSeq: Long,
    weightOverride: Double?,
    sinceSeqOverride: Long?,
    allowMidCycleReset: Boolean,
    isResetRetry: Boolean,
    allowReconcile: Boolean,
    idRemapSink: MutableMap<String, String>?,
): SyncCycleOutcome? {
    val env = runtime.env
    var latestPeers: List<PeerNodeDto> = emptyList()
    val updatePeers: (List<PeerNodeDto>) -> Unit = { peers ->
        latestPeers = peers
        env.onPeersUpdated(peers)
    }
    val attempt =
        executeInitialRoundWithResetRetry(
            runtime = runtime,
            currentSettings = effectiveSettings,
            startingSinceSeq = startingSinceSeq,
            weightOverride = weightOverride,
            sinceSeqOverride = sinceSeqOverride,
            isResetRetry = isResetRetry,
            idRemapSink = idRemapSink,
            onPagePeers = updatePeers,
        ) ?: return null
    val response = attempt.round.response
    return if (response.resetRequired) {
        updatePeers(response.activePeers)
        persistPendingResetMode(env.dao, env.writeLock, response.resetReason)
        SyncCycleOutcome(
            settings = attempt.settings,
            latestPeers = latestPeers,
            caughtUp = false,
            incompleteReason =
                "Sync failed: server requested repeated reset " +
                    "(${response.resetReason ?: UNKNOWN_RESET_REASON})",
        )
    } else {
        finishSyncCycle(
            runtime = runtime,
            cont = checkNotNull(attempt.continuation),
            initialRound = attempt.round,
            latestPeers = latestPeers,
            weightOverride = weightOverride,
            allowMidCycleReset = allowMidCycleReset && !attempt.didReset,
            allowReconcile = allowReconcile && !attempt.didReset && startingSinceSeq > 0L,
            updatePeers = updatePeers,
            idRemapSink = idRemapSink,
        )
    }
}

private suspend fun executeInitialRoundWithResetRetry(
    runtime: SyncCycleRuntime,
    currentSettings: Settings,
    startingSinceSeq: Long,
    weightOverride: Double?,
    sinceSeqOverride: Long?,
    isResetRetry: Boolean,
    idRemapSink: MutableMap<String, String>?,
    onPagePeers: (List<PeerNodeDto>) -> Unit,
): InitialRoundAttempt? {
    val effectiveIsResetRetry =
        resolveEffectiveIsResetRetry(runtime.env.dao, startingSinceSeq, isResetRetry)
    val firstAttempt =
        runRoundAndContinuePages(
            runtime = runtime,
            currentSettings = currentSettings,
            options =
                SyncRoundOptions(
                    weightOverride = weightOverride,
                    sinceSeqOverride = sinceSeqOverride,
                    isResetRetry = effectiveIsResetRetry,
                    idRemapSink = idRemapSink,
                ),
            startingSinceSeq = startingSinceSeq,
            weightOverride = weightOverride,
            onPagePeers = onPagePeers,
        ) ?: return null
    val firstResp = firstAttempt.initialRound.response
    return if (!firstResp.resetRequired) {
        InitialRoundAttempt(
            settings = currentSettings,
            round = firstAttempt.initialRound,
            continuation = firstAttempt.continuation,
            didReset = false,
        )
    } else {
        retryInitialRoundAfterReset(
            runtime = runtime,
            currentSettings = currentSettings,
            resetReason = firstResp.resetReason,
            weightOverride = weightOverride,
            idRemapSink = idRemapSink,
            onPagePeers = onPagePeers,
        )
    }
}

private suspend fun retryInitialRoundAfterReset(
    runtime: SyncCycleRuntime,
    currentSettings: Settings,
    resetReason: String?,
    weightOverride: Double?,
    idRemapSink: MutableMap<String, String>?,
    onPagePeers: (List<PeerNodeDto>) -> Unit,
): InitialRoundAttempt? {
    val env = runtime.env
    val resetMode =
        runtime.cursorSession.persistResetAndMirror(
            dao = env.dao,
            writeLock = env.writeLock,
            resetReason = resetReason,
            resetCursor = RESET_CURSOR_VALUE,
            onSyncCursorUpdated = env.onSyncCursorUpdated,
        )
    runtime.tracker.startPull(0L)
    val resetSettings = currentSettings.copy(lastPeerSyncCursor = RESET_CURSOR_VALUE)
    val retryAttempt =
        runRoundAndContinuePages(
            runtime = runtime,
            currentSettings = resetSettings,
            options =
                SyncRoundOptions(
                    weightOverride = weightOverride,
                    sinceSeqOverride = 0L,
                    isResetRetry = isPullOnlyResetMode(resetMode),
                    idRemapSink = idRemapSink,
                ),
            startingSinceSeq = 0L,
            weightOverride = weightOverride,
            onPagePeers = onPagePeers,
        )
    return retryAttempt?.let {
        InitialRoundAttempt(
            settings = resetSettings,
            round = it.initialRound,
            continuation = it.continuation,
            didReset = true,
        )
    }
}

private suspend fun finishSyncCycle(
    runtime: SyncCycleRuntime,
    cont: ContinuationOutcome,
    initialRound: SinglePeerSyncResult,
    latestPeers: List<PeerNodeDto>,
    weightOverride: Double?,
    allowMidCycleReset: Boolean,
    allowReconcile: Boolean,
    updatePeers: (List<PeerNodeDto>) -> Unit,
    idRemapSink: MutableMap<String, String>? = null,
): SyncCycleOutcome? =
    when {
        cont.resetTriggered && allowMidCycleReset ->
            retryAfterMidSyncReset(runtime, cont, weightOverride, idRemapSink)
        cont.resetTriggered ->
            SyncCycleOutcome(
                settings = cont.settings,
                latestPeers = latestPeers,
                caughtUp = false,
                incompleteReason = formatMidSyncResetError(cont.resetReason),
            )
        else ->
            drainAndReconcileSyncCycle(
                runtime = runtime,
                cont = cont,
                initialRound = initialRound,
                latestPeers = latestPeers,
                weightOverride = weightOverride,
                allowReconcile = allowReconcile,
                updatePeers = updatePeers,
            )
    }

private suspend fun retryAfterMidSyncReset(
    runtime: SyncCycleRuntime,
    cont: ContinuationOutcome,
    weightOverride: Double?,
    idRemapSink: MutableMap<String, String>?,
): SyncCycleOutcome? =
    runFullSyncCycle(
        env = runtime.env,
        currentSettings = cont.settings,
        weightOverride = weightOverride,
        sinceSeqOverride = 0L,
        allowMidCycleReset = false,
        isResetRetry = isPullOnlyResetMode(resolveResetModeForReason(cont.resetReason)),
        allowReconcile = false,
        idRemapSink = idRemapSink,
        tracker = runtime.tracker,
        deltaAccumulator = runtime.deltaAccumulator,
        sessionCache = runtime.sessionCache,
        cursorSession = runtime.cursorSession,
    )

private suspend fun drainAndReconcileSyncCycle(
    runtime: SyncCycleRuntime,
    cont: ContinuationOutcome,
    initialRound: SinglePeerSyncResult,
    latestPeers: List<PeerNodeDto>,
    weightOverride: Double?,
    allowReconcile: Boolean,
    updatePeers: (List<PeerNodeDto>) -> Unit,
): SyncCycleOutcome {
    val env = runtime.env
    val drain = drainOverflowEntryPushes(runtime, cont, initialRound, weightOverride, updatePeers)
    if (drain.caughtUp) {
        clearPendingResetModeIfSet(env.dao, env.writeLock)
    }
    val reconcileOutcome =
        runPostDrainReconcileIfEligible(runtime, drain, weightOverride, allowReconcile)
    val incompleteReason =
        cont.incompleteReason ?: drain.incompleteReason ?: reconcileOutcome.incompleteReason
    return SyncCycleOutcome(
        settings = reconcileOutcome.settings,
        latestPeers = reconcileOutcome.latestPeers ?: latestPeers,
        caughtUp = drain.caughtUp && !reconcileOutcome.pullIncomplete,
        incompleteReason = incompleteReason,
        hasAutoDownloadChanges =
            cont.hasAutoDownloadChanges ||
                drain.hasAutoDownloadChanges ||
                reconcileOutcome.hasAutoDownloadChanges,
    )
}

private suspend fun runPostDrainReconcileIfEligible(
    runtime: SyncCycleRuntime,
    drain: ContinuationOutcome,
    weightOverride: Double?,
    allowReconcile: Boolean,
): PostDrainReconcileOutcome {
    val serverDigest = drain.collectionMembershipsDigest
    if (!allowReconcile || !drain.caughtUp || serverDigest.isNullOrBlank()) {
        return PostDrainReconcileOutcome(settings = drain.settings)
    }
    val env = runtime.env
    runtime.tracker.startMembershipReconcile()
    return runPostDrainReconcile(
        dao = env.dao,
        writeLock = env.writeLock,
        serverApi = env.serverApi,
        settings = drain.settings,
        serverDigest = serverDigest,
        catalogStore = env.catalogStore,
        clockMs = env.clockMs,
        digestCache = env.membershipDigestCache,
        onRepairApplied = runtime.deltaAccumulator?.let { acc -> acc::mergeAppliedPull },
        onMembershipsPruned = runtime.deltaAccumulator?.let { acc -> acc::recordPrunedMemberships },
    ) { curSettings, sinceSeq, remap ->
        runFullSyncCycle(
            env = env,
            currentSettings = curSettings,
            weightOverride = weightOverride,
            sinceSeqOverride = sinceSeq,
            allowMidCycleReset = false,
            isResetRetry = true,
            allowReconcile = false,
            idRemapSink = remap,
            tracker = runtime.tracker,
            deltaAccumulator = runtime.deltaAccumulator,
            sessionCache = runtime.sessionCache,
            cursorSession = runtime.cursorSession,
        )
    }
}

private suspend fun runRoundAndContinuePages(
    runtime: SyncCycleRuntime,
    currentSettings: Settings,
    options: SyncRoundOptions,
    startingSinceSeq: Long,
    weightOverride: Double?,
    onPagePeers: (List<PeerNodeDto>) -> Unit,
): RoundAndContinuationResult? {
    val fetched =
        fetchSinglePeerSyncRound(runtime.env, currentSettings, options, runtime.tracker)
            ?: return null
    val response = fetched.roundCall.response
    return if (response.resetRequired) {
        RoundAndContinuationResult(
            initialRound = SinglePeerSyncResult(response = response),
            continuation = null,
        )
    } else {
        reconcileWithMultiPageThrottle(
            runtime = runtime,
            fetched = fetched,
            currentSettings = currentSettings,
            options = options,
            startingSinceSeq = startingSinceSeq,
            weightOverride = weightOverride,
            onPagePeers = onPagePeers,
        )
    }
}

private suspend fun reconcileWithMultiPageThrottle(
    runtime: SyncCycleRuntime,
    fetched: FetchedInitialRound,
    currentSettings: Settings,
    options: SyncRoundOptions,
    startingSinceSeq: Long,
    weightOverride: Double?,
    onPagePeers: (List<PeerNodeDto>) -> Unit,
): RoundAndContinuationResult {
    val response = fetched.roundCall.response
    val willContinue = response.hasMore && response.syncSeq > 0L
    if (willContinue) {
        runtime.env.throttleGuard.enter()
    }
    return try {
        coroutineScope {
            reconcileInitialRoundAndContinuePages(
                scope = this,
                runtime = runtime,
                fetched = fetched,
                currentSettings = currentSettings,
                options = options,
                startingSinceSeq = startingSinceSeq,
                weightOverride = weightOverride,
                willContinue = willContinue,
                onPagePeers = onPagePeers,
            )
        }
    } finally {
        if (willContinue) {
            runtime.env.throttleGuard.exit()
        }
    }
}

private class Page2PrefetchSlot(
    private val enabled: Boolean,
    private val launchFetch: () -> Deferred<Result<FetchedContinuationPage?>>,
) {
    var prefetched: Deferred<Result<FetchedContinuationPage?>>? = null
        private set

    fun onWriteTxEntered() {
        if (enabled && prefetched == null) {
            prefetched = launchFetch()
        }
    }

    fun takePrefetched(): Deferred<Result<FetchedContinuationPage?>>? = prefetched.also {
        prefetched = null
    }

    fun cancelIfPending() {
        prefetched?.cancel()
        prefetched = null
    }
}

private suspend fun reconcileInitialRoundAndContinuePages(
    scope: CoroutineScope,
    runtime: SyncCycleRuntime,
    fetched: FetchedInitialRound,
    currentSettings: Settings,
    options: SyncRoundOptions,
    startingSinceSeq: Long,
    weightOverride: Double?,
    willContinue: Boolean,
    onPagePeers: (List<PeerNodeDto>) -> Unit,
): RoundAndContinuationResult {
    val response = fetched.roundCall.response
    val effectiveTracked = resolveEffectiveTrackedBatch(fetched)
    val page2ClientHlc =
        maxHlc(effectiveTracked.request.clientHlc, response.serverHlc).takeIf { it.isNotBlank() }
    val page2Slot =
        Page2PrefetchSlot(
            enabled = willContinue && !hasDeferredOutboundOverflow(effectiveTracked),
            launchFetch = {
                launchContinuationPageFetch(
                    env = runtime.env,
                    scope = scope,
                    currentSettings = currentSettings,
                    sinceSeq = response.syncSeq,
                    weightOverride = weightOverride,
                    clientHlc = page2ClientHlc,
                )
            },
        )
    return try {
        val roundResult =
            reconcileSyncRoundCall(
                runtime = runtime,
                currentSettings = currentSettings,
                options = options,
                tracked = fetched.tracked,
                effectiveTracked = effectiveTracked,
                roundCall = fetched.roundCall,
                onWriteTxEntered = page2Slot::onWriteTxEntered,
            )
        onPagePeers(response.activePeers)
        val cont =
            applyCursorAndContinuePages(
                runtime = runtime,
                baseSettings = currentSettings,
                round = roundResult,
                startingSinceSeq = startingSinceSeq,
                weightOverride = weightOverride,
                initialPrefetchedPage2 = page2Slot.takePrefetched(),
                initialClientHlc = page2ClientHlc,
                onPagePeers = onPagePeers,
                idRemapSink = options.idRemapSink,
            )
        RoundAndContinuationResult(initialRound = roundResult, continuation = cont)
    } finally {
        page2Slot.cancelIfPending()
    }
}

private fun resolveEffectiveTrackedBatch(fetched: FetchedInitialRound): TrackedOutgoingSyncBatch =
    fetched.roundCall.retriedRequestAfter413?.let { retried ->
        buildRetriedTrackedRequest(fetched.tracked, retried)
    } ?: fetched.tracked

private fun hasDeferredOutboundOverflow(tracked: TrackedOutgoingSyncBatch): Boolean =
    tracked.byteOverflowEntryIds.isNotEmpty() ||
        tracked.countOverflowEntryIds.isNotEmpty() ||
        tracked.deferredOverflow.hasNonBoardSnapshotOverflow ||
        tracked.deferredOverflow.boardSnapshotIds.isNotEmpty()

private suspend fun applyCursorAndContinuePages(
    runtime: SyncCycleRuntime,
    baseSettings: Settings,
    round: SinglePeerSyncResult,
    startingSinceSeq: Long,
    weightOverride: Double?,
    initialPrefetchedPage2: Deferred<Result<FetchedContinuationPage?>>?,
    initialClientHlc: String?,
    onPagePeers: (List<PeerNodeDto>) -> Unit,
    idRemapSink: MutableMap<String, String>? = null,
): ContinuationOutcome {
    val firstResp = round.response
    val state =
        ContinuationLoopState(
            settings = advanceInMemorySyncSeq(baseSettings, firstResp.syncSeq),
            pageSeq = firstResp.syncSeq,
            hasMore = firstResp.hasMore && firstResp.syncSeq > 0L,
            aborted = firstResp.hasMore && firstResp.syncSeq <= 0L,
            lastDigest = firstResp.collectionMembershipsDigest,
            anyForwardProgress = firstResp.syncSeq > startingSinceSeq && firstResp.syncSeq > 0L,
            hasAutoDownloadChanges = round.hasAutoDownloadChanges,
        )
    if (state.hasMore) {
        runPipelinedContinuationPages(
            runtime = runtime,
            state = state,
            weightOverride = weightOverride,
            initialPrefetchedPage2 = initialPrefetchedPage2,
            initialClientHlc = initialClientHlc,
            onPagePeers = onPagePeers,
            idRemapSink = idRemapSink,
        )
    } else {
        initialPrefetchedPage2?.cancel()
    }
    return buildContinuationOutcome(state)
}

private suspend fun runPipelinedContinuationPages(
    runtime: SyncCycleRuntime,
    state: ContinuationLoopState,
    weightOverride: Double?,
    initialPrefetchedPage2: Deferred<Result<FetchedContinuationPage?>>?,
    initialClientHlc: String?,
    onPagePeers: (List<PeerNodeDto>) -> Unit,
    idRemapSink: MutableMap<String, String>?,
) = coroutineScope {
    var prefetchedNext: Deferred<Result<FetchedContinuationPage?>>? = initialPrefetchedPage2
    var latestClientHlc = initialClientHlc ?: runtime.env.dao.getLocalSyncFlag(FLAG_LOCAL_HLC)
    var page = 0
    try {
        while (state.hasMore && page < MAX_DELTA_CONTINUATION_PAGES) {
            val currentFetched =
                awaitOrFetchContinuationPage(
                    env = runtime.env,
                    prefetched = prefetchedNext,
                    state = state,
                    weightOverride = weightOverride,
                    clientHlc = latestClientHlc,
                    completedPages = page + 1,
                )
            prefetchedNext = null
            val step =
                reconcileAndPrefetchContinuationPage(
                    runtime = runtime,
                    scope = this,
                    state = state,
                    currentFetched = currentFetched,
                    page = page,
                    weightOverride = weightOverride,
                    latestClientHlc = latestClientHlc,
                    idRemapSink = idRemapSink,
                )
            latestClientHlc = step.nextClientHlc
            prefetchedNext = step.prefetchedNext
            applyContinuationPageResponse(runtime, state, currentFetched?.response, onPagePeers)
            page++
        }
    } finally {
        prefetchedNext?.cancel()
    }
}

private data class ContinuationStepResult(
    val nextClientHlc: String?,
    val prefetchedNext: Deferred<Result<FetchedContinuationPage?>>?,
)

private suspend fun reconcileAndPrefetchContinuationPage(
    runtime: SyncCycleRuntime,
    scope: CoroutineScope,
    state: ContinuationLoopState,
    currentFetched: FetchedContinuationPage?,
    page: Int,
    weightOverride: Double?,
    latestClientHlc: String?,
    idRemapSink: MutableMap<String, String>?,
): ContinuationStepResult {
    val resp = currentFetched?.response
    if (currentFetched == null || resp == null || resp.resetRequired) {
        return ContinuationStepResult(nextClientHlc = latestClientHlc, prefetchedNext = null)
    }
    val nextClientHlc = maxHlc(latestClientHlc, resp.serverHlc).takeIf { it.isNotBlank() }
    val prefetched =
        launchPrefetchIfEligible(
            env = runtime.env,
            scope = scope,
            state = state,
            resp = resp,
            nextPageIndex = page + 1,
            weightOverride = weightOverride,
            clientHlc = nextClientHlc,
        )
    runtime.tracker.onPullPageReceived(page + CONTINUATION_PAGE_OFFSET, resp)
    val nextCursor =
        if (resp.syncSeq > state.pageSeq) {
            resolveNextCursorToPersist(state.settings.lastPeerSyncCursor, resp.syncSeq)
        } else {
            null
        }
    val persistCursorFlag = nextCursor?.let(runtime.cursorSession::encodeInTxCursorFlag)
    reconcileContinuationPage(
        runtime = runtime,
        currentSettings = state.settings,
        fetched = currentFetched,
        nextCursor = nextCursor,
        persistCursorInTx = persistCursorFlag,
        idRemapSink = idRemapSink,
    )
    runtime.tracker.onPullPageApplied(resp)
    return ContinuationStepResult(nextClientHlc = nextClientHlc, prefetchedNext = prefetched)
}

private fun launchPrefetchIfEligible(
    env: PeerSyncEnv,
    scope: CoroutineScope,
    state: ContinuationLoopState,
    resp: PeerSyncResponseDto,
    nextPageIndex: Int,
    weightOverride: Double?,
    clientHlc: String?,
): Deferred<Result<FetchedContinuationPage?>>? {
    val canPrefetchNext =
        resp.hasMore && resp.syncSeq > state.pageSeq && nextPageIndex < MAX_DELTA_CONTINUATION_PAGES
    if (!canPrefetchNext) return null
    return launchContinuationPageFetch(
        env = env,
        scope = scope,
        currentSettings = state.settings,
        sinceSeq = resp.syncSeq,
        weightOverride = weightOverride,
        clientHlc = clientHlc,
    )
}

private fun launchContinuationPageFetch(
    env: PeerSyncEnv,
    scope: CoroutineScope,
    currentSettings: Settings,
    sinceSeq: Long,
    weightOverride: Double?,
    clientHlc: String?,
): Deferred<Result<FetchedContinuationPage?>> = scope.async {
    runSuspendCatching {
        fetchContinuationPageOverNetwork(
            env = env,
            currentSettings = currentSettings,
            sinceSeq = sinceSeq,
            weightOverride = weightOverride,
            clientHlc = clientHlc,
        )
    }
}

private suspend fun awaitOrFetchContinuationPage(
    env: PeerSyncEnv,
    prefetched: Deferred<Result<FetchedContinuationPage?>>?,
    state: ContinuationLoopState,
    weightOverride: Double?,
    clientHlc: String?,
    completedPages: Int,
): FetchedContinuationPage? =
    try {
        if (prefetched != null) {
            prefetched.await().getOrThrow()
        } else {
            fetchContinuationPageOverNetwork(
                env = env,
                currentSettings = state.settings,
                sinceSeq = state.pageSeq,
                weightOverride = weightOverride,
                clientHlc = clientHlc,
            )
        }
    } catch (err: IOException) {
        currentCoroutineContext().ensureActive()
        val isAuthStatus =
            err is HttpStatusException &&
                (err.statusCode == HTTP_UNAUTHORIZED || err.statusCode == HTTP_FORBIDDEN)
        if (isAuthStatus) {
            throw err
        }
        if (state.pageSeq > 0L && state.anyForwardProgress) {
            val detail = err.message?.takeIf { it.isNotBlank() } ?: NETWORK_ERROR_DETAIL
            val prefix =
                if (err is SocketTimeoutException) {
                    "Sync timed out after page $completedPages"
                } else {
                    "Sync interrupted after page $completedPages"
                }
            throw IncompleteSyncException("$prefix: $detail", err)
        }
        throw err
    }

private suspend fun applyContinuationPageResponse(
    runtime: SyncCycleRuntime,
    state: ContinuationLoopState,
    pageResp: PeerSyncResponseDto?,
    onPagePeers: (List<PeerNodeDto>) -> Unit,
) {
    val env = runtime.env
    when {
        pageResp?.resetRequired == true -> {
            runtime.cursorSession.persistResetAndMirror(
                dao = env.dao,
                writeLock = env.writeLock,
                resetReason = pageResp.resetReason,
                resetCursor = RESET_CURSOR_VALUE,
                onSyncCursorUpdated = env.onSyncCursorUpdated,
            )
            state.settings = state.settings.copy(lastPeerSyncCursor = RESET_CURSOR_VALUE)
            state.resetTriggered = true
            state.resetReason = pageResp.resetReason
            state.hasMore = false
            state.lastDigest = null
        }
        pageResp != null && pageResp.syncSeq > state.pageSeq -> {
            onPagePeers(pageResp.activePeers)
            state.settings = advanceInMemorySyncSeq(state.settings, pageResp.syncSeq)
            state.pageSeq = pageResp.syncSeq
            state.hasMore = pageResp.hasMore
            state.lastDigest = pageResp.collectionMembershipsDigest
            state.anyForwardProgress = true
            state.hasAutoDownloadChanges =
                state.hasAutoDownloadChanges || hasIncomingAutoDownloadTrigger(env.dao, pageResp)
        }
        pageResp != null && isCaughtUpTerminalContinuationPage(pageResp, state.pageSeq) -> {
            onPagePeers(pageResp.activePeers)
            state.hasMore = false
            state.lastDigest = pageResp.collectionMembershipsDigest
        }
        else -> {
            state.aborted = true
            state.hasMore = false
            state.lastDigest = null
        }
    }
}

private fun resolveNextCursorToPersist(previousCursor: String, candidateSeq: Long): String? {
    if (!shouldAdvanceSyncSeq(previousCursor, candidateSeq)) return null
    val nextCursor = candidateSeq.toString()
    return nextCursor.takeIf { it != previousCursor }
}

private fun advanceInMemorySyncSeq(settings: Settings, candidateSeq: Long): Settings =
    if (shouldAdvanceSyncSeq(settings.lastPeerSyncCursor, candidateSeq)) {
        settings.copy(lastPeerSyncCursor = candidateSeq.toString())
    } else {
        settings
    }

private suspend fun fetchContinuationPageOverNetwork(
    env: PeerSyncEnv,
    currentSettings: Settings,
    sinceSeq: Long,
    weightOverride: Double?,
    clientHlc: String?,
): FetchedContinuationPage? {
    val effectiveWeight = if (env.networkTier == NetworkTier.OFFLINE) 0.0 else weightOverride
    val request =
        PeerSyncRequestDto(
            peerId = currentSettings.peerId,
            deviceName = currentSettings.deviceName,
            networkTier = env.networkTier.wireValue,
            weight = effectiveWeight,
            sinceSeq = sinceSeq,
            clientHlc = clientHlc,
        )
    val response =
        env.serverApi.syncPeer(
            serverUrl = currentSettings.serverUrl,
            token = currentSettings.bearerToken,
            request = request,
        ) ?: return null
    return FetchedContinuationPage(request = request, response = response)
}

private suspend fun reconcileContinuationPage(
    runtime: SyncCycleRuntime,
    currentSettings: Settings,
    fetched: FetchedContinuationPage,
    nextCursor: String?,
    persistCursorInTx: String?,
    idRemapSink: MutableMap<String, String>?,
) {
    val env = runtime.env
    val appliedChanges = runtime.deltaAccumulator?.let { SyncPullAppliedChanges() }
    val pageRemap =
        reconcilePeerSyncResponse(
            dao = env.dao,
            response = fetched.response,
            writeLock = env.writeLock,
            localPeerId = currentSettings.peerId,
            sentBatch = TrackedOutgoingSyncBatch(request = fetched.request),
            catalogStore = env.catalogStore,
            onEntityStage = runtime.tracker::onReconcileStage,
            sessionCache = runtime.sessionCache,
            persistCursorInTx = persistCursorInTx,
            onCursorCommittedInTx = {
                if (nextCursor != null) {
                    runtime.cursorSession.recordCommitted(
                        nextCursor = nextCursor,
                        persistedToSqlite = persistCursorInTx != null,
                    )
                }
            },
            pullAppliedChanges = appliedChanges,
        )
    if (appliedChanges != null) {
        runtime.deltaAccumulator.mergeAppliedPull(appliedChanges)
    }
    idRemapSink?.putAll(pageRemap)
}

private fun OverflowDrainState.expectsMultipleRounds(): Boolean =
    queues.remainingIds.size > budgets.maxEntries ||
        queues.remainingBoardSnapshotIds.size > 1 ||
        queues.remainingIds.isNotEmpty() && queues.remainingBoardSnapshotIds.isNotEmpty()

private suspend fun drainOverflowEntryPushes(
    runtime: SyncCycleRuntime,
    initialOutcome: ContinuationOutcome,
    initialRound: SinglePeerSyncResult,
    weightOverride: Double?,
    onPagePeers: (List<PeerNodeDto>) -> Unit,
): ContinuationOutcome {
    val state =
        OverflowDrainState.create(
            initialSettings = initialOutcome.settings,
            initialCaughtUp = initialOutcome.caughtUp,
            initialDigest = initialOutcome.collectionMembershipsDigest,
            initialRound = initialRound,
        )
    var roundIdx = 0
    var keepDraining = state.hasRemainingWork()
    var hasAutoDownloadChanges = initialOutcome.hasAutoDownloadChanges
    var throttleEntered = false
    try {
        while (keepDraining && roundIdx < MAX_OVERFLOW_PUSH_ROUNDS) {
            if (!throttleEntered && (roundIdx > 0 || state.expectsMultipleRounds())) {
                runtime.env.throttleGuard.enter()
                throttleEntered = true
            }
            val stepResult = executeOverflowDrainStep(runtime, state, weightOverride, onPagePeers)
            keepDraining = stepResult.keepDraining
            hasAutoDownloadChanges = hasAutoDownloadChanges || stepResult.hasAutoDownloadChanges
            roundIdx++
        }
    } finally {
        if (throttleEntered) {
            runtime.env.throttleGuard.exit()
        }
    }
    val fullyDrained = state.caughtUp && !state.hasRemainingWork()
    return ContinuationOutcome(
        settings = state.settings,
        caughtUp = fullyDrained,
        incompleteReason = state.incompleteReason,
        collectionMembershipsDigest = if (fullyDrained) state.collectionMembershipsDigest else null,
        hasAutoDownloadChanges = hasAutoDownloadChanges,
    )
}

private data class OverflowDrainStepOutcome(
    val keepDraining: Boolean,
    val hasAutoDownloadChanges: Boolean = false,
)

private suspend fun executeOverflowDrainStep(
    runtime: SyncCycleRuntime,
    state: OverflowDrainState,
    weightOverride: Double?,
    onPagePeers: (List<PeerNodeDto>) -> Unit,
): OverflowDrainStepOutcome {
    val prevProgress = state.snapshotProgress()
    val attemptedForcedIds = state.nextForcedEntryBatch()
    val attempt =
        runRoundAndContinuePages(
            runtime = runtime,
            currentSettings = state.settings,
            options = buildOverflowRoundOptions(state, weightOverride, attemptedForcedIds),
            startingSinceSeq = parseSyncSeqCursor(state.settings.lastPeerSyncCursor),
            weightOverride = weightOverride,
            onPagePeers = onPagePeers,
        )
    val nextRound = attempt?.initialRound
    if (nextRound == null || nextRound.response.resetRequired) {
        recordOverflowStepFailure(runtime, state, nextRound, onPagePeers)
        return OverflowDrainStepOutcome(keepDraining = false)
    }
    state.queues.alreadySentIds.addAll(nextRound.sentEntryIds)
    val contOutcome = checkNotNull(attempt.continuation)
    state.settings = contOutcome.settings
    state.caughtUp = contOutcome.caughtUp
    if (contOutcome.incompleteReason != null) {
        state.incompleteReason = contOutcome.incompleteReason
    } else if (contOutcome.resetTriggered) {
        state.incompleteReason = formatMidSyncResetError(contOutcome.resetReason)
    }
    state.collectionMembershipsDigest = contOutcome.collectionMembershipsDigest
    val keepDraining =
        !contOutcome.resetTriggered &&
            state.updateAfterRound(nextRound, attemptedForcedIds, prevProgress)
    return OverflowDrainStepOutcome(
        keepDraining = keepDraining,
        hasAutoDownloadChanges = contOutcome.hasAutoDownloadChanges,
    )
}

private fun buildOverflowRoundOptions(
    state: OverflowDrainState,
    weightOverride: Double?,
    attemptedForcedIds: Set<String>,
): SyncRoundOptions =
    SyncRoundOptions(
        weightOverride = weightOverride,
        forcedEntryIds = attemptedForcedIds,
        excludeEntryIds = state.queues.alreadySentIds,
        quarantinedEntryIds = state.queues.quarantinedIds,
        maxPayloadBytes = state.budgets.maxPayloadBytes,
        maxEntries = state.budgets.maxEntries,
        maxBoardSnapshotItems = state.budgets.maxBoardSnapshotItems,
        quarantinedBoardSnapshotIds = state.queues.quarantinedBoardSnapshotIds,
        queuedOverflowEntryCount = (state.queues.remainingIds - attemptedForcedIds).size,
        isOverflowDrainRound = true,
    )

private suspend fun recordOverflowStepFailure(
    runtime: SyncCycleRuntime,
    state: OverflowDrainState,
    nextRound: SinglePeerSyncResult?,
    onPagePeers: (List<PeerNodeDto>) -> Unit,
) {
    state.caughtUp = false
    state.collectionMembershipsDigest = null
    if (nextRound == null) {
        state.incompleteReason = "Sync failed: server could not accept follow-up sync batch"
    } else {
        val env = runtime.env
        runtime.cursorSession.persistResetAndMirror(
            dao = env.dao,
            writeLock = env.writeLock,
            resetReason = nextRound.response.resetReason,
            resetCursor = RESET_CURSOR_VALUE,
            onSyncCursorUpdated = env.onSyncCursorUpdated,
        )
        state.settings = state.settings.copy(lastPeerSyncCursor = RESET_CURSOR_VALUE)
        state.incompleteReason =
            "Sync failed: server reset cursor while uploading changes " +
                "(${nextRound.response.resetReason ?: UNKNOWN_RESET_REASON})"
        onPagePeers(nextRound.response.activePeers)
    }
}

private suspend fun fetchSinglePeerSyncRound(
    env: PeerSyncEnv,
    currentSettings: Settings,
    options: SyncRoundOptions,
    tracker: SyncProgressTracker,
): FetchedInitialRound? {
    val tracked =
        buildTrackedPeerSyncRequest(
            dao = env.dao,
            config = buildSyncRoundRequestConfig(currentSettings, env.networkTier, options),
        )
    val overflowCount =
        options.queuedOverflowEntryCount +
            tracked.byteOverflowEntryIds.size +
            tracked.countOverflowEntryIds.size
    if (hasOutgoingSyncPayload(tracked.request) || overflowCount > 0) {
        tracker.startUpload(tracked.request, extraOverflowEntries = overflowCount)
    }
    val roundCall =
        callSyncPeerRound(env, currentSettings, tracked.request, options.maxPayloadBytes)
            ?: return null
    return FetchedInitialRound(tracked = tracked, roundCall = roundCall)
}

private suspend fun reconcileSyncRoundCall(
    runtime: SyncCycleRuntime,
    currentSettings: Settings,
    options: SyncRoundOptions,
    tracked: TrackedOutgoingSyncBatch,
    effectiveTracked: TrackedOutgoingSyncBatch,
    roundCall: SyncRoundCallResult,
    onWriteTxEntered: (() -> Unit)? = null,
): SinglePeerSyncResult {
    val env = runtime.env
    val tracker = runtime.tracker
    val response = roundCall.response
    tracker.markUploadAccepted(effectiveTracked.request)
    val reportPull =
        !options.isOverflowDrainRound || response.hasMore || hasIncomingSyncRecords(response)
    if (reportPull) {
        tracker.onPullPageReceived(pageNumber = INITIAL_PULL_PAGE_NUMBER, response = response)
    }
    val nextCursor =
        resolveNextCursorToPersist(currentSettings.lastPeerSyncCursor, response.syncSeq)
    val persistCursorFlag = nextCursor?.let(runtime.cursorSession::encodeInTxCursorFlag)
    val appliedChanges = runtime.deltaAccumulator?.let { SyncPullAppliedChanges() }
    val roundRemap =
        reconcilePeerSyncResponse(
            dao = env.dao,
            response = response,
            writeLock = env.writeLock,
            localPeerId = currentSettings.peerId,
            sentBatch = effectiveTracked,
            catalogStore = env.catalogStore,
            onEntityStage = if (reportPull) tracker::onReconcileStage else NOOP_ENTITY_STAGE,
            sessionCache = runtime.sessionCache,
            persistCursorInTx = persistCursorFlag,
            onWriteTxEntered = onWriteTxEntered,
            onCursorCommittedInTx = {
                if (nextCursor != null) {
                    runtime.cursorSession.recordCommitted(
                        nextCursor = nextCursor,
                        persistedToSqlite = persistCursorFlag != null,
                    )
                }
            },
            pullAppliedChanges = appliedChanges,
        )
    runtime.deltaAccumulator?.let { acc ->
        acc.recordAcceptedUpload(effectiveTracked)
        if (appliedChanges != null) {
            acc.mergeAppliedPull(appliedChanges)
        }
    }
    if (reportPull) {
        tracker.onPullPageApplied(response)
    }
    options.idRemapSink?.putAll(roundRemap)
    val hasAutoDownload = hasIncomingAutoDownloadTrigger(env.dao, response, roundRemap)
    return buildSinglePeerSyncResult(
        originalTracked = tracked,
        effectiveTracked = effectiveTracked,
        roundCall = roundCall,
        hasAutoDownloadChanges = hasAutoDownload,
    )
}

private fun buildSyncRoundRequestConfig(
    currentSettings: Settings,
    networkTier: NetworkTier,
    options: SyncRoundOptions,
): PeerSyncRequestConfig =
    PeerSyncRequestConfig(
        peerId = currentSettings.peerId,
        deviceName = currentSettings.deviceName,
        networkTier = networkTier,
        sinceSeq =
            options.sinceSeqOverride ?: parseSyncSeqCursor(currentSettings.lastPeerSyncCursor),
        isResetRetry = options.isResetRetry,
        weightOverride = options.weightOverride,
        forcedEntryIds = options.forcedEntryIds,
        excludeEntryIds = options.excludeEntryIds,
        quarantinedEntryIds = options.quarantinedEntryIds,
        maxPayloadBytes = options.maxPayloadBytes,
        maxEntries = options.maxEntries,
        maxBoardSnapshotItems = options.maxBoardSnapshotItems,
        quarantinedBoardSnapshotIds = options.quarantinedBoardSnapshotIds,
    )

private suspend fun callSyncPeerRound(
    env: PeerSyncEnv,
    currentSettings: Settings,
    request: PeerSyncRequestDto,
    currentMaxPayloadBytes: Int,
): SyncRoundCallResult? {
    val primary = runSuspendCatching {
        env.serverApi.syncPeer(
            serverUrl = currentSettings.serverUrl,
            token = currentSettings.bearerToken,
            request = request,
        )
    }
    val error = primary.exceptionOrNull()
    val payloadProblem = (error as? ProblemDetailsException)?.takeIf(::isPayloadTooLargeProblem)
    return when {
        error == null -> {
            primary.getOrNull()?.let { SyncRoundCallResult(response = it) }
        }
        payloadProblem != null && has413SplittablePayload(request) -> {
            retrySyncRoundAfter413(
                originalRequest = request,
                initialProblem = payloadProblem,
                currentMaxPayloadBytes = currentMaxPayloadBytes,
            ) { candidate ->
                env.serverApi.syncPeer(
                    serverUrl = currentSettings.serverUrl,
                    token = currentSettings.bearerToken,
                    request = candidate,
                )
            }
        }
        request.sinceSeq == 0L && isOversizedResponseError(error) -> {
            null
        }
        else -> {
            throw error
        }
    }
}

private data class FetchedContinuationPage(
    val request: PeerSyncRequestDto,
    val response: PeerSyncResponseDto,
)

private fun formatMidSyncResetError(resetReason: String?): String =
    "Sync failed: server reset cursor mid-sync (${resetReason ?: UNKNOWN_RESET_REASON})"

private fun buildContinuationOutcome(state: ContinuationLoopState): ContinuationOutcome {
    val incompleteReason =
        when {
            state.resetTriggered -> null
            state.aborted -> "Sync failed: server sync cursor did not advance"
            state.hasMore -> "Sync failed: exceeded $MAX_DELTA_CONTINUATION_PAGES sync pages"
            else -> null
        }
    val caughtUp = !state.hasMore && !state.resetTriggered && !state.aborted
    return ContinuationOutcome(
        settings = state.settings,
        resetTriggered = state.resetTriggered,
        resetReason = state.resetReason,
        caughtUp = caughtUp,
        incompleteReason = incompleteReason,
        collectionMembershipsDigest = if (caughtUp) state.lastDigest else null,
        hasAutoDownloadChanges = state.hasAutoDownloadChanges,
    )
}

private data class InitialRoundAttempt(
    val settings: Settings,
    val round: SinglePeerSyncResult,
    val continuation: ContinuationOutcome?,
    val didReset: Boolean,
)

private data class ContinuationOutcome(
    val settings: Settings,
    val resetTriggered: Boolean = false,
    val resetReason: String? = null,
    val caughtUp: Boolean = false,
    val incompleteReason: String? = null,
    val collectionMembershipsDigest: String? = null,
    val hasAutoDownloadChanges: Boolean = false,
)

private data class SyncRoundOptions(
    val weightOverride: Double? = null,
    val sinceSeqOverride: Long? = null,
    val isResetRetry: Boolean = false,
    val forcedEntryIds: Set<String> = emptySet(),
    val excludeEntryIds: Set<String> = emptySet(),
    val quarantinedEntryIds: Set<String> = emptySet(),
    val maxPayloadBytes: Int = MAX_PEER_SYNC_PAYLOAD_BYTES,
    val maxEntries: Int = MAX_PEER_SYNC_ENTRIES,
    val maxBoardSnapshotItems: Int = Int.MAX_VALUE,
    val quarantinedBoardSnapshotIds: Set<String> = emptySet(),
    val idRemapSink: MutableMap<String, String>? = null,
    val queuedOverflowEntryCount: Int = 0,
    val isOverflowDrainRound: Boolean = false,
)

private class ContinuationLoopState(
    var settings: Settings,
    var pageSeq: Long,
    var hasMore: Boolean,
    var aborted: Boolean,
    var lastDigest: String?,
    var resetTriggered: Boolean = false,
    var resetReason: String? = null,
    var anyForwardProgress: Boolean = false,
    var hasAutoDownloadChanges: Boolean = false,
)

private suspend fun loadInitialThroughputWeight(
    dao: RocheDao,
    localPeerId: String,
    activePeers: List<PeerNodeDto>,
): Double {
    val stored =
        dao.getLocalSyncFlag(FLAG_LOCAL_THROUGHPUT_WEIGHT)?.trim()?.toDoubleOrNull()?.takeIf {
            it.isFinite() && it > 0.0
        }
    if (stored != null) return stored.coerceIn(MIN_PEER_WEIGHT, MAX_PEER_WEIGHT)
    val fromPeers =
        activePeers
            .firstOrNull { it.peerId == localPeerId }
            ?.weight
            ?.takeIf { it.isFinite() && it > 0.0 }
    return fromPeers?.coerceIn(MIN_PEER_WEIGHT, MAX_PEER_WEIGHT) ?: DEFAULT_ONLINE_PEER_WEIGHT
}

internal fun foldThroughputSamplesIntoEwma(
    currentWeight: Double,
    samples: List<FeedPollSample>,
): Double {
    var weight = currentWeight
    for (sample in samples) {
        val sampleWeight =
            computeThroughputWeight(
                feedsCompleted = 1,
                itemsProcessed = sample.itemsProcessed,
                elapsedSeconds = sample.elapsedSeconds,
            )
        weight = updateThroughputEwma(weight, sampleWeight)
    }
    return weight
}

internal suspend fun pollCooperativeFeedsOnDevice(
    dao: RocheDao,
    publicWebFetcher: PublicWebFetcher,
    localPeerId: String,
    activePeers: List<PeerNodeDto>,
    writeLock: DbWriteLock,
    nowInstant: Instant? = null,
    clock: () -> Instant = { Instant.now().truncatedTo(ChronoUnit.SECONDS) },
    onProgressInit: (Int) -> Unit = {},
    onEntityPolled: () -> Unit = {},
    permits: Semaphore = Semaphore(COOPERATIVE_POLL_MAX_CONCURRENCY),
    persistMeasuredWeight: Boolean = true,
    batchThrottle: CooperativePollBatchThrottle? = null,
    throttleGuard: MultiPageThrottleGuard? = null,
): CooperativePollOutcome =
    pollCooperativeEntities(
        CooperativePollConfig(
            dao = dao,
            localPeerId = localPeerId,
            activePeers = activePeers,
            writeLock = writeLock,
            effectiveClock = resolvePollClock(nowInstant, clock),
            onProgressInit = onProgressInit,
            onEntityPolled = onEntityPolled,
            permits = permits,
            persistMeasuredWeight = persistMeasuredWeight,
            batchThrottle = batchThrottle,
            throttleGuard = throttleGuard,
            loadCandidates = { dao.getAllFeeds() },
            entityId = { it.id },
            isDueForPeer = { cache, feed, peers, sliceNow ->
                cache.shouldPollFeed(peers, feed, sliceNow)
            },
            isAutoDownloadCandidate = { feed -> feed.isActive && feed.autoDownloadEpisodes },
            pollOne = { feed, effectiveClock ->
                LocalFeedPoller.pollFeed(
                    dao = dao,
                    publicWebFetcher = publicWebFetcher,
                    feed = feed,
                    localPeerId = localPeerId,
                    clock = effectiveClock,
                    writeLock = writeLock,
                )
            },
        )
    )

internal suspend fun pollCooperativeBoardsOnDevice(
    dao: RocheDao,
    publicWebFetcher: PublicWebFetcher,
    localPeerId: String,
    activePeers: List<PeerNodeDto>,
    writeLock: DbWriteLock,
    adapterRegistry: BoardAdapterRegistry = BoardAdapterRegistry.default(publicWebFetcher),
    nowInstant: Instant? = null,
    clock: () -> Instant = { Instant.now().truncatedTo(ChronoUnit.SECONDS) },
    onProgressInit: (Int) -> Unit = {},
    onEntityPolled: () -> Unit = {},
    permits: Semaphore = Semaphore(COOPERATIVE_POLL_MAX_CONCURRENCY),
    persistMeasuredWeight: Boolean = true,
    batchThrottle: CooperativePollBatchThrottle? = null,
    throttleGuard: MultiPageThrottleGuard? = null,
): CooperativePollOutcome =
    pollCooperativeEntities(
        CooperativePollConfig(
            dao = dao,
            localPeerId = localPeerId,
            activePeers = activePeers,
            writeLock = writeLock,
            effectiveClock = resolvePollClock(nowInstant, clock),
            onProgressInit = onProgressInit,
            onEntityPolled = onEntityPolled,
            permits = permits,
            persistMeasuredWeight = persistMeasuredWeight,
            batchThrottle = batchThrottle,
            throttleGuard = throttleGuard,
            loadCandidates = { dao.getActiveBoards() },
            entityId = { it.id },
            isDueForPeer = { cache, board, peers, sliceNow ->
                cache.shouldPollBoard(peers, board, sliceNow.epochSecond)
            },
            pollOne = { board, effectiveClock ->
                LocalBoardPoller.pollBoard(
                    dao = dao,
                    publicWebFetcher = publicWebFetcher,
                    board = board,
                    localPeerId = localPeerId,
                    adapterRegistry = adapterRegistry,
                    clock = effectiveClock,
                    writeLock = writeLock,
                )
            },
        )
    )

private fun resolvePollClock(nowInstant: Instant?, clock: () -> Instant): () -> Instant =
    nowInstant?.let { fixed -> { fixed } } ?: clock

private data class CooperativePollConfig<T>(
    val dao: RocheDao,
    val localPeerId: String,
    val activePeers: List<PeerNodeDto>,
    val writeLock: DbWriteLock,
    val effectiveClock: () -> Instant,
    val onProgressInit: (Int) -> Unit,
    val onEntityPolled: () -> Unit,
    val permits: Semaphore,
    val persistMeasuredWeight: Boolean,
    val batchThrottle: CooperativePollBatchThrottle? = null,
    val throttleGuard: MultiPageThrottleGuard? = null,
    val loadCandidates: suspend () -> List<T>,
    val entityId: (T) -> String,
    val isDueForPeer: (PeerPollDecisionCache, T, List<PeerNodeDto>, Instant) -> Boolean,
    val isAutoDownloadCandidate: (T) -> Boolean = { false },
    val pollOne: suspend (T, () -> Instant) -> Result<Int>,
)

private class CooperativePollState(
    var currentPeers: List<PeerNodeDto>,
    var ewmaWeight: Double,
    val decisionCache: PeerPollDecisionCache,
    var polledCount: Int = 0,
    var measuredWeight: Double? = null,
    var hasAutoDownloadCandidates: Boolean = false,
) {
    val mutex = Mutex()
    val attemptedIds = HashSet<String>()
    val samples = ArrayList<FeedPollSample>()
}

private suspend fun <T> pollCooperativeEntities(
    rawConfig: CooperativePollConfig<T>
): CooperativePollOutcome {
    val ownedThrottle =
        rawConfig.throttleGuard
            ?.takeIf { rawConfig.batchThrottle == null }
            ?.let(::CooperativePollBatchThrottle)
    val config = ownedThrottle?.let { rawConfig.copy(batchThrottle = it) } ?: rawConfig
    return try {
        val state =
            CooperativePollState(
                currentPeers = config.activePeers,
                ewmaWeight =
                    loadInitialThroughputWeight(config.dao, config.localPeerId, config.activePeers),
                decisionCache = PeerPollDecisionCache(config.localPeerId, config.activePeers),
            )
        val allCandidates = config.loadCandidates()
        var roundNow = config.effectiveClock()
        var roundPeers = state.currentPeers
        var roundCandidates = selectUnattemptedDueCandidates(allCandidates, state, roundNow, config)
        if (roundCandidates.isEmpty()) {
            return CooperativePollOutcome(0, 0, null)
        }
        var reportedTotal = roundCandidates.size
        config.batchThrottle?.onDueSourcesDiscovered(reportedTotal)
        config.onProgressInit(reportedTotal)
        while (roundCandidates.isNotEmpty()) {
            runCooperativePollPoolRound(
                candidates = roundCandidates,
                permits = config.permits,
                state = state,
                roundPeers = roundPeers,
                roundNow = roundNow,
                config = config,
            )
            val (nextRound, updatedTotal) =
                state.mutex.withLock {
                    roundNow = config.effectiveClock()
                    roundPeers = state.currentPeers
                    val next =
                        selectUnattemptedDueCandidates(allCandidates, state, roundNow, config)
                    val totalAfterRound = state.attemptedIds.size + next.size
                    next to totalAfterRound
                }
            roundCandidates = nextRound
            if (roundCandidates.isNotEmpty() && updatedTotal != reportedTotal) {
                reportedTotal = updateCooperativePollTotal(config, reportedTotal, updatedTotal)
            }
        }
        if (state.attemptedIds.size != reportedTotal) {
            config.onProgressInit(state.attemptedIds.size)
        }
        finalizeCooperativePollOutcome(config, state)
    } finally {
        ownedThrottle?.close()
    }
}

private suspend fun <T> finalizeCooperativePollOutcome(
    config: CooperativePollConfig<T>,
    state: CooperativePollState,
): CooperativePollOutcome {
    val finalWeight = state.measuredWeight
    if (config.persistMeasuredWeight && finalWeight != null) {
        persistMeasuredThroughputWeight(config.dao, config.writeLock, finalWeight)
    }
    return CooperativePollOutcome(
        polledFeedsCount = state.polledCount,
        attemptedFeedsCount = state.attemptedIds.size,
        measuredWeight = finalWeight,
        hasAutoDownloadCandidates = state.hasAutoDownloadCandidates,
        samples = state.samples.toList(),
    )
}

private fun <T> updateCooperativePollTotal(
    config: CooperativePollConfig<T>,
    previousTotal: Int,
    updatedTotal: Int,
): Int {
    val delta = (updatedTotal - previousTotal).coerceAtLeast(0)
    if (delta > 0) {
        config.batchThrottle?.onDueSourcesDiscovered(delta)
    }
    config.onProgressInit(updatedTotal)
    return updatedTotal
}

private suspend fun persistMeasuredThroughputWeight(
    dao: RocheDao,
    writeLock: DbWriteLock,
    finalWeight: Double,
) {
    writeLock.withBackgroundLock {
        dao.upsertLocalSyncFlag(
            LocalSyncFlagEntity(
                flagKey = FLAG_LOCAL_THROUGHPUT_WEIGHT,
                flagValue = finalWeight.toString(),
            )
        )
    }
}

private fun <T> selectUnattemptedDueCandidates(
    allCandidates: List<T>,
    state: CooperativePollState,
    now: Instant,
    config: CooperativePollConfig<T>,
): List<T> = allCandidates.filter { candidate ->
    config.entityId(candidate) !in state.attemptedIds &&
        config.isDueForPeer(state.decisionCache, candidate, state.currentPeers, now)
}

private suspend fun <T> runCooperativePollPoolRound(
    candidates: List<T>,
    permits: Semaphore,
    state: CooperativePollState,
    roundPeers: List<PeerNodeDto>,
    roundNow: Instant,
    config: CooperativePollConfig<T>,
) = coroutineScope {
    for (candidate in candidates) {
        launch {
            pollCooperativeCandidateWithPermit(
                candidate = candidate,
                permits = permits,
                state = state,
                roundPeers = roundPeers,
                roundNow = roundNow,
                config = config,
            )
        }
    }
}

private suspend fun <T> pollCooperativeCandidateWithPermit(
    candidate: T,
    permits: Semaphore,
    state: CooperativePollState,
    roundPeers: List<PeerNodeDto>,
    roundNow: Instant,
    config: CooperativePollConfig<T>,
) = permits.withPermit {
    if (claimCooperativeCandidate(candidate, state, roundPeers, roundNow, config)) {
        pollSingleCooperativeEntity(candidate, state, config)
    }
}

private suspend fun <T> claimCooperativeCandidate(
    candidate: T,
    state: CooperativePollState,
    roundPeers: List<PeerNodeDto>,
    roundNow: Instant,
    config: CooperativePollConfig<T>,
): Boolean =
    state.mutex.withLock {
        val id = config.entityId(candidate)
        val now = if (state.currentPeers === roundPeers) roundNow else config.effectiveClock()
        val stillDue =
            id !in state.attemptedIds &&
                config.isDueForPeer(state.decisionCache, candidate, state.currentPeers, now)
        if (stillDue) state.attemptedIds.add(id) else false
    }

private suspend fun <T> pollSingleCooperativeEntity(
    candidate: T,
    state: CooperativePollState,
    config: CooperativePollConfig<T>,
) {
    val startedNanos = System.nanoTime()
    val outcome = config.pollOne(candidate, config.effectiveClock)
    val elapsedSeconds = (System.nanoTime() - startedNanos).toDouble() / NANOS_PER_SECOND
    val sample =
        outcome.getOrNull()?.let { itemsProcessed ->
            FeedPollSample(itemsProcessed = itemsProcessed, elapsedSeconds = elapsedSeconds)
        }
    if (sample != null) {
        val autoDownloadHit = sample.itemsProcessed > 0 && config.isAutoDownloadCandidate(candidate)
        state.mutex.withLock {
            state.polledCount += 1
            if (autoDownloadHit) {
                state.hasAutoDownloadCandidates = true
            }
            state.samples.add(sample)
            state.ewmaWeight = foldThroughputSamplesIntoEwma(state.ewmaWeight, listOf(sample))
            state.measuredWeight = state.ewmaWeight
            state.currentPeers =
                updateLocalPeerWeight(state.currentPeers, config.localPeerId, state.ewmaWeight)
        }
    }
    config.onEntityPolled()
}

private fun updateLocalPeerWeight(
    peers: List<PeerNodeDto>,
    localPeerId: String,
    newWeight: Double,
): List<PeerNodeDto> = peers.map { peer ->
    if (peer.peerId == localPeerId) peer.copy(weight = newWeight) else peer
}

internal data class PostDrainReconcileOutcome(
    val settings: Settings,
    val latestPeers: List<PeerNodeDto>? = null,
    val incompleteReason: String? = null,
    val hasAutoDownloadChanges: Boolean = false,
) {
    val pullIncomplete: Boolean
        get() = incompleteReason != null
}

internal suspend fun runPostDrainReconcile(
    dao: RocheDao,
    writeLock: DbWriteLock,
    serverApi: RocheServerApi,
    settings: Settings,
    serverDigest: String,
    catalogStore: CatalogSyncPort? = null,
    clockMs: () -> Long = System::currentTimeMillis,
    digestCache: MembershipDigestCache? = null,
    onRepairApplied: ((SyncPullAppliedChanges) -> Unit)? = null,
    onMembershipsPruned: ((Set<Pair<String, String>>) -> Unit)? = null,
    runPull: suspend (Settings, Long, MutableMap<String, String>) -> SyncCycleOutcome?,
): PostDrainReconcileOutcome {
    var latestSettings = settings
    var latestPeers: List<PeerNodeDto>? = null
    var incompleteReason: String? = null
    var hasAutoDownloadChanges = false
    val pullHook: suspend (Long) -> PullResyncResult = { sinceSeq ->
        val remap = HashMap<String, String>()
        val res = runPull(latestSettings, sinceSeq, remap)
        if (res != null) {
            latestSettings = res.settings
            latestPeers = res.latestPeers
            hasAutoDownloadChanges = hasAutoDownloadChanges || res.hasAutoDownloadChanges
            if (res.incompleteReason != null) {
                incompleteReason = res.incompleteReason
            }
        } else {
            incompleteReason = "Sync failed: reconciliation pull could not complete"
        }
        PullResyncResult(
            caughtUp = res?.caughtUp == true,
            syncSeq = parseSyncSeqCursor(latestSettings.lastPeerSyncCursor),
            idRemap = remap,
        )
    }
    reconcileMembershipsIfNeeded(
        ctx =
            ReconcileContext(
                dao = dao,
                writeLock = writeLock,
                serverApi = serverApi,
                settings = latestSettings,
                hooks =
                    ReconcileHooks(onDeltaCatchup = pullHook, onFullPullResync = { pullHook(0L) }),
                catalogStore = catalogStore,
                clockMs = clockMs,
                digestCache = digestCache,
                onRepairApplied = onRepairApplied,
                onMembershipsPruned = onMembershipsPruned,
            ),
        serverDigest = serverDigest,
    )
    return PostDrainReconcileOutcome(
        settings = latestSettings,
        latestPeers = latestPeers,
        incompleteReason = incompleteReason,
        hasAutoDownloadChanges = hasAutoDownloadChanges,
    )
}
