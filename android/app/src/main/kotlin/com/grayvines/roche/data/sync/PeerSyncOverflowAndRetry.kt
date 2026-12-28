package com.grayvines.roche.data.sync

import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.LocalSyncFlagEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.SyncDao
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.ProblemDetailsException
import com.grayvines.roche.data.remote.ResponseTooLargeException
import com.grayvines.roche.data.remote.RocheProblemTypes
import com.grayvines.roche.data.remote.SYNC_RESET_REASON_RESTORE_ROLLBACK
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.settings.Settings
import uniffi.roche_core_ffi.syncProtocolLimits

internal const val FLAG_PENDING_RESET_MODE = "pending_reset_mode"
internal const val RESET_MODE_PULL_ONLY = "pull_only"
internal const val RESET_MODE_BIDIRECTIONAL = "bidirectional"
internal const val MIN_SERVER_PAYLOAD_BYTES = 1_024
internal const val BUDGET_RECOVERY_SUCCESS_THRESHOLD = 2
private const val BUDGET_RECOVERY_MULTIPLIER = 2L
private const val HTTP_PAYLOAD_TOO_LARGE = 413
private const val ENTRY_KIND_PODCAST_EPISODE = "podcast_episode"
private const val CONTENT_TYPE_AUDIO = "audio"

internal fun isIncomingAutoDownloadTrigger(rec: SyncEntryRecordDto): Boolean =
    rec.feedSource?.autoDownloadEpisodes == true ||
        rec.kind.equals(ENTRY_KIND_PODCAST_EPISODE, ignoreCase = true) ||
        rec.content?.let { content ->
            content.contentType.equals(CONTENT_TYPE_AUDIO, ignoreCase = true) ||
                !content.audioUrl.isNullOrBlank()
        } == true

internal fun hasIncomingAutoDownloadTrigger(response: PeerSyncResponseDto): Boolean =
    response.entries.any(::isIncomingAutoDownloadTrigger)

internal suspend fun hasIncomingAutoDownloadTrigger(
    dao: RocheDao,
    response: PeerSyncResponseDto,
    idRemap: Map<String, String> = emptyMap(),
): Boolean {
    if (hasIncomingAutoDownloadTrigger(response)) return true
    val unreadEntryIds =
        response.entries
            .filter { it.state?.inboxState.equals(INBOX_STATE_UNREAD, ignoreCase = true) }
            .flatMap { rec -> listOfNotNull(rec.id, idRemap[rec.id]) }
            .distinct()
    if (
        unreadEntryIds.isNotEmpty() &&
            unreadEntryIds.chunked(SYNC_BIND_CHUNK_SIZE).any { dao.hasAnyAudioEntryIn(it) }
    ) {
        return true
    }
    val memColIds =
        response.collectionEntries
            .flatMap { mem -> listOfNotNull(mem.collectionId, idRemap[mem.collectionId]) }
            .distinct()
    return memColIds.isNotEmpty() &&
        memColIds.chunked(SYNC_BIND_CHUNK_SIZE).any { dao.hasAnyActiveAutoDownloadFeedIn(it) }
}

internal fun resolveResetModeForReason(resetReason: String?): String =
    if (resetReason?.trim() == SYNC_RESET_REASON_RESTORE_ROLLBACK) {
        RESET_MODE_BIDIRECTIONAL
    } else {
        RESET_MODE_PULL_ONLY
    }

internal fun isPullOnlyResetMode(resetMode: String): Boolean = resetMode != RESET_MODE_BIDIRECTIONAL

internal suspend fun persistPendingResetMode(
    dao: SyncDao,
    writeLock: DbWriteLock,
    resetReason: String?,
    cursorFlagValue: String? = null,
): String {
    val mode = resolveResetModeForReason(resetReason)
    writeLock.withBackgroundWriteTx(dao) {
        dao.upsertLocalSyncFlag(LocalSyncFlagEntity(FLAG_PENDING_RESET_MODE, mode))
        if (cursorFlagValue != null) {
            dao.upsertLocalSyncFlag(
                LocalSyncFlagEntity(FLAG_LAST_PEER_SYNC_CURSOR, cursorFlagValue)
            )
        }
    }
    return mode
}

internal suspend fun clearPendingResetModeIfSet(dao: RocheDao, writeLock: DbWriteLock) {
    if (dao.getLocalSyncFlag(FLAG_PENDING_RESET_MODE) != null) {
        writeLock.withBackgroundWriteTx(dao) { dao.deleteLocalSyncFlag(FLAG_PENDING_RESET_MODE) }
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
    val failedEntryIdsOn413: Set<String>? = null,
    val failedBoardSnapshotIdsOn413: Set<String>? = null,
    val failedBoardSnapshotMaxItemCount: Int? = null,
    val acceptedSplitBudgetBytes: Int? = null,
    val acceptedSplitMaxEntries: Int? = null,
)

internal fun buildSinglePeerSyncResult(
    originalTracked: TrackedOutgoingSyncBatch,
    effectiveTracked: TrackedOutgoingSyncBatch,
    roundCall: SyncRoundCallResult,
    hasAutoDownloadChanges: Boolean = hasIncomingAutoDownloadTrigger(roundCall.response),
): SinglePeerSyncResult {
    val did413Retry = roundCall.retriedRequestAfter413 != null
    val droppedEntryIds = resolveDroppedEntryIds(originalTracked, effectiveTracked, roundCall)
    val droppedBoardSnapshotIds =
        resolveDroppedSnapshotIds(originalTracked, effectiveTracked, roundCall)
    val droppedSnapshotMaxItems =
        resolveDroppedSnapshotMaxItems(originalTracked, droppedBoardSnapshotIds, roundCall)
    val sentAnyPayload =
        has413SplittablePayload(effectiveTracked.request) ||
            effectiveTracked.sentBoardSnapshotIds.isNotEmpty()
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
        had413Retry = did413Retry,
        acceptedSplitBudgetBytes = roundCall.acceptedSplitBudgetBytes,
        acceptedSplitMaxEntries = roundCall.acceptedSplitMaxEntries,
        hasAutoDownloadChanges = hasAutoDownloadChanges,
    )
}

private fun resolveDroppedEntryIds(
    originalTracked: TrackedOutgoingSyncBatch,
    effectiveTracked: TrackedOutgoingSyncBatch,
    roundCall: SyncRoundCallResult,
): Set<String> =
    if (roundCall.retriedRequestAfter413 != null) {
        roundCall.failedEntryIdsOn413
            ?: originalTracked.sentEntryIds - effectiveTracked.sentEntryIds
    } else {
        emptySet()
    }

private fun resolveDroppedSnapshotIds(
    originalTracked: TrackedOutgoingSyncBatch,
    effectiveTracked: TrackedOutgoingSyncBatch,
    roundCall: SyncRoundCallResult,
): Set<String> =
    if (roundCall.retriedRequestAfter413 != null) {
        roundCall.failedBoardSnapshotIdsOn413
            ?: originalTracked.request.boards
                .filter { !it.snapshotItems.isNullOrEmpty() }
                .mapTo(LinkedHashSet()) { it.id } - effectiveTracked.sentBoardSnapshotIds
    } else {
        emptySet()
    }

private fun resolveDroppedSnapshotMaxItems(
    originalTracked: TrackedOutgoingSyncBatch,
    droppedBoardSnapshotIds: Set<String>,
    roundCall: SyncRoundCallResult,
): Int =
    if (roundCall.retriedRequestAfter413 != null) {
        roundCall.failedBoardSnapshotMaxItemCount
            ?: originalTracked.request.boards
                .filter { it.id in droppedBoardSnapshotIds }
                .maxOfOrNull { it.snapshotItems?.size ?: 0 }
            ?: 0
    } else {
        0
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
            feedLinks,
            entryLinks,
            rebroadcastLinks,
            rebroadcastCues,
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
    var consecutiveCleanSuccesses: Int = 0,
    var pendingRecoveryProbe: Boolean = false,
    var recoveryCeilingBytes: Int = MAX_PEER_SYNC_PAYLOAD_BYTES,
    var recoveryCeilingEntries: Int = MAX_PEER_SYNC_ENTRIES,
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
        val hit413 =
            nextRound.had413Retry ||
                nextRound.droppedEntryIdsOn413.isNotEmpty() ||
                nextRound.droppedBoardSnapshotIdsOn413.isNotEmpty()
        val quarantineGrew =
            if (hit413) {
                applyHit413WithAntiOscillation(nextRound)
            } else {
                maybeRecoverBudgetsAfterCleanRound()
                false
            }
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

    private fun applyHit413WithAntiOscillation(nextRound: SinglePeerSyncResult): Boolean {
        val wasRecoveryProbe = budgets.pendingRecoveryProbe
        budgets.pendingRecoveryProbe = false
        budgets.consecutiveCleanSuccesses = 0
        val quarantineGrew = apply413Adjustments(nextRound)
        if (wasRecoveryProbe && !quarantineGrew) {
            budgets.recoveryCeilingBytes =
                minOf(budgets.recoveryCeilingBytes, budgets.maxPayloadBytes)
            budgets.recoveryCeilingEntries =
                minOf(budgets.recoveryCeilingEntries, budgets.maxEntries)
        }
        return quarantineGrew
    }

    private fun maybeRecoverBudgetsAfterCleanRound() {
        budgets.pendingRecoveryProbe = false
        budgets.consecutiveCleanSuccesses += 1
        if (budgets.consecutiveCleanSuccesses < BUDGET_RECOVERY_SUCCESS_THRESHOLD) return
        budgets.consecutiveCleanSuccesses = 0
        val maxAllowedBytes =
            minOf(
                budgets.recoveryCeilingBytes,
                budgets.serverMaxPayloadBytes ?: MAX_PEER_SYNC_PAYLOAD_BYTES,
            )
        var bumped = false
        if (budgets.maxPayloadBytes < maxAllowedBytes) {
            val doubled = budgets.maxPayloadBytes.toLong() * BUDGET_RECOVERY_MULTIPLIER
            budgets.maxPayloadBytes = minOf(maxAllowedBytes.toLong(), doubled).toInt()
            bumped = true
        }
        if (budgets.maxEntries < budgets.recoveryCeilingEntries) {
            val doubled = budgets.maxEntries.toLong() * BUDGET_RECOVERY_MULTIPLIER
            budgets.maxEntries = minOf(budgets.recoveryCeilingEntries.toLong(), doubled).toInt()
            bumped = true
        }
        if (bumped) {
            budgets.pendingRecoveryProbe = true
        }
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
            nextRound.acceptedSplitBudgetBytes != null -> {
                applyAcceptedInMemorySplitBudget(nextRound)
                false
            }
            else -> {
                false
            }
        }
    }

    private fun applyAcceptedInMemorySplitBudget(nextRound: SinglePeerSyncResult) {
        val splitBytes = nextRound.acceptedSplitBudgetBytes ?: return
        val cappedBytes = budgets.serverMaxPayloadBytes?.let { minOf(it, splitBytes) } ?: splitBytes
        budgets.maxPayloadBytes = minOf(budgets.maxPayloadBytes, cappedBytes).coerceAtLeast(1)
        nextRound.acceptedSplitMaxEntries?.let { cap ->
            budgets.maxEntries = minOf(budgets.maxEntries, cap).coerceAtLeast(1)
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
                initialRound.acceptedSplitBudgetBytes != null -> {
                    val splitBytes = initialRound.acceptedSplitBudgetBytes
                    maxPayloadBytes = minOf(maxPayloadBytes, splitBytes).coerceAtLeast(1)
                    initialRound.acceptedSplitMaxEntries?.let { cap ->
                        maxEntries = minOf(maxEntries, cap).coerceAtLeast(1)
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

private data class RetriedKeptKeys(
    val entryIds: Set<String>,
    val stateIds: Set<String>,
    val feedIds: Set<String>,
    val boardIds: Set<String>,
    val boardSnapshotIds: Set<String>,
    val memKeys: Set<Pair<String, String>>,
    val genIds: Set<String>,
    val logIds: Set<String>,
    val compIds: Set<String>,
    val tombKeys: Set<Pair<String, String>>,
    val boardStateKeys: Set<Pair<String, String>>,
    val feedLinkKeys: Set<Pair<String, String>>,
    val entryLinkKeys: Set<Pair<String, String>>,
    val rebroadcastLinkKeys: Set<Pair<String, String>>,
    val rebroadcastCueIds: Set<String>,
)

private fun extractRetriedKeptKeys(req: PeerSyncRequestDto): RetriedKeptKeys =
    RetriedKeptKeys(
        entryIds = req.entries.mapTo(HashSet()) { it.id },
        stateIds = req.entries.filter { it.state != null }.mapTo(HashSet()) { it.id },
        feedIds = req.entries.filter { it.feedSource != null }.mapTo(HashSet()) { it.id },
        boardIds = req.boards.mapTo(HashSet()) { it.id },
        boardSnapshotIds =
            req.boards.filter { it.snapshotItems != null }.mapTo(HashSet()) { it.id },
        memKeys = req.collectionEntries.mapTo(HashSet()) { it.collectionId to it.entryId },
        genIds = req.collectionGenerators.mapTo(HashSet()) { it.collectionId },
        logIds = req.consumptionLog.mapTo(HashSet()) { it.id },
        compIds = req.comparisons.mapTo(HashSet()) { it.id },
        tombKeys = req.tombstones.mapTo(HashSet()) { it.entityType to it.naturalKey },
        boardStateKeys = req.boardItemStates.mapTo(HashSet()) { it.boardId to it.externalId },
        feedLinkKeys = req.feedLinks.mapTo(HashSet()) { it.feedAId to it.feedBId },
        entryLinkKeys = req.entryLinks.mapTo(HashSet()) { it.entryAId to it.entryBId },
        rebroadcastLinkKeys =
            req.rebroadcastLinks.mapTo(HashSet()) { it.originalEntryId to it.rebroadcastEntryId },
        rebroadcastCueIds = req.rebroadcastCues.mapTo(HashSet()) { it.entryId },
    )

internal fun buildRetriedTrackedRequest(
    tracked: TrackedOutgoingSyncBatch,
    retriedRequestAfter413: PeerSyncRequestDto,
): TrackedOutgoingSyncBatch {
    val kept = extractRetriedKeptKeys(retriedRequestAfter413)
    val droppedEntryIds = tracked.sentEntryIds - kept.entryIds
    val deferred = mergeRetriedDeferredOverflow(tracked, kept)
    return tracked.copy(
        request = retriedRequestAfter413,
        sentEntryHlcById = tracked.sentEntryHlcById.filterKeys { it in kept.entryIds },
        sentStateHlcById = tracked.sentStateHlcById.filterKeys { it in kept.stateIds },
        sentFeedSourceVersionById =
            tracked.sentFeedSourceVersionById.filterKeys { it in kept.feedIds },
        sentMembershipHlcByKey = tracked.sentMembershipHlcByKey.filterKeys { it in kept.memKeys },
        sentGeneratorHlcById = tracked.sentGeneratorHlcById.filterKeys { it in kept.genIds },
        sentLogHlcById = tracked.sentLogHlcById.filterKeys { it in kept.logIds },
        sentComparisonHlcById = tracked.sentComparisonHlcById.filterKeys { it in kept.compIds },
        sentTombstoneHlcByKey = tracked.sentTombstoneHlcByKey.filterKeys { it in kept.tombKeys },
        sentBoardVersionById = tracked.sentBoardVersionById.filterKeys { it in kept.boardIds },
        sentBoardSnapshotHlcById =
            tracked.sentBoardSnapshotHlcById.filterKeys { it in kept.boardSnapshotIds },
        sentBoardItemStateHlcByKey =
            tracked.sentBoardItemStateHlcByKey.filterKeys { it in kept.boardStateKeys },
        sentFeedLinkHlcByKey = tracked.sentFeedLinkHlcByKey.filterKeys { it in kept.feedLinkKeys },
        sentEntryLinkHlcByKey =
            tracked.sentEntryLinkHlcByKey.filterKeys { it in kept.entryLinkKeys },
        sentRebroadcastLinkHlcByKey =
            tracked.sentRebroadcastLinkHlcByKey.filterKeys { it in kept.rebroadcastLinkKeys },
        sentRebroadcastCueHlcById =
            tracked.sentRebroadcastCueHlcById.filterKeys { it in kept.rebroadcastCueIds },
        byteOverflowEntryIds = droppedEntryIds + tracked.byteOverflowEntryIds,
        skippedLocalOnly =
            tracked.skippedLocalOnly.copy(
                stateHlcById =
                    tracked.skippedLocalOnly.stateHlcById.filterKeys { it !in droppedEntryIds }
            ),
        deferredOverflow = deferred,
        telemetryOnlySourceIds =
            tracked.telemetryOnlySourceIds.filterTo(HashSet()) {
                it in kept.feedIds || it in kept.boardIds
            },
    )
}

private fun mergeRetriedDeferredOverflow(
    tracked: TrackedOutgoingSyncBatch,
    kept: RetriedKeptKeys,
): DeferredOverflowRows {
    val req = tracked.request
    val droppedBoardIds = req.boards.mapTo(LinkedHashSet()) { it.id } - kept.boardIds
    val droppedBoardSnapshotIds = tracked.sentBoardSnapshotIds - kept.boardSnapshotIds
    val droppedMemKeys =
        req.collectionEntries.mapTo(LinkedHashSet()) { it.collectionId to it.entryId } -
            kept.memKeys
    val droppedGenIds =
        req.collectionGenerators.mapTo(LinkedHashSet()) { it.collectionId } - kept.genIds
    val droppedLogIds = req.consumptionLog.mapTo(LinkedHashSet()) { it.id } - kept.logIds
    val droppedCompIds = req.comparisons.mapTo(LinkedHashSet()) { it.id } - kept.compIds
    val droppedTombKeys =
        req.tombstones.mapTo(LinkedHashSet()) { it.entityType to it.naturalKey } - kept.tombKeys
    val droppedBoardStateKeys =
        req.boardItemStates.mapTo(LinkedHashSet()) { it.boardId to it.externalId } -
            kept.boardStateKeys
    val droppedFeedLinkKeys =
        req.feedLinks.mapTo(LinkedHashSet()) { it.feedAId to it.feedBId } - kept.feedLinkKeys
    val droppedEntryLinkKeys =
        req.entryLinks.mapTo(LinkedHashSet()) { it.entryAId to it.entryBId } - kept.entryLinkKeys
    val droppedRebroadcastLinkKeys =
        req.rebroadcastLinks.mapTo(LinkedHashSet()) {
            it.originalEntryId to it.rebroadcastEntryId
        } - kept.rebroadcastLinkKeys
    val droppedRebroadcastCueIds =
        req.rebroadcastCues.mapTo(LinkedHashSet()) { it.entryId } - kept.rebroadcastCueIds
    return tracked.deferredOverflow.copy(
        membershipKeys = tracked.deferredOverflow.membershipKeys + droppedMemKeys,
        generatorIds = tracked.deferredOverflow.generatorIds + droppedGenIds,
        logIds = tracked.deferredOverflow.logIds + droppedLogIds,
        comparisonIds = tracked.deferredOverflow.comparisonIds + droppedCompIds,
        tombstoneKeys = tracked.deferredOverflow.tombstoneKeys + droppedTombKeys,
        boardIds = tracked.deferredOverflow.boardIds + droppedBoardIds,
        boardSnapshotIds = tracked.deferredOverflow.boardSnapshotIds + droppedBoardSnapshotIds,
        boardItemStateKeys = tracked.deferredOverflow.boardItemStateKeys + droppedBoardStateKeys,
        feedLinkKeys = tracked.deferredOverflow.feedLinkKeys + droppedFeedLinkKeys,
        entryLinkKeys = tracked.deferredOverflow.entryLinkKeys + droppedEntryLinkKeys,
        rebroadcastLinkKeys =
            tracked.deferredOverflow.rebroadcastLinkKeys + droppedRebroadcastLinkKeys,
        rebroadcastCueIds = tracked.deferredOverflow.rebroadcastCueIds + droppedRebroadcastCueIds,
    )
}

internal fun stripEntriesFor413Retry(request: PeerSyncRequestDto): PeerSyncRequestDto =
    buildSubsetEntryRequest(request, emptyList())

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
