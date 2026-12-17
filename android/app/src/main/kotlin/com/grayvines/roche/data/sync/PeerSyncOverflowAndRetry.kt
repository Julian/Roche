package com.grayvines.roche.data.sync

import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.LocalSyncFlagEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.ProblemDetailsException
import com.grayvines.roche.data.remote.ResponseTooLargeException
import com.grayvines.roche.data.remote.RocheProblemTypes
import com.grayvines.roche.data.remote.SYNC_RESET_REASON_RESTORE_ROLLBACK
import com.grayvines.roche.data.settings.Settings
import uniffi.roche_core_ffi.syncProtocolLimits

internal const val FLAG_PENDING_RESET_MODE = "pending_reset_mode"
internal const val RESET_MODE_PULL_ONLY = "pull_only"
internal const val RESET_MODE_BIDIRECTIONAL = "bidirectional"
internal const val MIN_SERVER_PAYLOAD_BYTES = 1_024
private const val HTTP_PAYLOAD_TOO_LARGE = 413

internal fun resolveResetModeForReason(resetReason: String?): String =
    if (resetReason?.trim() == SYNC_RESET_REASON_RESTORE_ROLLBACK) {
        RESET_MODE_BIDIRECTIONAL
    } else {
        RESET_MODE_PULL_ONLY
    }

internal fun isPullOnlyResetMode(resetMode: String): Boolean = resetMode != RESET_MODE_BIDIRECTIONAL

internal suspend fun persistPendingResetMode(
    dao: RocheDao,
    writeLock: DbWriteLock,
    resetReason: String?,
): String {
    val mode = resolveResetModeForReason(resetReason)
    writeLock.withWriteTx(dao) {
        dao.upsertLocalSyncFlag(LocalSyncFlagEntity(FLAG_PENDING_RESET_MODE, mode))
    }
    return mode
}

internal suspend fun clearPendingResetModeIfSet(dao: RocheDao, writeLock: DbWriteLock) {
    if (dao.getLocalSyncFlag(FLAG_PENDING_RESET_MODE) != null) {
        writeLock.withWriteTx(dao) { dao.deleteLocalSyncFlag(FLAG_PENDING_RESET_MODE) }
    }
}

internal suspend fun resolveEffectiveIsResetRetry(
    dao: RocheDao,
    startingSinceSeq: Long,
    explicitIsResetRetry: Boolean,
): Boolean {
    if (explicitIsResetRetry) return true
    val persistedMode =
        if (startingSinceSeq <= 0L) dao.getLocalSyncFlag(FLAG_PENDING_RESET_MODE) else null
    return persistedMode == RESET_MODE_PULL_ONLY
}

internal data class SyncRoundCallResult(
    val response: PeerSyncResponseDto,
    val retriedRequestAfter413: PeerSyncRequestDto? = null,
    val serverMaxPayloadBytes: Long? = null,
)

internal fun buildSinglePeerSyncResult(
    originalTracked: TrackedOutgoingSyncBatch,
    effectiveTracked: TrackedOutgoingSyncBatch,
    roundCall: SyncRoundCallResult,
): SinglePeerSyncResult {
    val did413Retry = roundCall.retriedRequestAfter413 != null
    val droppedEntryIds = if (did413Retry) originalTracked.sentEntryIds else emptySet()
    val droppedBoardSnapshotIds =
        if (did413Retry) originalTracked.sentBoardSnapshotIds else emptySet()
    val droppedSnapshotMaxItems =
        if (did413Retry) {
            originalTracked.request.boards.maxOfOrNull { it.snapshotItems?.size ?: 0 } ?: 0
        } else {
            0
        }
    val req = effectiveTracked.request
    val sentAnyPayload =
        listOf(
                req.entries,
                req.collectionEntries,
                req.collectionGenerators,
                req.consumptionLog,
                req.comparisons,
                req.tombstones,
                req.boards,
                req.boardItemStates,
            )
            .any { it.isNotEmpty() } || effectiveTracked.sentBoardSnapshotIds.isNotEmpty()
    return SinglePeerSyncResult(
        response = roundCall.response,
        sentEntryIds = effectiveTracked.sentEntryIds,
        byteOverflowEntryIds = effectiveTracked.byteOverflowEntryIds,
        countOverflowEntryIds = effectiveTracked.countOverflowEntryIds,
        droppedEntryIdsOn413 = droppedEntryIds,
        sentBoardSnapshotIds = effectiveTracked.sentBoardSnapshotIds,
        deferredBoardSnapshotIds = effectiveTracked.deferredOverflow.boardSnapshotIds,
        droppedBoardSnapshotIdsOn413 = droppedBoardSnapshotIds,
        droppedBoardSnapshotMaxItemCount = droppedSnapshotMaxItems,
        skippedLocalOnlyEntryIds = effectiveTracked.skippedLocalOnly.entryHlcById.keys,
        clearedAnyLocalOnlyDirty = effectiveTracked.skippedLocalOnly.hasAny,
        hasMoreDeferredOverflow = effectiveTracked.deferredOverflow.hasNonBoardSnapshotOverflow,
        sentAnyPayload = sentAnyPayload,
        serverMaxPayloadBytes = roundCall.serverMaxPayloadBytes,
    )
}

internal fun isCaughtUpTerminalContinuationPage(
    pageResp: PeerSyncResponseDto,
    pageSeq: Long,
): Boolean = pageResp.syncSeq == pageSeq && !pageResp.hasMore && pageResp.hasNoDeltaRecords()

private fun PeerSyncResponseDto.hasNoDeltaRecords(): Boolean =
    listOf(
            entries,
            collectionEntries,
            collectionGenerators,
            consumptionLog,
            comparisons,
            tombstones,
            boards,
            boardItemStates,
        )
        .all { it.isEmpty() }

internal data class DrainStepProgress(
    val entryCount: Int,
    val snapshotCount: Int,
    val maxPayloadBytes: Int,
    val maxEntries: Int,
    val maxBoardSnapshotItems: Int,
)

internal class DrainBudgets(
    var maxPayloadBytes: Int,
    var maxEntries: Int,
    var maxBoardSnapshotItems: Int,
    val defaultMaxBoardSnapshotItems: Int,
    var serverMaxPayloadBytes: Int?,
)

internal class DrainWorkQueues(
    val alreadySentIds: MutableSet<String>,
    val quarantinedIds: MutableSet<String>,
    var remainingIds: Set<String>,
    val quarantinedBoardSnapshotIds: MutableSet<String>,
    var remainingBoardSnapshotIds: Set<String>,
    var hasMoreDeferredOverflow: Boolean,
)

internal class OverflowDrainState(
    var settings: Settings,
    val queues: DrainWorkQueues,
    val budgets: DrainBudgets,
    var caughtUp: Boolean,
    var collectionMembershipsDigest: String?,
    var incompleteReason: String? = null,
) {
    fun hasRemainingWork(): Boolean =
        queues.remainingIds.isNotEmpty() ||
            queues.remainingBoardSnapshotIds.isNotEmpty() ||
            queues.hasMoreDeferredOverflow

    fun snapshotProgress(): DrainStepProgress =
        DrainStepProgress(
            entryCount = queues.remainingIds.size,
            snapshotCount = queues.remainingBoardSnapshotIds.size,
            maxPayloadBytes = budgets.maxPayloadBytes,
            maxEntries = budgets.maxEntries,
            maxBoardSnapshotItems = budgets.maxBoardSnapshotItems,
        )

    fun nextForcedEntryBatch(): Set<String> =
        if (queues.remainingIds.size <= MAX_PEER_SYNC_ENTRIES) {
            queues.remainingIds
        } else {
            queues.remainingIds.take(MAX_PEER_SYNC_ENTRIES).toCollection(LinkedHashSet())
        }

    fun updateAfterRound(
        nextRound: SinglePeerSyncResult,
        attemptedForcedIds: Set<String>,
        prev: DrainStepProgress,
    ): Boolean {
        updateServerPayloadCap(nextRound.serverMaxPayloadBytes)
        val quarantineGrew = apply413Adjustments(nextRound)
        val unattemptedIds = queues.remainingIds - attemptedForcedIds
        val nextEntryPool =
            unattemptedIds + nextRound.byteOverflowEntryIds + nextRound.countOverflowEntryIds
        queues.remainingIds =
            nextEntryPool -
                queues.alreadySentIds -
                queues.quarantinedIds -
                nextRound.skippedLocalOnlyEntryIds
        queues.remainingBoardSnapshotIds =
            nextRound.deferredBoardSnapshotIds -
                nextRound.sentBoardSnapshotIds -
                queues.quarantinedBoardSnapshotIds
        queues.hasMoreDeferredOverflow = nextRound.hasMoreDeferredOverflow
        if (
            nextRound.droppedBoardSnapshotIdsOn413.isEmpty() &&
                queues.remainingBoardSnapshotIds.isEmpty()
        ) {
            budgets.maxBoardSnapshotItems = budgets.defaultMaxBoardSnapshotItems
        }
        return hasRemainingWork() && hasDrainProgress(nextRound, prev, quarantineGrew)
    }

    private fun apply413Adjustments(nextRound: SinglePeerSyncResult): Boolean {
        val dropped = nextRound.droppedEntryIdsOn413
        val droppedSnapshots = nextRound.droppedBoardSnapshotIdsOn413
        val halvedBudget =
            compute413RetryPayloadBudget(budgets.maxPayloadBytes, nextRound.serverMaxPayloadBytes)
        return when {
            dropped.size == 1 && droppedSnapshots.isEmpty() -> {
                queues.quarantinedIds.addAll(dropped)
                budgets.maxPayloadBytes =
                    budgets.serverMaxPayloadBytes ?: MAX_PEER_SYNC_PAYLOAD_BYTES
                budgets.maxEntries = MAX_PEER_SYNC_ENTRIES
                true
            }
            dropped.size == 1 || dropped.isEmpty() && droppedSnapshots.size > 1 -> {
                budgets.maxPayloadBytes = halvedBudget
                false
            }
            dropped.size > 1 -> {
                budgets.maxPayloadBytes = halvedBudget
                budgets.maxEntries = minOf(budgets.maxEntries, dropped.size / 2).coerceAtLeast(1)
                false
            }
            dropped.isEmpty() && droppedSnapshots.size == 1 -> {
                adjustForSingleBoardSnapshot413(nextRound, droppedSnapshots)
            }
            else -> {
                false
            }
        }
    }

    private fun adjustForSingleBoardSnapshot413(
        nextRound: SinglePeerSyncResult,
        droppedSnapshots: Set<String>,
    ): Boolean {
        val observedCount =
            nextRound.droppedBoardSnapshotMaxItemCount.takeIf { it > 0 }
                ?: budgets.maxBoardSnapshotItems
        val effectiveCount = minOf(budgets.maxBoardSnapshotItems, observedCount)
        return if (effectiveCount <= 1) {
            queues.quarantinedBoardSnapshotIds.addAll(droppedSnapshots)
            budgets.maxPayloadBytes = budgets.serverMaxPayloadBytes ?: MAX_PEER_SYNC_PAYLOAD_BYTES
            budgets.maxBoardSnapshotItems = budgets.defaultMaxBoardSnapshotItems
            true
        } else {
            budgets.maxPayloadBytes =
                compute413RetryPayloadBudget(
                    budgets.maxPayloadBytes,
                    nextRound.serverMaxPayloadBytes,
                )
            budgets.maxBoardSnapshotItems = (effectiveCount / 2).coerceAtLeast(1)
            false
        }
    }

    private fun hasDrainProgress(
        nextRound: SinglePeerSyncResult,
        prev: DrainStepProgress,
        quarantineGrew: Boolean,
    ): Boolean {
        val budgetShrank =
            budgets.maxPayloadBytes < prev.maxPayloadBytes ||
                budgets.maxEntries < prev.maxEntries ||
                budgets.maxBoardSnapshotItems < prev.maxBoardSnapshotItems
        val workReduced =
            queues.remainingIds.size < prev.entryCount ||
                queues.remainingBoardSnapshotIds.size < prev.snapshotCount
        val payloadSent =
            nextRound.sentEntryIds.isNotEmpty() ||
                nextRound.sentBoardSnapshotIds.isNotEmpty() ||
                nextRound.sentAnyPayload
        val madeProgress = budgetShrank || quarantineGrew || workReduced
        return madeProgress || payloadSent || nextRound.clearedAnyLocalOnlyDirty
    }

    private fun updateServerPayloadCap(reportedMaxBytes: Long?) {
        val normalized = clampServerMaxPayloadBytes(reportedMaxBytes) ?: return
        budgets.serverMaxPayloadBytes =
            budgets.serverMaxPayloadBytes?.let { existing -> minOf(existing, normalized) }
                ?: normalized
    }

    companion object {
        fun create(
            initialSettings: Settings,
            initialCaughtUp: Boolean,
            initialDigest: String?,
            initialRound: SinglePeerSyncResult,
        ): OverflowDrainState {
            val alreadySentIds = initialRound.sentEntryIds.toMutableSet()
            val quarantinedIds = LinkedHashSet<String>()
            val quarantinedBoardSnapshotIds = LinkedHashSet<String>()
            val initialServerCap = clampServerMaxPayloadBytes(initialRound.serverMaxPayloadBytes)
            val defaultMaxSnapItems =
                syncProtocolLimits().maxBoardSnapshotItems.toInt().coerceAtLeast(1)
            val budgets =
                resolveInitialDrainBudgets(
                    initialRound = initialRound,
                    initialServerCap = initialServerCap,
                    defaultMaxSnapItems = defaultMaxSnapItems,
                    quarantinedIds = quarantinedIds,
                    quarantinedBoardSnapshotIds = quarantinedBoardSnapshotIds,
                )
            val remainingIds =
                initialRound.byteOverflowEntryIds + initialRound.countOverflowEntryIds -
                    alreadySentIds -
                    quarantinedIds -
                    initialRound.skippedLocalOnlyEntryIds
            val remainingBoardSnapshotIds =
                initialRound.deferredBoardSnapshotIds -
                    initialRound.sentBoardSnapshotIds -
                    quarantinedBoardSnapshotIds
            return OverflowDrainState(
                settings = initialSettings,
                queues =
                    DrainWorkQueues(
                        alreadySentIds = alreadySentIds,
                        quarantinedIds = quarantinedIds,
                        remainingIds = remainingIds,
                        quarantinedBoardSnapshotIds = quarantinedBoardSnapshotIds,
                        remainingBoardSnapshotIds = remainingBoardSnapshotIds,
                        hasMoreDeferredOverflow = initialRound.hasMoreDeferredOverflow,
                    ),
                budgets = budgets,
                caughtUp = initialCaughtUp,
                collectionMembershipsDigest = initialDigest,
            )
        }

        private fun resolveInitialDrainBudgets(
            initialRound: SinglePeerSyncResult,
            initialServerCap: Int?,
            defaultMaxSnapItems: Int,
            quarantinedIds: MutableSet<String>,
            quarantinedBoardSnapshotIds: MutableSet<String>,
        ): DrainBudgets {
            var maxPayloadBytes = initialServerCap ?: MAX_PEER_SYNC_PAYLOAD_BYTES
            var maxEntries = MAX_PEER_SYNC_ENTRIES
            var maxBoardSnapshotItems = defaultMaxSnapItems
            val dropped = initialRound.droppedEntryIdsOn413
            val droppedSnaps = initialRound.droppedBoardSnapshotIdsOn413
            val halvedBudget =
                compute413RetryPayloadBudget(
                    currentBudget = MAX_PEER_SYNC_PAYLOAD_BYTES,
                    serverMaxBytes = initialRound.serverMaxPayloadBytes,
                )
            when {
                dropped.size == 1 && droppedSnaps.isEmpty() -> {
                    quarantinedIds.addAll(dropped)
                }
                dropped.size == 1 || dropped.isEmpty() && droppedSnaps.size > 1 -> {
                    maxPayloadBytes = halvedBudget
                }
                dropped.size > 1 -> {
                    maxPayloadBytes = halvedBudget
                    maxEntries = (dropped.size / 2).coerceAtLeast(1)
                }
                dropped.isEmpty() && droppedSnaps.size == 1 -> {
                    val effectiveCount =
                        resolveEffectiveSnapshotCount(initialRound, defaultMaxSnapItems)
                    if (effectiveCount <= 1) {
                        quarantinedBoardSnapshotIds.addAll(droppedSnaps)
                    } else {
                        maxPayloadBytes = halvedBudget
                        maxBoardSnapshotItems = (effectiveCount / 2).coerceAtLeast(1)
                    }
                }
            }
            return DrainBudgets(
                maxPayloadBytes = maxPayloadBytes,
                maxEntries = maxEntries,
                maxBoardSnapshotItems = maxBoardSnapshotItems,
                defaultMaxBoardSnapshotItems = defaultMaxSnapItems,
                serverMaxPayloadBytes = initialServerCap,
            )
        }

        private fun resolveEffectiveSnapshotCount(
            initialRound: SinglePeerSyncResult,
            defaultMaxSnapItems: Int,
        ): Int {
            val observed =
                initialRound.droppedBoardSnapshotMaxItemCount.takeIf { it > 0 }
                    ?: defaultMaxSnapItems
            return minOf(defaultMaxSnapItems, observed)
        }
    }
}

internal fun buildRetriedTrackedRequest(
    tracked: TrackedOutgoingSyncBatch,
    retriedRequestAfter413: PeerSyncRequestDto,
): TrackedOutgoingSyncBatch {
    val droppedEntryIds = tracked.sentEntryIds
    val droppedBoardSnapshotIds = tracked.sentBoardSnapshotIds
    val keptMemKeys =
        retriedRequestAfter413.collectionEntries.mapTo(HashSet()) {
            it.collectionId to it.entryId
        }
    val keptGenIds =
        retriedRequestAfter413.collectionGenerators.mapTo(HashSet()) { it.collectionId }
    val keptLogIds = retriedRequestAfter413.consumptionLog.mapTo(HashSet()) { it.id }
    val keptCompIds = retriedRequestAfter413.comparisons.mapTo(HashSet()) { it.id }
    val droppedMemKeys =
        tracked.request.collectionEntries.mapTo(LinkedHashSet()) { it.collectionId to it.entryId } -
            keptMemKeys
    val droppedGenIds =
        tracked.request.collectionGenerators.mapTo(LinkedHashSet()) { it.collectionId } - keptGenIds
    val droppedLogIds = tracked.request.consumptionLog.mapTo(LinkedHashSet()) { it.id } - keptLogIds
    val droppedCompIds = tracked.request.comparisons.mapTo(LinkedHashSet()) { it.id } - keptCompIds
    return tracked.copy(
        request = retriedRequestAfter413,
        sentEntryHlcById = emptyMap(),
        sentStateHlcById = emptyMap(),
        sentFeedSourceVersionById = emptyMap(),
        sentMembershipHlcByKey = tracked.sentMembershipHlcByKey.filterKeys { it in keptMemKeys },
        sentGeneratorHlcById = tracked.sentGeneratorHlcById.filterKeys { it in keptGenIds },
        sentLogHlcById = tracked.sentLogHlcById.filterKeys { it in keptLogIds },
        sentComparisonHlcById = tracked.sentComparisonHlcById.filterKeys { it in keptCompIds },
        sentBoardSnapshotHlcById = emptyMap(),
        byteOverflowEntryIds = droppedEntryIds + tracked.byteOverflowEntryIds,
        skippedLocalOnly =
            tracked.skippedLocalOnly.copy(
                stateHlcById =
                    tracked.skippedLocalOnly.stateHlcById.filterKeys { it !in droppedEntryIds }
            ),
        deferredOverflow =
            tracked.deferredOverflow.copy(
                membershipKeys = tracked.deferredOverflow.membershipKeys + droppedMemKeys,
                generatorIds = tracked.deferredOverflow.generatorIds + droppedGenIds,
                logIds = tracked.deferredOverflow.logIds + droppedLogIds,
                comparisonIds = tracked.deferredOverflow.comparisonIds + droppedCompIds,
                boardSnapshotIds =
                    tracked.deferredOverflow.boardSnapshotIds + droppedBoardSnapshotIds,
            ),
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
