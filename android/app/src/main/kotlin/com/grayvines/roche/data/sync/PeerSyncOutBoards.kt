package com.grayvines.roche.data.sync

import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.BoardItemStateEntity
import com.grayvines.roche.data.remote.SyncBoardDto
import com.grayvines.roche.data.remote.SyncBoardItemDto
import com.grayvines.roche.data.remote.SyncBoardItemStateDto
import uniffi.roche_core_ffi.FfiSyncProtocolLimits

private const val BOARD_ITEM_JSON_BASE_BYTES = 256

internal data class PreparedOutgoingBoards(
    val wireBoards: List<SyncBoardDto>,
    val wireBoardItemStates: List<SyncBoardItemStateDto>,
    val sentBoardVersionById: Map<String, SentBoardVersion>,
    val sentBoardSnapshotHlcById: Map<String, String>,
    val sentBoardItemStateHlcByKey: Map<Pair<String, String>, String>,
    val skippedBoardVersionById: Map<String, SentBoardVersion>,
    val skippedBoardSnapshotHlcById: Map<String, String>,
    val skippedBoardItemStateHlcByKey: Map<Pair<String, String>, String>,
    val deferredBoardIds: Set<String>,
    val deferredBoardSnapshotIds: Set<String>,
    val deferredBoardItemStateKeys: Set<Pair<String, String>>,
)

private data class PreparedOutgoingWireBoards(
    val wireBoards: List<SyncBoardDto>,
    val sentBoardVersionById: Map<String, SentBoardVersion>,
    val sentBoardSnapshotHlcById: Map<String, String>,
    val skippedBoardVersionById: Map<String, SentBoardVersion>,
    val skippedBoardSnapshotHlcById: Map<String, String>,
    val deferredBoardIds: Set<String>,
    val deferredBoardSnapshotIds: Set<String>,
)

private data class SelectedBoardStates(
    val wireStates: List<SyncBoardItemStateDto>,
    val sentStateHlcByKey: Map<Pair<String, String>, String>,
    val skippedDirtyHlcByKey: Map<Pair<String, String>, String>,
    val deferredKeys: Set<Pair<String, String>>,
)

private data class PartitionedBoards(
    val eligibleBoards: List<BoardEntity>,
    val skippedBoardVersions: Map<String, SentBoardVersion>,
    val skippedSnapshotHlcs: Map<String, String>,
)

private data class WireBoardBatchInputs(
    val boards: List<BoardEntity>,
    val snap: OutgoingGraphSnapshot,
    val config: PeerSyncRequestConfig,
    val remainingSnapshotBudget: Int,
    val hasEntries: Boolean,
    val maxSnapshotItems: Int,
    val skippedBoardVersions: Map<String, SentBoardVersion>,
    val skippedSnapshotHlcs: Map<String, String>,
    val deferredBoardIds: Set<String>,
    val deferredSnapshotIds: MutableSet<String>,
)

private data class BoardSnapshotSelection(
    val wireItems: List<SyncBoardItemDto>?,
    val bytesUsed: Int,
    val attached: Boolean,
    val ackSnapshot: Boolean,
    val deferred: Boolean,
)

internal fun prepareOutgoingBoards(
    snap: OutgoingGraphSnapshot,
    config: PeerSyncRequestConfig,
    limits: FfiSyncProtocolLimits,
    entriesUsedBytes: Int,
    hasEntries: Boolean,
): PreparedOutgoingBoards {
    val isInitial = config.isInitialFullSync
    val wireBoards =
        selectOutgoingWireBoards(
            snap = snap,
            config = config,
            limits = limits,
            remainingSnapshotBudget = (config.maxPayloadBytes - entriesUsedBytes).coerceAtLeast(0),
            hasEntries = hasEntries,
        )
    val states =
        selectOutgoingBoardStates(
            states = snap.boardItemStates,
            unsyncedBoardIds = snap.unsyncedBoardIds,
            deferredBoardIds = wireBoards.deferredBoardIds,
            isInitial = isInitial,
        )
    return PreparedOutgoingBoards(
        wireBoards = wireBoards.wireBoards,
        wireBoardItemStates = states.wireStates,
        sentBoardVersionById = wireBoards.sentBoardVersionById,
        sentBoardSnapshotHlcById = wireBoards.sentBoardSnapshotHlcById,
        sentBoardItemStateHlcByKey = states.sentStateHlcByKey,
        skippedBoardVersionById = wireBoards.skippedBoardVersionById,
        skippedBoardSnapshotHlcById = wireBoards.skippedBoardSnapshotHlcById,
        skippedBoardItemStateHlcByKey = states.skippedDirtyHlcByKey,
        deferredBoardIds = wireBoards.deferredBoardIds,
        deferredBoardSnapshotIds = wireBoards.deferredBoardSnapshotIds,
        deferredBoardItemStateKeys = states.deferredKeys,
    )
}

private fun selectOutgoingWireBoards(
    snap: OutgoingGraphSnapshot,
    config: PeerSyncRequestConfig,
    limits: FfiSyncProtocolLimits,
    remainingSnapshotBudget: Int,
    hasEntries: Boolean,
): PreparedOutgoingWireBoards {
    val isInitial = config.isInitialFullSync
    val partitioned = partitionEligibleBoards(snap, isInitial)
    val sorted =
        partitioned.eligibleBoards.sortedWith(
            compareByDescending<BoardEntity> { it.isLocalDirty || it.isSnapshotDirty }
                .thenComparator { a, b -> compareHlc(a.hlc, b.hlc) }
        )
    val maxBoards = limits.maxBoards.toInt().coerceAtLeast(1)
    val cappedBoards = sorted.take(maxBoards)
    val overflowBoards = sorted.drop(maxBoards)
    val deferredBoardIds = overflowBoards.mapTo(LinkedHashSet()) { it.id }
    val deferredSnapshotIds = collectDeferredOverflowSnapshots(overflowBoards, snap, isInitial)
    val maxSnapshotItems =
        minOf(limits.maxBoardSnapshotItems.toInt(), config.maxBoardSnapshotItems).coerceAtLeast(1)
    return buildWireBoardBatch(
        WireBoardBatchInputs(
            boards = cappedBoards,
            snap = snap,
            config = config,
            remainingSnapshotBudget = remainingSnapshotBudget,
            hasEntries = hasEntries,
            maxSnapshotItems = maxSnapshotItems,
            skippedBoardVersions = partitioned.skippedBoardVersions,
            skippedSnapshotHlcs = partitioned.skippedSnapshotHlcs,
            deferredBoardIds = deferredBoardIds,
            deferredSnapshotIds = deferredSnapshotIds,
        )
    )
}

private fun partitionEligibleBoards(
    snap: OutgoingGraphSnapshot,
    isInitial: Boolean,
): PartitionedBoards {
    val skippedBoardVersions = LinkedHashMap<String, SentBoardVersion>()
    val skippedSnapshotHlcs = LinkedHashMap<String, String>()
    val eligibleBoards = ArrayList<BoardEntity>()
    for (board in snap.boards) {
        if (board.id in snap.unsyncedBoardIds) {
            if (board.isLocalDirty) {
                skippedBoardVersions[board.id] = board.toSentVersion()
            }
            if (board.isSnapshotDirty) {
                skippedSnapshotHlcs[board.id] = board.snapshotHlc
            }
        } else if (isInitial || board.isLocalDirty || board.isSnapshotDirty) {
            eligibleBoards.add(board)
        }
    }
    return PartitionedBoards(eligibleBoards, skippedBoardVersions, skippedSnapshotHlcs)
}

private fun collectDeferredOverflowSnapshots(
    overflowBoards: List<BoardEntity>,
    snap: OutgoingGraphSnapshot,
    isInitial: Boolean,
): MutableSet<String> {
    val deferredSnapshotIds = LinkedHashSet<String>()
    for (board in overflowBoards) {
        val rawItems = snap.boardItemsByBoardId[board.id].orEmpty()
        if (shouldAttachBoardSnapshot(board, rawItems, isInitial)) {
            deferredSnapshotIds.add(board.id)
        }
    }
    return deferredSnapshotIds
}

private fun selectBoardWireSnapshot(
    board: BoardEntity,
    inputs: WireBoardBatchInputs,
    usedSnapshotBytes: Int,
    attachedAnySnapshot: Boolean,
): BoardSnapshotSelection {
    val rawItems = inputs.snap.boardItemsByBoardId[board.id].orEmpty()
    val wantsSnapshot = shouldAttachBoardSnapshot(board, rawItems, inputs.config.isInitialFullSync)
    val isQuarantined = board.id in inputs.config.quarantinedBoardSnapshotIds
    if (!wantsSnapshot || isQuarantined) {
        return BoardSnapshotSelection(
            wireItems = null,
            bytesUsed = 0,
            attached = false,
            ackSnapshot = false,
            deferred = false,
        )
    }
    val syncableItems =
        rawItems.filter { isSyncablePublicUrl(it.url.trim()) }.take(inputs.maxSnapshotItems)
    val snapshotBytes = estimateBoardSnapshotBytes(syncableItems)
    val fitsBudget =
        usedSnapshotBytes + snapshotBytes <= inputs.remainingSnapshotBudget ||
            !inputs.hasEntries && !attachedAnySnapshot
    return if (fitsBudget) {
        BoardSnapshotSelection(
            wireItems = syncableItems.map(::toSyncBoardItemDto),
            bytesUsed = snapshotBytes,
            attached = true,
            ackSnapshot = board.isSnapshotDirty,
            deferred = false,
        )
    } else {
        BoardSnapshotSelection(
            wireItems = null,
            bytesUsed = 0,
            attached = false,
            ackSnapshot = false,
            deferred = true,
        )
    }
}

private fun buildWireBoardBatch(inputs: WireBoardBatchInputs): PreparedOutgoingWireBoards {
    var usedSnapshotBytes = 0
    var attachedAnySnapshot = false
    val wireBoards = ArrayList<SyncBoardDto>(inputs.boards.size)
    val sentVersions = LinkedHashMap<String, SentBoardVersion>(inputs.boards.size)
    val sentSnapshotHlcs = LinkedHashMap<String, String>()
    for (board in inputs.boards) {
        val selection =
            selectBoardWireSnapshot(board, inputs, usedSnapshotBytes, attachedAnySnapshot)
        if (selection.attached) {
            usedSnapshotBytes += selection.bytesUsed
            attachedAnySnapshot = true
        }
        if (selection.ackSnapshot) {
            sentSnapshotHlcs[board.id] = board.snapshotHlc
        }
        if (selection.deferred) {
            inputs.deferredSnapshotIds.add(board.id)
        }
        if (board.isLocalDirty) {
            sentVersions[board.id] = board.toSentVersion()
        }
        wireBoards.add(toSyncBoardDto(board, selection.wireItems))
    }
    return PreparedOutgoingWireBoards(
        wireBoards = wireBoards,
        sentBoardVersionById = sentVersions,
        sentBoardSnapshotHlcById = sentSnapshotHlcs,
        skippedBoardVersionById = inputs.skippedBoardVersions,
        skippedBoardSnapshotHlcById = inputs.skippedSnapshotHlcs,
        deferredBoardIds = inputs.deferredBoardIds,
        deferredBoardSnapshotIds = inputs.deferredSnapshotIds,
    )
}

private fun shouldAttachBoardSnapshot(
    board: BoardEntity,
    rawItems: List<BoardItemEntity>,
    isInitial: Boolean,
): Boolean =
    board.isSnapshotDirty || isInitial && (board.snapshotHlc.isNotBlank() || rawItems.isNotEmpty())

private fun selectOutgoingBoardStates(
    states: List<BoardItemStateEntity>,
    unsyncedBoardIds: Set<String>,
    deferredBoardIds: Set<String>,
    isInitial: Boolean,
): SelectedBoardStates {
    val eligible = ArrayList<BoardItemStateEntity>()
    val skippedDirty = LinkedHashMap<Pair<String, String>, String>()
    val deferredKeys = LinkedHashSet<Pair<String, String>>()
    for (state in states) {
        val key = state.boardId to state.externalId
        when {
            state.boardId in unsyncedBoardIds -> {
                if (state.isLocalDirty) {
                    skippedDirty[key] = state.hlc
                }
            }
            state.boardId in deferredBoardIds -> {
                if (isInitial || state.isLocalDirty) {
                    deferredKeys.add(key)
                }
            }
            isInitial || state.isLocalDirty -> {
                eligible.add(state)
            }
        }
    }
    val sorted =
        eligible.sortedWith(
            compareByDescending<BoardItemStateEntity> { it.isLocalDirty }
                .thenComparator { a, b -> compareHlc(a.hlc, b.hlc) }
        )
    val sent = sorted.take(MAX_SYNC_BOARD_ITEM_STATES)
    sorted.drop(MAX_SYNC_BOARD_ITEM_STATES).mapTo(deferredKeys) { it.boardId to it.externalId }
    val wireStates = sent.map(::toSyncBoardItemStateDto)
    val sentStateHlcs =
        sent
            .filter { it.isLocalDirty }
            .associate { state -> Pair(state.boardId, state.externalId) to state.hlc }
    return SelectedBoardStates(wireStates, sentStateHlcs, skippedDirty, deferredKeys)
}

private fun estimateBoardSnapshotBytes(items: List<BoardItemEntity>): Int = items.sumOf { item ->
    val chars =
        item.externalId.length +
            item.title.length +
            item.url.length +
            (item.discussionUrl?.length ?: 0) +
            (item.author?.length ?: 0) +
            (item.summary?.length ?: 0) +
            (item.selfTextHtml?.length ?: 0) +
            item.metadataJson.length
    BOARD_ITEM_JSON_BASE_BYTES + chars * UTF8_JSON_ESCAPE_FACTOR
}

private fun toSyncBoardItemDto(item: BoardItemEntity): SyncBoardItemDto =
    SyncBoardItemDto(
        externalId = item.externalId,
        rank = item.rank,
        title = item.title,
        url = item.url.trim(),
        discussionUrl = item.discussionUrl?.trim()?.takeIf(::isSyncablePublicUrl),
        author = item.author,
        domain = item.domain,
        publishedAt = item.publishedAt,
        score = item.score,
        commentCount = item.commentCount,
        summary = item.summary,
        selfTextHtml = item.selfTextHtml,
        metadataJson = item.metadataJson.ifBlank { "{}" },
        fetchedAt = item.fetchedAt,
    )

private fun toSyncBoardDto(
    board: BoardEntity,
    snapshotItems: List<SyncBoardItemDto>?,
): SyncBoardDto {
    val telemetry =
        normalizeOutgoingPollTelemetry(
            lastPolledAt = board.lastPolledAt,
            lastPolledBy = board.lastPolledBy,
            lastError = board.lastError,
            lastErrorBy = board.lastErrorBy,
            consecutiveFailures = board.consecutiveFailures,
        )
    return SyncBoardDto(
        id = board.id,
        adapterType = board.adapterType,
        sourceKey = board.sourceKey,
        sourceUrl = board.sourceUrl,
        sourceConfigJson = board.sourceConfigJson.ifBlank { "{}" },
        title = board.title,
        orderMode = board.orderMode,
        pollInterval = board.pollInterval,
        isActive = board.isActive,
        lastPolledAt = telemetry.lastPolledAt,
        lastPolledBy = telemetry.lastPolledBy,
        lastError = telemetry.lastError,
        lastErrorBy = telemetry.lastErrorBy,
        consecutiveFailures = telemetry.consecutiveFailures,
        snapshotFetchedAt = board.snapshotFetchedAt,
        snapshotHlc = board.snapshotHlc,
        createdAt = board.createdAt,
        updatedAt = board.updatedAt,
        hlc = board.hlc,
        snapshotItems = snapshotItems,
    )
}

private fun toSyncBoardItemStateDto(state: BoardItemStateEntity): SyncBoardItemStateDto =
    SyncBoardItemStateDto(
        boardId = state.boardId,
        externalId = state.externalId,
        seenAt = state.seenAt,
        dismissedAt = state.dismissedAt,
        lastSeenInSnapshotAt = state.lastSeenInSnapshotAt,
        updatedAt = state.updatedAt,
        hlc = state.hlc,
    )
