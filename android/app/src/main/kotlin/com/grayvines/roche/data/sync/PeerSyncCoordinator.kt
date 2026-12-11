package com.grayvines.roche.data.sync

import com.grayvines.roche.core.FLAG_LOCAL_HLC
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.boards.BoardAdapterRegistry
import com.grayvines.roche.data.boards.LocalBoardPoller
import com.grayvines.roche.data.boards.pruneExpiredBoardStatesInDao
import com.grayvines.roche.data.catalog.CatalogStore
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
import com.grayvines.roche.data.remote.ResponseTooLargeException
import com.grayvines.roche.data.remote.RocheProblemTypes
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.settings.Settings
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

internal const val MAX_DELTA_CONTINUATION_PAGES = 250
internal const val FLAG_LOCAL_THROUGHPUT_WEIGHT = "local_throughput_weight"
internal const val MIN_SERVER_PAYLOAD_BYTES = 1_024
private const val MAX_OVERFLOW_PUSH_ROUNDS = 50
private const val HTTP_PAYLOAD_TOO_LARGE = 413
private const val COOPERATIVE_POLL_SLICE_SIZE = 4
private const val NANOS_PER_SECOND = 1_000_000_000.0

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
    val droppedEntryIdsOn413: Set<String> = emptySet(),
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
)

@Suppress("LongParameterList")
internal class PeerSyncCoordinator(
    private val dao: RocheDao,
    private val serverApi: RocheServerApi,
    private val writeLock: DbWriteLock,
    private val publicWebFetcher: PublicWebFetcher = PublicWebFetcher(),
    private val networkTier: NetworkTier = NetworkTier.WIFI,
    private val catalogStore: CatalogStore? = null,
    private val onPeersUpdated: (List<PeerNodeDto>) -> Unit = {},
    private val onSyncCursorUpdated: suspend (String) -> Unit = {},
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

    private data class SyncRoundCallResult(
        val response: PeerSyncResponseDto,
        val retriedRequestAfter413: PeerSyncRequestDto? = null,
        val serverMaxPayloadBytes: Long? = null,
    )

    private suspend fun syncAndPollInternal(
        currentSettings: Settings,
        initialWeightOverride: Double?,
        sinceSeqOverride: Long?,
    ): Int? {
        catalogStore?.ensureSystemSeeded()
        val initialCycle =
            runFullSyncCycle(
                currentSettings = currentSettings,
                weightOverride = initialWeightOverride,
                sinceSeqOverride = sinceSeqOverride,
            ) ?: return null

        writeLock.withWriteTx(dao) { pruneExpiredBoardStatesInDao(dao) }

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
        runFullSyncCycle(
            currentSettings = currentSettings,
            weightOverride = measuredWeight,
            allowReconcile = false,
        )
    }

    private data class ContinuationOutcome(
        val settings: Settings,
        val resetTriggered: Boolean = false,
        val caughtUp: Boolean = false,
        val collectionMembershipsDigest: String? = null,
    )

    @Suppress("LongParameterList")
    private suspend fun runFullSyncCycle(
        currentSettings: Settings,
        weightOverride: Double?,
        sinceSeqOverride: Long? = null,
        allowMidCycleReset: Boolean = true,
        isResetRetry: Boolean = false,
        allowReconcile: Boolean = true,
        idRemapSink: MutableMap<String, String>? = null,
    ): SyncCycleOutcome? {
        var workingSettings = currentSettings
        val startingSinceSeq =
            sinceSeqOverride ?: parseSyncSeqCursor(workingSettings.lastPeerSyncCursor)
        var didReset = false
        var initialRound =
            executeSinglePeerSyncRound(
                workingSettings,
                weightOverride,
                sinceSeqOverride,
                isResetRetry = isResetRetry,
                idRemapSink = idRemapSink,
            ) ?: return null

        if (initialRound.response.resetRequired) {
            didReset = true
            onSyncCursorUpdated("0")
            workingSettings = workingSettings.copy(lastPeerSyncCursor = "0")
            initialRound =
                executeSinglePeerSyncRound(
                    workingSettings,
                    weightOverride,
                    sinceSeqOverride = 0L,
                    isResetRetry = true,
                    idRemapSink = idRemapSink,
                ) ?: return null
        }

        val initialPeers = initialRound.response.activePeers
        onPeersUpdated(initialPeers)
        return if (initialRound.response.resetRequired) {
            SyncCycleOutcome(
                settings = workingSettings,
                latestPeers = initialPeers,
                caughtUp = false,
            )
        } else {
            finishSyncCycle(
                workingSettings = workingSettings,
                initialRound = initialRound,
                initialPeers = initialPeers,
                weightOverride = weightOverride,
                allowMidCycleReset = allowMidCycleReset && !didReset,
                allowReconcile = allowReconcile && !didReset && startingSinceSeq > 0L,
                idRemapSink = idRemapSink,
            )
        }
    }

    @Suppress("LongParameterList")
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
                runFullSyncCycle(
                    cont.settings,
                    weightOverride,
                    sinceSeqOverride = 0L,
                    allowMidCycleReset = false,
                    isResetRetry = true,
                    allowReconcile = false,
                    idRemapSink = idRemapSink,
                )
            }
            cont.resetTriggered -> {
                SyncCycleOutcome(cont.settings, latestPeers, caughtUp = false)
            }
            else -> {
                val drain =
                    drainOverflowEntryPushes(cont, initialRound, weightOverride, updatePeers)
                val serverDigest = drain.collectionMembershipsDigest
                val (finalSettings, refreshedPeers) =
                    if (allowReconcile && drain.caughtUp && !serverDigest.isNullOrBlank()) {
                        runPostDrainReconcile(
                            dao,
                            writeLock,
                            serverApi,
                            drain.settings,
                            serverDigest,
                        ) { curSettings, sinceSeq, remap ->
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
                        drain.settings to null
                    }
                SyncCycleOutcome(finalSettings, refreshedPeers ?: latestPeers, drain.caughtUp)
            }
        }
    }

    private suspend fun applyCursorAndContinuePages(
        baseSettings: Settings,
        round: SinglePeerSyncResult,
        weightOverride: Double?,
        onPagePeers: (List<PeerNodeDto>) -> Unit = onPeersUpdated,
        idRemapSink: MutableMap<String, String>? = null,
    ): ContinuationOutcome {
        val firstResp = round.response
        var updatedSettings = advancePersistedSyncSeq(baseSettings, firstResp.syncSeq)
        var pageSeq = firstResp.syncSeq
        var hasMore = firstResp.hasMore && pageSeq > 0L
        var resetTriggered = false
        var aborted = firstResp.hasMore && pageSeq <= 0L
        var lastDigest = firstResp.collectionMembershipsDigest
        var page = 0
        while (hasMore && page < MAX_DELTA_CONTINUATION_PAGES) {
            val pageResp =
                fetchContinuationPage(
                    currentSettings = updatedSettings,
                    sinceSeq = pageSeq,
                    weightOverride = weightOverride,
                    idRemapSink = idRemapSink,
                )
            when {
                pageResp?.resetRequired == true -> {
                    onSyncCursorUpdated("0")
                    updatedSettings = updatedSettings.copy(lastPeerSyncCursor = "0")
                    resetTriggered = true
                    hasMore = false
                    lastDigest = null
                }
                pageResp != null && pageResp.syncSeq > pageSeq -> {
                    onPagePeers(pageResp.activePeers)
                    updatedSettings = advancePersistedSyncSeq(updatedSettings, pageResp.syncSeq)
                    pageSeq = pageResp.syncSeq
                    hasMore = pageResp.hasMore
                    lastDigest = pageResp.collectionMembershipsDigest
                }
                else -> {
                    aborted = true
                    hasMore = false
                    lastDigest = null
                }
            }
            page++
        }
        val caughtUp = !hasMore && !resetTriggered && !aborted
        return ContinuationOutcome(
            settings = updatedSettings,
            resetTriggered = resetTriggered,
            caughtUp = caughtUp,
            collectionMembershipsDigest = if (caughtUp) lastDigest else null,
        )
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

    @Suppress("LongParameterList")
    private class OverflowDrainState(
        var settings: Settings,
        val alreadySentIds: MutableSet<String>,
        val quarantinedIds: MutableSet<String>,
        var remainingIds: Set<String>,
        var maxPayloadBytes: Int,
        var maxEntries: Int,
        var serverMaxPayloadBytes: Int?,
        var caughtUp: Boolean,
        var collectionMembershipsDigest: String?,
    ) {
        fun updateAfterRound(
            nextRound: SinglePeerSyncResult,
            prevCount: Int,
            prevMaxPayloadBytes: Int,
            prevMaxEntries: Int,
        ): Boolean {
            updateServerPayloadCap(nextRound.serverMaxPayloadBytes)
            val dropped = nextRound.droppedEntryIdsOn413
            return when {
                dropped.size == 1 -> {
                    quarantinedIds.addAll(dropped)
                    maxPayloadBytes = serverMaxPayloadBytes ?: MAX_PEER_SYNC_PAYLOAD_BYTES
                    maxEntries = MAX_PEER_SYNC_ENTRIES
                    remainingIds = nextRound.byteOverflowEntryIds - alreadySentIds - quarantinedIds
                    remainingIds.isNotEmpty()
                }
                dropped.size > 1 -> {
                    maxPayloadBytes =
                        compute413RetryPayloadBudget(
                            currentBudget = maxPayloadBytes,
                            serverMaxBytes = nextRound.serverMaxPayloadBytes,
                        )
                    maxEntries = minOf(maxEntries, dropped.size / 2).coerceAtLeast(1)
                    remainingIds = nextRound.byteOverflowEntryIds - alreadySentIds - quarantinedIds
                    remainingIds.isNotEmpty() && (prevMaxPayloadBytes > 1 || prevMaxEntries > 1)
                }
                else -> {
                    remainingIds = nextRound.byteOverflowEntryIds - alreadySentIds - quarantinedIds
                    remainingIds.isNotEmpty() &&
                        (nextRound.sentEntryIds.isNotEmpty() || remainingIds.size < prevCount)
                }
            }
        }

        private fun updateServerPayloadCap(reportedMaxBytes: Long?) {
            val normalized = clampServerMaxPayloadBytes(reportedMaxBytes) ?: return
            serverMaxPayloadBytes =
                serverMaxPayloadBytes?.let { existing -> minOf(existing, normalized) } ?: normalized
        }

        companion object {
            fun create(
                initialOutcome: ContinuationOutcome,
                initialRound: SinglePeerSyncResult,
            ): OverflowDrainState {
                val alreadySentIds = initialRound.sentEntryIds.toMutableSet()
                val quarantinedIds = LinkedHashSet<String>()
                val initialServerCap =
                    clampServerMaxPayloadBytes(initialRound.serverMaxPayloadBytes)
                var maxPayloadBytes = initialServerCap ?: MAX_PEER_SYNC_PAYLOAD_BYTES
                var maxEntries = MAX_PEER_SYNC_ENTRIES
                val initialDropped = initialRound.droppedEntryIdsOn413
                when {
                    initialDropped.size == 1 -> {
                        quarantinedIds.addAll(initialDropped)
                    }
                    initialDropped.size > 1 -> {
                        maxPayloadBytes =
                            compute413RetryPayloadBudget(
                                currentBudget = MAX_PEER_SYNC_PAYLOAD_BYTES,
                                serverMaxBytes = initialRound.serverMaxPayloadBytes,
                            )
                        maxEntries = (initialDropped.size / 2).coerceAtLeast(1)
                    }
                }
                val remainingIds =
                    initialRound.byteOverflowEntryIds - alreadySentIds - quarantinedIds
                return OverflowDrainState(
                    settings = initialOutcome.settings,
                    alreadySentIds = alreadySentIds,
                    quarantinedIds = quarantinedIds,
                    remainingIds = remainingIds,
                    maxPayloadBytes = maxPayloadBytes,
                    maxEntries = maxEntries,
                    serverMaxPayloadBytes = initialServerCap,
                    caughtUp = initialOutcome.caughtUp,
                    collectionMembershipsDigest = initialOutcome.collectionMembershipsDigest,
                )
            }
        }
    }

    private suspend fun drainOverflowEntryPushes(
        initialOutcome: ContinuationOutcome,
        initialRound: SinglePeerSyncResult,
        weightOverride: Double?,
        onPagePeers: (List<PeerNodeDto>) -> Unit,
    ): ContinuationOutcome {
        val state = OverflowDrainState.create(initialOutcome, initialRound)
        var roundIdx = 0
        var keepDraining = state.remainingIds.isNotEmpty()
        while (keepDraining && roundIdx < MAX_OVERFLOW_PUSH_ROUNDS) {
            keepDraining = executeOverflowDrainStep(state, weightOverride, onPagePeers)
            roundIdx++
        }
        val fullyDrained = state.caughtUp && state.remainingIds.isEmpty()
        return ContinuationOutcome(
            settings = state.settings,
            caughtUp = fullyDrained,
            collectionMembershipsDigest =
                if (fullyDrained) state.collectionMembershipsDigest else null,
        )
    }

    private suspend fun executeOverflowDrainStep(
        state: OverflowDrainState,
        weightOverride: Double?,
        onPagePeers: (List<PeerNodeDto>) -> Unit,
    ): Boolean {
        val prevCount = state.remainingIds.size
        val prevMaxPayloadBytes = state.maxPayloadBytes
        val prevMaxEntries = state.maxEntries
        val nextRound =
            executeSinglePeerSyncRound(
                currentSettings = state.settings,
                weightOverride = weightOverride,
                forcedEntryIds = state.remainingIds,
                excludeEntryIds = state.alreadySentIds,
                quarantinedEntryIds = state.quarantinedIds,
                maxPayloadBytes = state.maxPayloadBytes,
                maxEntries = state.maxEntries,
            )
        if (nextRound == null) {
            state.caughtUp = false
            state.collectionMembershipsDigest = null
            return false
        }
        if (nextRound.response.resetRequired) {
            onSyncCursorUpdated("0")
            state.settings = state.settings.copy(lastPeerSyncCursor = "0")
            state.caughtUp = false
            state.collectionMembershipsDigest = null
            onPagePeers(nextRound.response.activePeers)
            return false
        }
        state.alreadySentIds.addAll(nextRound.sentEntryIds)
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
        state.collectionMembershipsDigest = contOutcome.collectionMembershipsDigest
        if (contOutcome.resetTriggered) return false
        return state.updateAfterRound(nextRound, prevCount, prevMaxPayloadBytes, prevMaxEntries)
    }

    @Suppress("LongParameterList")
    private suspend fun executeSinglePeerSyncRound(
        currentSettings: Settings,
        weightOverride: Double? = null,
        sinceSeqOverride: Long? = null,
        isResetRetry: Boolean = false,
        forcedEntryIds: Set<String> = emptySet(),
        excludeEntryIds: Set<String> = emptySet(),
        quarantinedEntryIds: Set<String> = emptySet(),
        maxPayloadBytes: Int = MAX_PEER_SYNC_PAYLOAD_BYTES,
        maxEntries: Int = MAX_PEER_SYNC_ENTRIES,
        idRemapSink: MutableMap<String, String>? = null,
    ): SinglePeerSyncResult? {
        val effectiveSinceSeq =
            sinceSeqOverride ?: parseSyncSeqCursor(currentSettings.lastPeerSyncCursor)
        val tracked =
            buildTrackedPeerSyncRequest(
                dao = dao,
                config =
                    PeerSyncRequestConfig(
                        peerId = currentSettings.peerId,
                        deviceName = currentSettings.deviceName,
                        networkTier = networkTier,
                        sinceSeq = effectiveSinceSeq,
                        isResetRetry = isResetRetry,
                        weightOverride = weightOverride,
                        forcedEntryIds = forcedEntryIds,
                        excludeEntryIds = excludeEntryIds,
                        quarantinedEntryIds = quarantinedEntryIds,
                        maxPayloadBytes = maxPayloadBytes,
                        maxEntries = maxEntries,
                    ),
            )
        val roundCall = callSyncPeerRound(currentSettings, tracked.request) ?: return null
        val response = roundCall.response
        val retriedRequestAfter413 = roundCall.retriedRequestAfter413
        if (response.resetRequired) {
            return SinglePeerSyncResult(response = response)
        }
        val droppedEntryIdsOn413 =
            if (retriedRequestAfter413 != null) tracked.sentEntryIds else emptySet()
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
        idRemapSink?.putAll(roundRemap)
        return SinglePeerSyncResult(
            response = response,
            sentEntryIds = effectiveTracked.sentEntryIds,
            byteOverflowEntryIds = effectiveTracked.byteOverflowEntryIds,
            droppedEntryIdsOn413 = droppedEntryIdsOn413,
            serverMaxPayloadBytes = roundCall.serverMaxPayloadBytes,
        )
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

internal fun buildRetriedTrackedRequest(
    tracked: TrackedOutgoingSyncBatch,
    retriedRequestAfter413: PeerSyncRequestDto,
): TrackedOutgoingSyncBatch {
    val droppedEntryIds = tracked.sentEntryIds
    val keptGenIds =
        retriedRequestAfter413.collectionGenerators.mapTo(HashSet()) { it.collectionId }
    val keptLogIds = retriedRequestAfter413.consumptionLog.mapTo(HashSet()) { it.id }
    val keptCompIds = retriedRequestAfter413.comparisons.mapTo(HashSet()) { it.id }
    return tracked.copy(
        request = retriedRequestAfter413,
        sentEntryHlcById = emptyMap(),
        sentStateHlcById = emptyMap(),
        sentFeedSourceHlcById = emptyMap(),
        sentMembershipHlcByKey =
            tracked.sentMembershipHlcByKey.filterKeys { (colId, entryId) ->
                colId !in droppedEntryIds && entryId !in droppedEntryIds
            },
        sentGeneratorHlcById = tracked.sentGeneratorHlcById.filterKeys { it in keptGenIds },
        sentLogHlcById = tracked.sentLogHlcById.filterKeys { it in keptLogIds },
        sentComparisonHlcById = tracked.sentComparisonHlcById.filterKeys { it in keptCompIds },
        sentBoardSnapshotHlcById = emptyMap(),
        byteOverflowEntryIds = droppedEntryIds + tracked.byteOverflowEntryIds,
    )
}

internal fun stripEntriesFor413Retry(request: PeerSyncRequestDto): PeerSyncRequestDto {
    val droppedEntryIds = request.entries.mapTo(HashSet()) { it.id }
    return request.copy(
        entries = emptyList(),
        collectionEntries =
            request.collectionEntries.filter {
                it.collectionId !in droppedEntryIds && it.entryId !in droppedEntryIds
            },
        collectionGenerators =
            request.collectionGenerators.filter {
                it.collectionId !in droppedEntryIds && it.currentEntryId !in droppedEntryIds
            },
        consumptionLog = request.consumptionLog.filter { it.entryId !in droppedEntryIds },
        comparisons =
            request.comparisons.filter { comp ->
                comp.scopeCollectionId !in droppedEntryIds &&
                    comp.ordering.flatten().none { it in droppedEntryIds }
            },
        boards = request.boards.map { it.copy(snapshotItems = null) },
    )
}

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

@Suppress("LongParameterList")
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

@Suppress("LongParameterList")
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

@Suppress("LongParameterList")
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

internal fun isPayloadTooLargeProblem(error: ProblemDetailsException): Boolean =
    error.problemType == RocheProblemTypes.PAYLOAD_TOO_LARGE ||
        error.statusCode == HTTP_PAYLOAD_TOO_LARGE

internal fun clampServerMaxPayloadBytes(serverMaxBytes: Long?): Int? =
    serverMaxBytes
        ?.takeIf { it > 0L }
        ?.coerceIn(MIN_SERVER_PAYLOAD_BYTES.toLong(), MAX_PEER_SYNC_PAYLOAD_BYTES.toLong())
        ?.toInt()

internal fun compute413RetryPayloadBudget(currentBudget: Int, serverMaxBytes: Long?): Int {
    val halved = (currentBudget / 2).coerceAtLeast(1)
    return clampServerMaxPayloadBytes(serverMaxBytes)?.let { cap ->
        minOf(halved, cap).coerceAtLeast(1)
    } ?: halved
}

internal fun isOversizedResponseError(error: Throwable): Boolean =
    error is ResponseTooLargeException

@Suppress("LongParameterList")
internal suspend fun runPostDrainReconcile(
    dao: RocheDao,
    writeLock: DbWriteLock,
    serverApi: RocheServerApi,
    settings: Settings,
    serverDigest: String,
    runPull: suspend (Settings, Long, MutableMap<String, String>) -> SyncCycleOutcome?,
): Pair<Settings, List<PeerNodeDto>?> {
    var latestSettings = settings
    var latestPeers: List<PeerNodeDto>? = null
    val pullHook: suspend (Long) -> PullResyncResult = { sinceSeq ->
        val remap = HashMap<String, String>()
        val res = runPull(latestSettings, sinceSeq, remap)
        if (res != null) {
            latestSettings = res.settings
            latestPeers = res.latestPeers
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
    return latestSettings to latestPeers
}
