@file:Suppress("TooManyFunctions")

package com.grayvines.roche.data.sync

import com.grayvines.roche.core.TOMBSTONE_TYPE_BOARD
import com.grayvines.roche.core.boardNaturalKey
import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.core.deterministicBoardId
import com.grayvines.roche.core.isHttpOrHttpsUrl
import com.grayvines.roche.core.maxHlc
import com.grayvines.roche.core.newerIsoTimestamp
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.data.boards.BOARD_STATE_GRACE_HOURS
import com.grayvines.roche.data.boards.BoardAdapterType
import com.grayvines.roche.data.boards.BoardOrderMode
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.BoardItemStateEntity
import com.grayvines.roche.data.local.MAX_SQLITE_HTML_CHARS
import com.grayvines.roche.data.local.MAX_SQLITE_SUMMARY_CHARS
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncBoardDto
import com.grayvines.roche.data.remote.SyncBoardItemDto
import com.grayvines.roche.data.remote.SyncBoardItemStateDto
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Locale

internal suspend fun applyBoardTombstoneInTx(
    txCtx: SyncTransactionContext,
    rawKey: String,
    deletedAt: String,
    tombHlc: String,
) {
    val (canonKey, match) = resolveBoardTombstoneTarget(txCtx.dao, rawKey)
    if (match != null) {
        if (compareHlc(match.hlc, tombHlc) > 0) return
        txCtx.dao.deleteBoardById(match.id)
    }
    txCtx.upsertCleanTombstone(TOMBSTONE_TYPE_BOARD, canonKey, deletedAt, tombHlc)
}

private suspend fun resolveBoardTombstoneTarget(
    dao: RocheDao,
    rawKey: String,
): Pair<String, BoardEntity?> {
    val parts = rawKey.split('\u0000')
    return if (parts.size == 2) {
        val adapter = parts[0].trim().lowercase(Locale.ROOT)
        val sourceKey = parts[1].trim().lowercase(Locale.ROOT)
        val canonKey = boardNaturalKey(adapter, sourceKey)
        val match =
            dao.getBoardBySourceKey(adapter, sourceKey)
                ?: dao.getBoardById(deterministicBoardId(adapter, sourceKey))
        canonKey to match
    } else {
        rawKey to dao.getBoardById(rawKey)
    }
}

internal suspend fun mergeIncomingBoardsInTx(
    txCtx: SyncTransactionContext,
    response: PeerSyncResponseDto,
) {
    if (response.boards.isEmpty() && response.boardItemStates.isEmpty()) return
    val boardIdRemap = mergeBoardListInTx(txCtx, response.boards)
    if (response.boardItemStates.isNotEmpty()) {
        mergeBoardItemStatesInTx(
            txCtx = txCtx,
            incoming = response.boardItemStates,
            boardIdRemap = boardIdRemap,
        )
    }
}

private suspend fun mergeBoardListInTx(
    txCtx: SyncTransactionContext,
    incoming: List<SyncBoardDto>,
): Map<String, String> {
    if (incoming.isEmpty()) return emptyMap()
    val existingBoards = txCtx.dao.getAllBoards()
    val existingById = existingBoards.associateByTo(HashMap()) { it.id }
    val existingByNatKey =
        existingBoards.associateByTo(HashMap()) { boardNaturalKey(it.adapterType, it.sourceKey) }
    val remap = HashMap<String, String>()

    for (dto in incoming) {
        mergeSingleIncomingBoardInTx(
            txCtx = txCtx,
            dto = dto,
            existingById = existingById,
            existingByNatKey = existingByNatKey,
            remap = remap,
        )
    }
    return remap
}

private suspend fun mergeSingleIncomingBoardInTx(
    txCtx: SyncTransactionContext,
    dto: SyncBoardDto,
    existingById: MutableMap<String, BoardEntity>,
    existingByNatKey: MutableMap<String, BoardEntity>,
    remap: MutableMap<String, String>,
) {
    val adapterType = BoardAdapterType.fromWireValue(dto.adapterType)?.wireValue ?: return
    val sourceKey = dto.sourceKey.trim().lowercase(Locale.ROOT)
    val sourceUrl = dto.sourceUrl.trim()
    if (sourceKey.isEmpty() || sourceUrl.isEmpty() || !isHttpOrHttpsUrl(sourceUrl)) return

    val natKey = boardNaturalKey(adapterType, sourceKey)
    val incomingId = dto.id.trim().ifEmpty { deterministicBoardId(adapterType, sourceKey) }
    val configHlc = txCtx.resolveHlc(dto.hlc, dto.updatedAt ?: dto.createdAt)
    val boardKeys = listOf(natKey, incomingId).distinct()
    if (txCtx.isSuppressedByAnyTombstone(TOMBSTONE_TYPE_BOARD, boardKeys, configHlc)) {
        return
    }

    val existing = existingByNatKey[natKey] ?: existingById[incomingId]
    val targetId = existing?.id ?: incomingId
    if (targetId != incomingId) {
        remap[incomingId] = targetId
    }
    val incomingSnapHlc =
        dto.snapshotHlc
            .trim()
            .takeIf { it.isNotEmpty() }
            ?.let { raw -> txCtx.resolveHlc(raw, dto.snapshotFetchedAt) }
            .orEmpty()
    val shouldReplaceSnapshot =
        shouldReplaceBoardSnapshot(
            txCtx.dao,
            targetId,
            existing,
            dto.snapshotItems,
            incomingSnapHlc,
        )
    val mergedBoard =
        buildMergedBoardEntity(
            targetId = targetId,
            adapterType = adapterType,
            sourceKey = sourceKey,
            sourceUrl = sourceUrl,
            dto = dto,
            existing = existing,
            configHlc = configHlc,
            incomingSnapHlc = incomingSnapHlc,
            shouldReplaceSnapshot = shouldReplaceSnapshot,
            nowIso = txCtx.nowIso,
        )
    txCtx.dao.upsertBoard(mergedBoard)
    existingById[targetId] = mergedBoard
    existingByNatKey[boardNaturalKey(mergedBoard.adapterType, mergedBoard.sourceKey)] = mergedBoard

    if (shouldReplaceSnapshot && dto.snapshotItems != null) {
        val fetchedAt = mergedBoard.snapshotFetchedAt?.takeIf { it.isNotBlank() } ?: txCtx.nowIso
        val itemEntities = mapIncomingBoardItems(targetId, dto.snapshotItems, fetchedAt)
        txCtx.dao.replaceBoardItemsInTx(targetId, itemEntities, fetchedAt)
    }
}

private suspend fun shouldReplaceBoardSnapshot(
    dao: RocheDao,
    targetId: String,
    existing: BoardEntity?,
    incomingItems: List<SyncBoardItemDto>?,
    incomingSnapHlc: String,
): Boolean {
    if (incomingItems == null || incomingSnapHlc.isEmpty()) return false
    val existingSnapHlc = existing?.snapshotHlc.orEmpty()
    if (existingSnapHlc.isBlank()) return true
    val cmp = compareHlc(incomingSnapHlc, existingSnapHlc)
    return cmp > 0 || cmp == 0 && dao.countBoardItems(targetId) == 0
}

private fun boardIncomingTelemetry(dto: SyncBoardDto): PollTelemetrySnapshot =
    normalizePollTelemetry(
        lastPolledAt = dto.lastPolledAt,
        lastPolledBy = dto.lastPolledBy,
        lastError = dto.lastError,
        lastErrorBy = dto.lastErrorBy,
        consecutiveFailures = dto.consecutiveFailures,
    )

private fun boardExistingTelemetry(existing: BoardEntity): PollTelemetrySnapshot =
    PollTelemetrySnapshot(
        lastPolledAt = existing.lastPolledAt,
        lastPolledBy = existing.lastPolledBy,
        lastError = existing.lastError,
        lastErrorBy = existing.lastErrorBy,
        consecutiveFailures = existing.consecutiveFailures,
    )

@Suppress("LongParameterList")
private fun buildMergedBoardEntity(
    targetId: String,
    adapterType: String,
    sourceKey: String,
    sourceUrl: String,
    dto: SyncBoardDto,
    existing: BoardEntity?,
    configHlc: String,
    incomingSnapHlc: String,
    shouldReplaceSnapshot: Boolean,
    nowIso: String,
): BoardEntity =
    if (existing == null) {
        buildNewBoardEntity(
            targetId = targetId,
            adapterType = adapterType,
            sourceKey = sourceKey,
            sourceUrl = sourceUrl,
            dto = dto,
            configHlc = configHlc,
            incomingSnapHlc = incomingSnapHlc,
            shouldReplaceSnapshot = shouldReplaceSnapshot,
            nowIso = nowIso,
        )
    } else {
        mergeExistingBoardEntity(
            existing = existing,
            adapterType = adapterType,
            sourceKey = sourceKey,
            sourceUrl = sourceUrl,
            dto = dto,
            configHlc = configHlc,
            incomingSnapHlc = incomingSnapHlc,
            shouldReplaceSnapshot = shouldReplaceSnapshot,
            nowIso = nowIso,
        )
    }

@Suppress("LongParameterList")
private fun buildNewBoardEntity(
    targetId: String,
    adapterType: String,
    sourceKey: String,
    sourceUrl: String,
    dto: SyncBoardDto,
    configHlc: String,
    incomingSnapHlc: String,
    shouldReplaceSnapshot: Boolean,
    nowIso: String,
): BoardEntity {
    val telemetry = boardIncomingTelemetry(dto)
    val snapshotFetchedAt =
        if (shouldReplaceSnapshot) {
            dto.snapshotFetchedAt?.trim()?.takeIf { it.isNotEmpty() } ?: nowIso
        } else {
            null
        }
    return BoardEntity(
        id = targetId,
        adapterType = adapterType,
        sourceKey = sourceKey,
        sourceUrl = sourceUrl,
        sourceConfigJson = dto.sourceConfigJson.trim().ifEmpty { "{}" },
        title = dto.title.trim().ifEmpty { sourceKey },
        orderMode = BoardOrderMode.fromWireValue(dto.orderMode).wireValue,
        pollInterval = dto.pollInterval.coerceAtLeast(1),
        isActive = dto.isActive,
        lastPolledAt = telemetry.lastPolledAt,
        lastPolledBy = telemetry.lastPolledBy,
        lastError = telemetry.lastError,
        lastErrorBy = telemetry.lastErrorBy,
        consecutiveFailures = telemetry.consecutiveFailures,
        snapshotFetchedAt = snapshotFetchedAt,
        snapshotHlc = if (shouldReplaceSnapshot) incomingSnapHlc else "",
        createdAt = dto.createdAt?.trim()?.takeIf { it.isNotEmpty() } ?: nowIso,
        updatedAt = dto.updatedAt?.trim()?.takeIf { it.isNotEmpty() } ?: nowIso,
        hlc = configHlc,
        isLocalDirty = false,
        isSnapshotDirty = false,
    )
}

@Suppress("LongParameterList")
private fun mergeExistingBoardEntity(
    existing: BoardEntity,
    adapterType: String,
    sourceKey: String,
    sourceUrl: String,
    dto: SyncBoardDto,
    configHlc: String,
    incomingSnapHlc: String,
    shouldReplaceSnapshot: Boolean,
    nowIso: String,
): BoardEntity {
    val configWins = shouldIncomingWinHlc(configHlc, existing.hlc, existing.isLocalDirty)
    val telemetry =
        mergeSameSourcePollTelemetry(
            existing = boardExistingTelemetry(existing),
            incoming = boardIncomingTelemetry(dto),
            configWins = configWins,
            existingIsActive = existing.isActive,
            incomingIsActive = dto.isActive,
        )
    val baseConfig =
        if (configWins) {
            mergeBoardConfigFields(
                existing = existing,
                sameSourceIdentity =
                    existing.adapterType == adapterType && existing.sourceKey == sourceKey,
                sourceUrl = sourceUrl,
                dto = dto,
                nowIso = nowIso,
            )
        } else {
            existing
        }
    val nextSnapFetchedAt =
        if (shouldReplaceSnapshot) {
            dto.snapshotFetchedAt?.trim()?.takeIf { it.isNotEmpty() } ?: nowIso
        } else {
            existing.snapshotFetchedAt
        }
    return baseConfig.copy(
        lastPolledAt = telemetry.lastPolledAt,
        lastPolledBy = telemetry.lastPolledBy,
        lastError = telemetry.lastError,
        lastErrorBy = telemetry.lastErrorBy,
        consecutiveFailures = telemetry.consecutiveFailures,
        snapshotFetchedAt = nextSnapFetchedAt,
        snapshotHlc = if (shouldReplaceSnapshot) incomingSnapHlc else existing.snapshotHlc,
        hlc = maxHlc(configHlc, existing.hlc),
        isSnapshotDirty = !shouldReplaceSnapshot && existing.isSnapshotDirty,
    )
}

private fun mergeBoardConfigFields(
    existing: BoardEntity,
    sameSourceIdentity: Boolean,
    sourceUrl: String,
    dto: SyncBoardDto,
    nowIso: String,
): BoardEntity {
    val nextSourceUrl = if (sameSourceIdentity) sourceUrl else existing.sourceUrl
    val nextConfigJson =
        if (sameSourceIdentity) {
            dto.sourceConfigJson.trim().ifEmpty { "{}" }
        } else {
            existing.sourceConfigJson
        }
    return existing.copy(
        sourceUrl = nextSourceUrl,
        sourceConfigJson = nextConfigJson,
        title = dto.title.trim().ifEmpty { existing.title },
        orderMode = BoardOrderMode.fromWireValue(dto.orderMode).wireValue,
        pollInterval = dto.pollInterval.coerceAtLeast(1),
        isActive = dto.isActive,
        updatedAt = dto.updatedAt?.trim()?.takeIf { it.isNotEmpty() } ?: nowIso,
        isLocalDirty = false,
    )
}

private fun mapIncomingBoardItems(
    boardId: String,
    incoming: List<SyncBoardItemDto>,
    defaultFetchedAt: String,
): List<BoardItemEntity> =
    incoming
        .asSequence()
        .filter { item ->
            item.externalId.isNotBlank() && item.title.isNotBlank() && isHttpOrHttpsUrl(item.url)
        }
        .sortedBy { it.rank.coerceAtLeast(1) }
        .distinctBy { it.externalId.trim() }
        .mapIndexed { idx, item ->
            BoardItemEntity(
                boardId = boardId,
                externalId = item.externalId.trim(),
                rank = idx + 1,
                title = item.title.trim(),
                url = item.url.trim(),
                discussionUrl = item.discussionUrl?.trim()?.takeIf(::isHttpOrHttpsUrl),
                author = item.author?.trim()?.takeIf { it.isNotEmpty() },
                domain = item.domain?.trim()?.takeIf { it.isNotEmpty() },
                publishedAt = item.publishedAt?.trim()?.takeIf { it.isNotEmpty() },
                score = item.score,
                commentCount = item.commentCount,
                summary = item.summary?.take(MAX_SQLITE_SUMMARY_CHARS),
                selfTextHtml = item.selfTextHtml?.take(MAX_SQLITE_HTML_CHARS),
                metadataJson = item.metadataJson.ifBlank { "{}" },
                fetchedAt = item.fetchedAt.trim().ifEmpty { defaultFetchedAt },
            )
        }
        .toList()

private suspend fun mergeBoardItemStatesInTx(
    txCtx: SyncTransactionContext,
    incoming: List<SyncBoardItemStateDto>,
    boardIdRemap: Map<String, String>,
) {
    val dao = txCtx.dao
    val knownBoardIds = dao.getAllBoards().mapTo(HashSet()) { it.id }
    if (knownBoardIds.isEmpty()) return
    val liveItemKeys = dao.getAllBoardItems().mapTo(HashSet()) { it.boardId to it.externalId }
    val existingByKey =
        dao.getAllBoardItemStates().associateByTo(HashMap()) { it.boardId to it.externalId }
    val cutoffInstant =
        Instant.ofEpochMilli(txCtx.nowMs).minus(BOARD_STATE_GRACE_HOURS, ChronoUnit.HOURS)
    val toUpsert = ArrayList<BoardItemStateEntity>()

    for (dto in incoming) {
        val merged =
            resolveMergedIncomingState(
                txCtx = txCtx,
                dto = dto,
                boardIdRemap = boardIdRemap,
                knownBoardIds = knownBoardIds,
                liveItemKeys = liveItemKeys,
                existingByKey = existingByKey,
                cutoffInstant = cutoffInstant,
            )
        if (merged != null) {
            existingByKey[merged.boardId to merged.externalId] = merged
            toUpsert.add(merged)
        }
    }
    if (toUpsert.isNotEmpty()) {
        dao.upsertBoardItemStates(toUpsert)
    }
}

@Suppress("LongParameterList")
private fun resolveMergedIncomingState(
    txCtx: SyncTransactionContext,
    dto: SyncBoardItemStateDto,
    boardIdRemap: Map<String, String>,
    knownBoardIds: Set<String>,
    liveItemKeys: Set<Pair<String, String>>,
    existingByKey: Map<Pair<String, String>, BoardItemStateEntity>,
    cutoffInstant: Instant,
): BoardItemStateEntity? {
    val rawBoardId = dto.boardId.trim()
    val boardId = boardIdRemap[rawBoardId] ?: rawBoardId
    val externalId = dto.externalId.trim()
    if (boardId.isEmpty() || externalId.isEmpty() || boardId !in knownBoardIds) return null

    val key = boardId to externalId
    val lastSeenIso =
        dto.lastSeenInSnapshotAt.trim().ifEmpty { dto.updatedAt.trim().ifEmpty { txCtx.nowIso } }
    val updatedIso = dto.updatedAt.trim().ifEmpty { lastSeenIso }
    if (key !in liveItemKeys && isExpiredBoardItemState(lastSeenIso, updatedIso, cutoffInstant)) {
        return null
    }
    val stateHlc = txCtx.resolveHlc(dto.hlc, updatedIso)
    return mergeSingleBoardItemState(
        boardId = boardId,
        externalId = externalId,
        dto = dto,
        existing = existingByKey[key],
        stateHlc = stateHlc,
        lastSeenIso = lastSeenIso,
        updatedIso = updatedIso,
        nowIso = txCtx.nowIso,
    )
}

private fun isExpiredBoardItemState(
    lastSeenIso: String,
    updatedIso: String,
    cutoffInstant: Instant,
): Boolean {
    val latest = newerIsoTimestamp(lastSeenIso, updatedIso)?.let(::parseIsoInstant) ?: return false
    return latest.isBefore(cutoffInstant)
}

@Suppress("LongParameterList")
private fun mergeSingleBoardItemState(
    boardId: String,
    externalId: String,
    dto: SyncBoardItemStateDto,
    existing: BoardItemStateEntity?,
    stateHlc: String,
    lastSeenIso: String,
    updatedIso: String,
    nowIso: String,
): BoardItemStateEntity? {
    val incomingSeen = dto.seenAt?.trim()?.takeIf { it.isNotEmpty() }
    val incomingDismissed = dto.dismissedAt?.trim()?.takeIf { it.isNotEmpty() }
    val mergedLastSeen = newerIsoTimestamp(existing?.lastSeenInSnapshotAt, lastSeenIso) ?: nowIso
    if (existing == null) {
        return BoardItemStateEntity(
            boardId = boardId,
            externalId = externalId,
            seenAt = incomingSeen,
            dismissedAt = incomingDismissed,
            lastSeenInSnapshotAt = mergedLastSeen,
            updatedAt = updatedIso,
            hlc = stateHlc,
            isLocalDirty = false,
        )
    }
    val cmp = if (existing.hlc.isBlank()) 1 else compareHlc(stateHlc, existing.hlc)
    return when {
        cmp > 0 ->
            BoardItemStateEntity(
                boardId = boardId,
                externalId = externalId,
                seenAt = incomingSeen,
                dismissedAt = incomingDismissed,
                lastSeenInSnapshotAt = mergedLastSeen,
                updatedAt = updatedIso,
                hlc = stateHlc,
                isLocalDirty = false,
            )
        cmp == 0 ->
            mergeEqualHlcBoardItemState(
                existing = existing,
                incomingSeen = incomingSeen,
                incomingDismissed = incomingDismissed,
                mergedLastSeen = mergedLastSeen,
                updatedIso = updatedIso,
            )
        mergedLastSeen != existing.lastSeenInSnapshotAt ->
            existing.copy(lastSeenInSnapshotAt = mergedLastSeen)
        else -> null
    }
}

private fun mergeEqualHlcBoardItemState(
    existing: BoardItemStateEntity,
    incomingSeen: String?,
    incomingDismissed: String?,
    mergedLastSeen: String,
    updatedIso: String,
): BoardItemStateEntity {
    val joinedSeen = newerIsoTimestamp(existing.seenAt, incomingSeen)
    val joinedDismissed = newerIsoTimestamp(existing.dismissedAt, incomingDismissed)
    val joinedUpdated = newerIsoTimestamp(existing.updatedAt, updatedIso) ?: updatedIso
    val matchesIncoming =
        sameOptionalTimestamp(joinedSeen, incomingSeen) &&
            sameOptionalTimestamp(joinedDismissed, incomingDismissed)
    return BoardItemStateEntity(
        boardId = existing.boardId,
        externalId = existing.externalId,
        seenAt = joinedSeen,
        dismissedAt = joinedDismissed,
        lastSeenInSnapshotAt = mergedLastSeen,
        updatedAt = joinedUpdated,
        hlc = existing.hlc,
        isLocalDirty = !matchesIncoming,
    )
}
