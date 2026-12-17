package com.grayvines.roche.data.sync

import com.grayvines.roche.core.FLAG_LOCAL_HLC
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.boards.BoardAdapterRegistry
import com.grayvines.roche.data.boards.LocalBoardPoller
import com.grayvines.roche.data.boards.pruneExpiredBoardStatesInDao
import com.grayvines.roche.data.catalog.CatalogSyncPort
import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.LocalSyncFlagEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PeerNodeDto
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.ProblemDetailsException
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.settings.Settings
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

internal const val MAX_DELTA_CONTINUATION_PAGES = 10_000
internal const val FLAG_LOCAL_THROUGHPUT_WEIGHT = "local_throughput_weight"
private const val MAX_OVERFLOW_PUSH_ROUNDS = 50
private const val COOPERATIVE_POLL_SLICE_SIZE = 4
private const val NANOS_PER_SECOND = 1_000_000_000.0
private const val INCOMPLETE_SYNC_ERROR = "Sync failed: server changes did not finish syncing"

internal class IncompleteSyncException(message: String) : IllegalStateException(message)

internal data class FeedPollSample(
    val itemsProcessed: Int,
    val elapsedSeconds: Double,
)

internal data class CooperativePollOutcome(
    val polledFeedsCount: Int,
    val attemptedFeedsCount: Int,
    val measuredWeight: Double?,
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
) {
    val droppedEntriesOn413: Boolean
        get() = droppedEntryIdsOn413.isNotEmpty()
}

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
) {
    init {
        require(catalogStore == null || catalogStore.writeLock === writeLock) {
            "CatalogStore must share writeLock"
        }
    }

    internal suspend fun syncAndCooperativePoll(
        currentSettings: Settings,
        initialWeightOverride: Double? = null,
        sinceSeqOverride: Long? = null,
    ): Int? =
        withContext(Dispatchers.Default) {
            syncAndPollInternal(currentSettings, initialWeightOverride, sinceSeqOverride)
        }

    private suspend fun syncAndPollInternal(
        currentSettings: Settings,
        initialWeightOverride: Double?,
        sinceSeqOverride: Long?,
    ): Int? {
        catalogStore?.ensureSystemSeeded()
        writeLock.withWriteTx(dao) { pruneExpiredBoardStatesInDao(dao) }
        val initialCycle =
            runFullSyncCycle(
                currentSettings = currentSettings,
                weightOverride = initialWeightOverride,
                sinceSeqOverride = sinceSeqOverride,
            ) ?: return null
        if (initialCycle.pullIncomplete) {
            throw IncompleteSyncException(initialCycle.incompleteReason ?: INCOMPLETE_SYNC_ERROR)
        }

        val feedPollOutcome =
            if (networkTier != NetworkTier.OFFLINE) {
                pollCooperativeFeedsOnDevice(
                    dao = dao,
                    publicWebFetcher = publicWebFetcher,
                    localPeerId = initialCycle.settings.peerId,
                    activePeers = initialCycle.latestPeers,
                    writeLock = writeLock,
                )
            } else {
                null
            }
        val boardPollOutcome =
            if (networkTier != NetworkTier.OFFLINE) {
                pollCooperativeBoardsOnDevice(
                    dao = dao,
                    publicWebFetcher = publicWebFetcher,
                    localPeerId = initialCycle.settings.peerId,
                    activePeers = initialCycle.latestPeers,
                    writeLock = writeLock,
                )
            } else {
                null
            }
        val attemptedFeeds = feedPollOutcome?.attemptedFeedsCount ?: 0
        val attemptedBoards = boardPollOutcome?.attemptedFeedsCount ?: 0
        if (attemptedFeeds > 0 || attemptedBoards > 0) {
            val measuredWeight = boardPollOutcome?.measuredWeight ?: feedPollOutcome?.measuredWeight
            runPostPollPeerSync(initialCycle.settings, measuredWeight)
        }
        return dao.countItems()
    }

    private suspend fun runPostPollPeerSync(
        currentSettings: Settings,
        measuredWeight: Double?,
    ) {
        val postPollCycle =
            runFullSyncCycle(
                currentSettings = currentSettings,
                weightOverride = measuredWeight,
                allowReconcile = false,
            )
        if (postPollCycle?.pullIncomplete == true) {
            throw IncompleteSyncException(postPollCycle.incompleteReason ?: INCOMPLETE_SYNC_ERROR)
        }
    }

    private suspend fun runFullSyncCycle(
        currentSettings: Settings,
        weightOverride: Double?,
        sinceSeqOverride: Long? = null,
        allowMidCycleReset: Boolean = true,
        isResetRetry: Boolean = false,
        allowReconcile: Boolean = true,
        idRemapSink: MutableMap<String, String>? = null,
    ): SyncCycleOutcome? {
        val startingSinceSeq =
            sinceSeqOverride ?: parseSyncSeqCursor(currentSettings.lastPeerSyncCursor)
        val attempt =
            executeInitialRoundWithResetRetry(
                currentSettings = currentSettings,
                startingSinceSeq = startingSinceSeq,
                weightOverride = weightOverride,
                sinceSeqOverride = sinceSeqOverride,
                isResetRetry = isResetRetry,
                idRemapSink = idRemapSink,
            ) ?: return null
        val initialPeers = attempt.round.response.activePeers
        onPeersUpdated(initialPeers)
        return if (attempt.round.response.resetRequired) {
            persistPendingResetMode(dao, writeLock, attempt.round.response.resetReason)
            SyncCycleOutcome(
                settings = attempt.settings,
                latestPeers = initialPeers,
                caughtUp = false,
                incompleteReason =
                    "Sync failed: server requested repeated reset " +
                        "(${attempt.round.response.resetReason ?: "unknown"})",
            )
        } else {
            finishSyncCycle(
                workingSettings = attempt.settings,
                initialRound = attempt.round,
                initialPeers = initialPeers,
                weightOverride = weightOverride,
                allowMidCycleReset = allowMidCycleReset && !attempt.didReset,
                allowReconcile = allowReconcile && !attempt.didReset && startingSinceSeq > 0L,
                idRemapSink = idRemapSink,
            )
        }
    }

    private suspend fun executeInitialRoundWithResetRetry(
        currentSettings: Settings,
        startingSinceSeq: Long,
        weightOverride: Double?,
        sinceSeqOverride: Long?,
        isResetRetry: Boolean,
        idRemapSink: MutableMap<String, String>?,
    ): InitialRoundAttempt? {
        val effectiveIsResetRetry =
            resolveEffectiveIsResetRetry(dao, startingSinceSeq, isResetRetry)
        val firstRound =
            executeSinglePeerSyncRound(
                currentSettings = currentSettings,
                options =
                    SyncRoundOptions(
                        weightOverride = weightOverride,
                        sinceSeqOverride = sinceSeqOverride,
                        isResetRetry = effectiveIsResetRetry,
                        idRemapSink = idRemapSink,
                    ),
            ) ?: return null
        return if (!firstRound.response.resetRequired) {
            InitialRoundAttempt(currentSettings, firstRound, didReset = false)
        } else {
            val resetMode = persistPendingResetMode(dao, writeLock, firstRound.response.resetReason)
            onSyncCursorUpdated("0")
            val resetSettings = currentSettings.copy(lastPeerSyncCursor = "0")
            val retryRound =
                executeSinglePeerSyncRound(
                    currentSettings = resetSettings,
                    options =
                        SyncRoundOptions(
                            weightOverride = weightOverride,
                            sinceSeqOverride = 0L,
                            isResetRetry = isPullOnlyResetMode(resetMode),
                            idRemapSink = idRemapSink,
                        ),
                )
            retryRound?.let { InitialRoundAttempt(resetSettings, it, didReset = true) }
        }
    }

    private suspend fun finishSyncCycle(
        workingSettings: Settings,
        initialRound: SinglePeerSyncResult,
        initialPeers: List<PeerNodeDto>,
        weightOverride: Double?,
        allowMidCycleReset: Boolean,
        allowReconcile: Boolean,
        idRemapSink: MutableMap<String, String>? = null,
    ): SyncCycleOutcome? {
        var latestPeers = initialPeers
        val updatePeers: (List<PeerNodeDto>) -> Unit = { peers ->
            latestPeers = peers
            onPeersUpdated(peers)
        }
        val cont =
            applyCursorAndContinuePages(
                workingSettings,
                initialRound,
                weightOverride,
                updatePeers,
                idRemapSink,
            )
        return when {
            cont.resetTriggered && allowMidCycleReset -> {
                val retryIsResetRetry =
                    isPullOnlyResetMode(resolveResetModeForReason(cont.resetReason))
                runFullSyncCycle(
                    cont.settings,
                    weightOverride,
                    sinceSeqOverride = 0L,
                    allowMidCycleReset = false,
                    isResetRetry = retryIsResetRetry,
                    allowReconcile = false,
                    idRemapSink = idRemapSink,
                )
            }
            cont.resetTriggered -> {
                SyncCycleOutcome(
                    settings = cont.settings,
                    latestPeers = latestPeers,
                    caughtUp = false,
                    incompleteReason =
                        "Sync failed: server reset cursor mid-sync " +
                            "(${cont.resetReason ?: "unknown"})",
                )
            }
            else -> {
                drainAndReconcileSyncCycle(
                    cont = cont,
                    initialRound = initialRound,
                    latestPeers = latestPeers,
                    weightOverride = weightOverride,
                    allowReconcile = allowReconcile,
                    updatePeers = updatePeers,
                )
            }
        }
    }

    private suspend fun drainAndReconcileSyncCycle(
        cont: ContinuationOutcome,
        initialRound: SinglePeerSyncResult,
        latestPeers: List<PeerNodeDto>,
        weightOverride: Double?,
        allowReconcile: Boolean,
        updatePeers: (List<PeerNodeDto>) -> Unit,
    ): SyncCycleOutcome {
        val drain = drainOverflowEntryPushes(cont, initialRound, weightOverride, updatePeers)
        if (drain.caughtUp) {
            clearPendingResetModeIfSet(dao, writeLock)
        }
        val serverDigest = drain.collectionMembershipsDigest
        val reconcileOutcome =
            if (allowReconcile && drain.caughtUp && !serverDigest.isNullOrBlank()) {
                runPostDrainReconcile(dao, writeLock, serverApi, drain.settings, serverDigest) {
                    curSettings,
                    sinceSeq,
                    remap ->
                    runFullSyncCycle(
                        currentSettings = curSettings,
                        weightOverride = weightOverride,
                        sinceSeqOverride = sinceSeq,
                        allowMidCycleReset = false,
                        isResetRetry = true,
                        allowReconcile = false,
                        idRemapSink = remap,
                    )
                }
            } else {
                PostDrainReconcileOutcome(settings = drain.settings)
            }
        val incompleteReason =
            cont.incompleteReason ?: drain.incompleteReason ?: reconcileOutcome.incompleteReason
        return SyncCycleOutcome(
            settings = reconcileOutcome.settings,
            latestPeers = reconcileOutcome.latestPeers ?: latestPeers,
            caughtUp = drain.caughtUp && !reconcileOutcome.pullIncomplete,
            incompleteReason = incompleteReason,
        )
    }

    private suspend fun applyCursorAndContinuePages(
        baseSettings: Settings,
        round: SinglePeerSyncResult,
        weightOverride: Double?,
        onPagePeers: (List<PeerNodeDto>) -> Unit = onPeersUpdated,
        idRemapSink: MutableMap<String, String>? = null,
    ): ContinuationOutcome {
        val firstResp = round.response
        val state =
            ContinuationLoopState(
                settings = advancePersistedSyncSeq(baseSettings, firstResp.syncSeq),
                pageSeq = firstResp.syncSeq,
                hasMore = firstResp.hasMore && firstResp.syncSeq > 0L,
                aborted = firstResp.hasMore && firstResp.syncSeq <= 0L,
                lastDigest = firstResp.collectionMembershipsDigest,
            )
        var page = 0
        val enteredMultiPage = state.hasMore
        if (enteredMultiPage) {
            onMultiPagePullActiveChanged(true)
        }
        try {
            while (state.hasMore && page < MAX_DELTA_CONTINUATION_PAGES) {
                val pageResp =
                    fetchContinuationPage(
                        currentSettings = state.settings,
                        sinceSeq = state.pageSeq,
                        weightOverride = weightOverride,
                        idRemapSink = idRemapSink,
                    )
                applyContinuationPageResponse(state, pageResp, onPagePeers)
                page++
            }
        } finally {
            if (enteredMultiPage) {
                onMultiPagePullActiveChanged(false)
            }
        }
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
        )
    }

    private suspend fun applyContinuationPageResponse(
        state: ContinuationLoopState,
        pageResp: PeerSyncResponseDto?,
        onPagePeers: (List<PeerNodeDto>) -> Unit,
    ) {
        when {
            pageResp?.resetRequired == true -> {
                persistPendingResetMode(dao, writeLock, pageResp.resetReason)
                onSyncCursorUpdated("0")
                state.settings = state.settings.copy(lastPeerSyncCursor = "0")
                state.resetTriggered = true
                state.resetReason = pageResp.resetReason
                state.hasMore = false
                state.lastDigest = null
            }
            pageResp != null && pageResp.syncSeq > state.pageSeq -> {
                onPagePeers(pageResp.activePeers)
                state.settings = advancePersistedSyncSeq(state.settings, pageResp.syncSeq)
                state.pageSeq = pageResp.syncSeq
                state.hasMore = pageResp.hasMore
                state.lastDigest = pageResp.collectionMembershipsDigest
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

    private suspend fun advancePersistedSyncSeq(
        settings: Settings,
        candidateSeq: Long,
    ): Settings {
        if (!shouldAdvanceSyncSeq(settings.lastPeerSyncCursor, candidateSeq)) {
            return settings
        }
        val nextCursor = candidateSeq.toString()
        if (settings.lastPeerSyncCursor != nextCursor) {
            onSyncCursorUpdated(nextCursor)
        }
        return settings.copy(lastPeerSyncCursor = nextCursor)
    }

    private suspend fun fetchContinuationPage(
        currentSettings: Settings,
        sinceSeq: Long,
        weightOverride: Double?,
        idRemapSink: MutableMap<String, String>? = null,
    ): PeerSyncResponseDto? {
        val effectiveWeight = if (networkTier == NetworkTier.OFFLINE) 0.0 else weightOverride
        val clientHlc = dao.getLocalSyncFlag(FLAG_LOCAL_HLC)
        val request =
            PeerSyncRequestDto(
                peerId = currentSettings.peerId,
                deviceName = currentSettings.deviceName,
                networkTier = networkTier.wireValue,
                weight = effectiveWeight,
                sinceSeq = sinceSeq,
                clientHlc = clientHlc,
            )
        val response =
            serverApi.syncPeer(
                serverUrl = currentSettings.serverUrl,
                token = currentSettings.bearerToken,
                request = request,
            ) ?: return null
        if (!response.resetRequired) {
            val pageRemap =
                reconcilePeerSyncResponse(
                    dao = dao,
                    response = response,
                    writeLock = writeLock,
                    localPeerId = currentSettings.peerId,
                    sentBatch = TrackedOutgoingSyncBatch(request = request),
                    catalogStore = catalogStore,
                )
            idRemapSink?.putAll(pageRemap)
        }
        return response
    }

    private suspend fun drainOverflowEntryPushes(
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
        while (keepDraining && roundIdx < MAX_OVERFLOW_PUSH_ROUNDS) {
            keepDraining = executeOverflowDrainStep(state, weightOverride, onPagePeers)
            roundIdx++
        }
        val fullyDrained = state.caughtUp && !state.hasRemainingWork()
        return ContinuationOutcome(
            settings = state.settings,
            caughtUp = fullyDrained,
            incompleteReason = state.incompleteReason,
            collectionMembershipsDigest =
                if (fullyDrained) state.collectionMembershipsDigest else null,
        )
    }

    private suspend fun executeOverflowDrainStep(
        state: OverflowDrainState,
        weightOverride: Double?,
        onPagePeers: (List<PeerNodeDto>) -> Unit,
    ): Boolean {
        val prevProgress = state.snapshotProgress()
        val attemptedForcedIds = state.nextForcedEntryBatch()
        val nextRound =
            executeSinglePeerSyncRound(
                currentSettings = state.settings,
                options =
                    SyncRoundOptions(
                        weightOverride = weightOverride,
                        forcedEntryIds = attemptedForcedIds,
                        excludeEntryIds = state.queues.alreadySentIds,
                        quarantinedEntryIds = state.queues.quarantinedIds,
                        maxPayloadBytes = state.budgets.maxPayloadBytes,
                        maxEntries = state.budgets.maxEntries,
                        maxBoardSnapshotItems = state.budgets.maxBoardSnapshotItems,
                        quarantinedBoardSnapshotIds = state.queues.quarantinedBoardSnapshotIds,
                    ),
            )
        if (nextRound == null) {
            state.caughtUp = false
            state.incompleteReason = "Sync failed: server could not accept follow-up sync batch"
            state.collectionMembershipsDigest = null
            return false
        }
        if (nextRound.response.resetRequired) {
            persistPendingResetMode(dao, writeLock, nextRound.response.resetReason)
            onSyncCursorUpdated("0")
            state.settings = state.settings.copy(lastPeerSyncCursor = "0")
            state.caughtUp = false
            state.incompleteReason =
                "Sync failed: server reset cursor while uploading changes " +
                    "(${nextRound.response.resetReason ?: "unknown"})"
            state.collectionMembershipsDigest = null
            onPagePeers(nextRound.response.activePeers)
            return false
        }
        state.queues.alreadySentIds.addAll(nextRound.sentEntryIds)
        onPagePeers(nextRound.response.activePeers)
        val contOutcome =
            applyCursorAndContinuePages(
                baseSettings = state.settings,
                round = nextRound,
                weightOverride = weightOverride,
                onPagePeers = onPagePeers,
            )
        state.settings = contOutcome.settings
        state.caughtUp = contOutcome.caughtUp
        if (contOutcome.incompleteReason != null) {
            state.incompleteReason = contOutcome.incompleteReason
        } else if (contOutcome.resetTriggered) {
            state.incompleteReason =
                "Sync failed: server reset cursor mid-sync " +
                    "(${contOutcome.resetReason ?: "unknown"})"
        }
        state.collectionMembershipsDigest = contOutcome.collectionMembershipsDigest
        if (contOutcome.resetTriggered) return false
        return state.updateAfterRound(nextRound, attemptedForcedIds, prevProgress)
    }

    private suspend fun executeSinglePeerSyncRound(
        currentSettings: Settings,
        options: SyncRoundOptions = SyncRoundOptions(),
    ): SinglePeerSyncResult? {
        val effectiveSinceSeq =
            options.sinceSeqOverride ?: parseSyncSeqCursor(currentSettings.lastPeerSyncCursor)
        val tracked =
            buildTrackedPeerSyncRequest(
                dao = dao,
                config =
                    PeerSyncRequestConfig(
                        peerId = currentSettings.peerId,
                        deviceName = currentSettings.deviceName,
                        networkTier = networkTier,
                        sinceSeq = effectiveSinceSeq,
                        isResetRetry = options.isResetRetry,
                        weightOverride = options.weightOverride,
                        forcedEntryIds = options.forcedEntryIds,
                        excludeEntryIds = options.excludeEntryIds,
                        quarantinedEntryIds = options.quarantinedEntryIds,
                        maxPayloadBytes = options.maxPayloadBytes,
                        maxEntries = options.maxEntries,
                        maxBoardSnapshotItems = options.maxBoardSnapshotItems,
                        quarantinedBoardSnapshotIds = options.quarantinedBoardSnapshotIds,
                    ),
            )
        val roundCall = callSyncPeerRound(currentSettings, tracked.request) ?: return null
        val response = roundCall.response
        if (response.resetRequired) {
            return SinglePeerSyncResult(response = response)
        }
        val retriedRequestAfter413 = roundCall.retriedRequestAfter413
        val effectiveTracked =
            if (retriedRequestAfter413 != null) {
                buildRetriedTrackedRequest(tracked, retriedRequestAfter413)
            } else {
                tracked
            }
        val roundRemap =
            reconcilePeerSyncResponse(
                dao = dao,
                response = response,
                writeLock = writeLock,
                localPeerId = currentSettings.peerId,
                sentBatch = effectiveTracked,
                catalogStore = catalogStore,
            )
        options.idRemapSink?.putAll(roundRemap)
        return buildSinglePeerSyncResult(tracked, effectiveTracked, roundCall)
    }

    private suspend fun callSyncPeerRound(
        currentSettings: Settings,
        request: PeerSyncRequestDto,
    ): SyncRoundCallResult? {
        val primary = runSuspendCatching {
            serverApi.syncPeer(
                serverUrl = currentSettings.serverUrl,
                token = currentSettings.bearerToken,
                request = request,
            )
        }
        val error = primary.exceptionOrNull()
        val payloadProblem = (error as? ProblemDetailsException)?.takeIf(::isPayloadTooLargeProblem)
        val hasStrippablePayload =
            request.entries.isNotEmpty() || request.boards.any { !it.snapshotItems.isNullOrEmpty() }
        return when {
            error == null -> {
                primary.getOrNull()?.let { SyncRoundCallResult(response = it) }
            }
            payloadProblem != null && hasStrippablePayload -> {
                val strippedRequest = stripEntriesFor413Retry(request)
                serverApi
                    .syncPeer(
                        serverUrl = currentSettings.serverUrl,
                        token = currentSettings.bearerToken,
                        request = strippedRequest,
                    )
                    ?.let {
                        SyncRoundCallResult(
                            response = it,
                            retriedRequestAfter413 = strippedRequest,
                            serverMaxPayloadBytes = payloadProblem.maxBytes,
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
}

private data class InitialRoundAttempt(
    val settings: Settings,
    val round: SinglePeerSyncResult,
    val didReset: Boolean,
)

private data class ContinuationOutcome(
    val settings: Settings,
    val resetTriggered: Boolean = false,
    val resetReason: String? = null,
    val caughtUp: Boolean = false,
    val incompleteReason: String? = null,
    val collectionMembershipsDigest: String? = null,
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
)

private class ContinuationLoopState(
    var settings: Settings,
    var pageSeq: Long,
    var hasMore: Boolean,
    var aborted: Boolean,
    var lastDigest: String?,
    var resetTriggered: Boolean = false,
    var resetReason: String? = null,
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
): CooperativePollOutcome =
    pollCooperativeEntities(
        dao = dao,
        localPeerId = localPeerId,
        activePeers = activePeers,
        writeLock = writeLock,
        nowInstant = nowInstant,
        clock = clock,
        loadCandidates = { dao.getAllFeeds() },
        entityId = { it.id },
        isDueForPeer = { feed, peers, sliceNow ->
            shouldPeerPollFeed(localPeerId, peers, feed, sliceNow)
        },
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

internal suspend fun pollCooperativeBoardsOnDevice(
    dao: RocheDao,
    publicWebFetcher: PublicWebFetcher,
    localPeerId: String,
    activePeers: List<PeerNodeDto>,
    writeLock: DbWriteLock,
    adapterRegistry: BoardAdapterRegistry = BoardAdapterRegistry.default(publicWebFetcher),
    nowInstant: Instant? = null,
    clock: () -> Instant = { Instant.now().truncatedTo(ChronoUnit.SECONDS) },
): CooperativePollOutcome =
    pollCooperativeEntities(
        dao = dao,
        localPeerId = localPeerId,
        activePeers = activePeers,
        writeLock = writeLock,
        nowInstant = nowInstant,
        clock = clock,
        loadCandidates = { dao.getActiveBoards() },
        entityId = { it.id },
        isDueForPeer = { board, peers, sliceNow ->
            shouldPeerPollBoard(localPeerId, peers, board, sliceNow.epochSecond)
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

private suspend fun <T> pollCooperativeEntities(
    dao: RocheDao,
    localPeerId: String,
    activePeers: List<PeerNodeDto>,
    writeLock: DbWriteLock,
    nowInstant: Instant?,
    clock: () -> Instant,
    loadCandidates: suspend () -> List<T>,
    entityId: (T) -> String,
    isDueForPeer: (T, List<PeerNodeDto>, Instant) -> Boolean,
    pollOne: suspend (T, () -> Instant) -> Result<Int>,
): CooperativePollOutcome {
    val effectiveClock: () -> Instant = nowInstant?.let { fixed -> { fixed } } ?: clock
    val attemptedIds = mutableSetOf<String>()
    var currentPeers = activePeers
    var polledCount = 0
    var ewmaWeight = loadInitialThroughputWeight(dao, localPeerId, activePeers)
    var measuredWeight: Double? = null

    var keepPolling = true
    while (keepPolling) {
        val sliceNow = effectiveClock()
        val slice =
            loadCandidates()
                .filter {
                    entityId(it) !in attemptedIds && isDueForPeer(it, currentPeers, sliceNow)
                }
                .take(COOPERATIVE_POLL_SLICE_SIZE)
        if (slice.isEmpty()) {
            keepPolling = false
        } else {
            slice.forEach { attemptedIds.add(entityId(it)) }
            val succeededSamples = pollCooperativeEntitySlice(slice, effectiveClock, pollOne)
            if (succeededSamples.isNotEmpty()) {
                polledCount += succeededSamples.size
                ewmaWeight = foldThroughputSamplesIntoEwma(ewmaWeight, succeededSamples)
                measuredWeight = ewmaWeight
                currentPeers = currentPeers.map { peer ->
                    if (peer.peerId == localPeerId) peer.copy(weight = ewmaWeight) else peer
                }
            }
        }
    }
    if (measuredWeight != null) {
        writeLock.withLock {
            dao.upsertLocalSyncFlag(
                LocalSyncFlagEntity(
                    flagKey = FLAG_LOCAL_THROUGHPUT_WEIGHT,
                    flagValue = measuredWeight.toString(),
                )
            )
        }
    }
    return CooperativePollOutcome(
        polledFeedsCount = polledCount,
        attemptedFeedsCount = attemptedIds.size,
        measuredWeight = measuredWeight,
    )
}

private suspend fun <T> pollCooperativeEntitySlice(
    slice: List<T>,
    clock: () -> Instant,
    pollOne: suspend (T, () -> Instant) -> Result<Int>,
): List<FeedPollSample> = coroutineScope {
    slice
        .map { entity ->
            async {
                val startedNanos = System.nanoTime()
                val outcome = pollOne(entity, clock)
                val elapsedSeconds =
                    (System.nanoTime() - startedNanos).toDouble() / NANOS_PER_SECOND
                outcome.getOrNull()?.let { itemsProcessed ->
                    FeedPollSample(
                        itemsProcessed = itemsProcessed,
                        elapsedSeconds = elapsedSeconds,
                    )
                }
            }
        }
        .awaitAll()
        .filterNotNull()
}

internal data class PostDrainReconcileOutcome(
    val settings: Settings,
    val latestPeers: List<PeerNodeDto>? = null,
    val incompleteReason: String? = null,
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
    runPull: suspend (Settings, Long, MutableMap<String, String>) -> SyncCycleOutcome?,
): PostDrainReconcileOutcome {
    var latestSettings = settings
    var latestPeers: List<PeerNodeDto>? = null
    var incompleteReason: String? = null
    val pullHook: suspend (Long) -> PullResyncResult = { sinceSeq ->
        val remap = HashMap<String, String>()
        val res = runPull(latestSettings, sinceSeq, remap)
        if (res != null) {
            latestSettings = res.settings
            latestPeers = res.latestPeers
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
            ),
        serverDigest = serverDigest,
    )
    return PostDrainReconcileOutcome(
        settings = latestSettings,
        latestPeers = latestPeers,
        incompleteReason = incompleteReason,
    )
}
