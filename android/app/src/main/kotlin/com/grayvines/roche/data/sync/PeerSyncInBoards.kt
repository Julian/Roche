package com.grayvines.roche.data.sync

import com.grayvines.roche.core.TOMBSTONE_TYPE_BOARD
import com.grayvines.roche.core.boardNaturalKey
import com.grayvines.roche.core.clampIncomingTimestampIso
import com.grayvines.roche.core.deterministicBoardId
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.maxHlc
import com.grayvines.roche.core.newerIsoTimestamp
import com.grayvines.roche.core.normalizePlainText
import com.grayvines.roche.core.normalizeTitleText
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.toSafeEpochMilli
import com.grayvines.roche.data.boards.BOARD_STATE_GRACE_HOURS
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
import com.grayvines.roche.model.BoardOrderMode
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Locale
import uniffi.roche_core_ffi.FfiBoardItemStateSnapshot
import uniffi.roche_core_ffi.FfiPollTelemetrySnapshot
import uniffi.roche_core_ffi.FfiValidatedBoardSource
import uniffi.roche_core_ffi.boardValidateSourceConfig
import uniffi.roche_core_ffi.crdtResolveMergedBoardItemState
import uniffi.roche_core_ffi.crdtResolveMergedPollTelemetry
import uniffi.roche_core_ffi.crdtTombstoneBeatsRecord
import uniffi.roche_core_ffi.hlcClampIncomingTimestampIso
import uniffi.roche_core_ffi.hlcCompare

internal suspend fun applyBoardTombstoneInTx(
    txCtx: SyncTransactionContext,
    rawKey: String,
    deletedAt: String,
    tombHlc: String,
) {
    val (canonKey, match) = resolveBoardTombstoneTarget(txCtx.dao, rawKey)
    if (match != null) {
        if (!crdtTombstoneBeatsRecord(tombHlc, match.hlc)) return
        txCtx.dao.deleteBoardById(match.id)
        txCtx.pullAppliedChanges?.recordDeletion(TOMBSTONE_TYPE_BOARD, match.id)
    }
    txCtx.upsertCleanTombstone(TOMBSTONE_TYPE_BOARD, canonKey, deletedAt, tombHlc)
}

private suspend fun resolveBoardTombstoneTarget(
    dao: RocheDao,
    rawKey: String,
): Pair<String, BoardEntity?> {
    val trimmed = rawKey.trim()
    val parts = trimmed.split('\u0000')
    return if (parts.size == 2) {
        val adapter = parts[0].trim().lowercase(Locale.ROOT)
        val sourceKey = parts[1].trim().lowercase(Locale.ROOT)
        val canonKey = boardNaturalKey(adapter, sourceKey)
        val match =
            dao.getBoardBySourceKey(adapter, sourceKey)
                ?: dao.getBoardById(deterministicBoardId(adapter, sourceKey))
        val recordKey = match?.let { boardNaturalKey(it.adapterType, it.sourceKey) } ?: canonKey
        recordKey to match
    } else {
        val match = dao.getBoardById(trimmed)
        val recordKey = match?.let { boardNaturalKey(it.adapterType, it.sourceKey) } ?: trimmed
        recordKey to match
    }
}

internal suspend fun mergeIncomingBoardsInTx(
    txCtx: SyncTransactionContext,
    response: PeerSyncResponseDto,
    validatedBoards: List<ValidatedIncomingBoard>? = null,
) {
    if (response.boards.isEmpty() && response.boardItemStates.isEmpty()) return
    val boardIdRemap = mergeBoardListInTx(txCtx, response.boards, validatedBoards)
    if (response.boardItemStates.isNotEmpty()) {
        mergeBoardItemStatesInTx(
            txCtx = txCtx,
            incoming = response.boardItemStates,
            boardIdRemap = boardIdRemap,
        )
    }
}

private data class PendingBoardSnapshot(
    val items: List<BoardItemEntity>,
    val fetchedAt: String,
)

private class BoardListMergeBatch(existingBoards: List<BoardEntity>) {
    val originalById: Map<String, BoardEntity> = existingBoards.associateBy { it.id }
    val existingById: MutableMap<String, BoardEntity> =
        existingBoards.associateByTo(HashMap()) { it.id }
    val existingByNatKey: MutableMap<String, BoardEntity> =
        existingBoards.associateByTo(HashMap()) { boardNaturalKey(it.adapterType, it.sourceKey) }
    val remap: MutableMap<String, String> = HashMap()
    val touchedBoardIds: MutableSet<String> = LinkedHashSet()
    val pendingSnapshots: MutableMap<String, PendingBoardSnapshot> = LinkedHashMap()

    fun recordMergedBoard(
        targetId: String,
        mergedBoard: BoardEntity,
        shouldReplaceSnapshot: Boolean,
        snapshotItems: List<SyncBoardItemDto>?,
        txCtx: SyncTransactionContext,
    ) {
        existingById[targetId] = mergedBoard
        existingByNatKey[boardNaturalKey(mergedBoard.adapterType, mergedBoard.sourceKey)] =
            mergedBoard
        touchedBoardIds.add(targetId)
        if (shouldReplaceSnapshot && snapshotItems != null) {
            val fetchedAt =
                mergedBoard.snapshotFetchedAt?.takeIf { it.isNotBlank() } ?: txCtx.nowIso
            val itemEntities =
                mapIncomingBoardItems(targetId, snapshotItems, fetchedAt, txCtx.nowMs)
            pendingSnapshots[targetId] = PendingBoardSnapshot(itemEntities, fetchedAt)
        }
    }
}

private suspend fun mergeBoardListInTx(
    txCtx: SyncTransactionContext,
    incoming: List<SyncBoardDto>,
    validatedBoards: List<ValidatedIncomingBoard>?,
): Map<String, String> {
    if (incoming.isEmpty()) return emptyMap()
    val effectiveValidated =
        validatedBoards
            ?: incoming.mapNotNull { dto ->
                boardValidateSourceConfig(
                        adapterType = dto.adapterType,
                        sourceKey = dto.sourceKey,
                        sourceUrl = dto.sourceUrl,
                        sourceConfigJson = dto.sourceConfigJson,
                    )
                    ?.let { validated -> ValidatedIncomingBoard(dto = dto, validated = validated) }
            }
    return if (effectiveValidated.isEmpty()) {
        emptyMap()
    } else {
        val batch = BoardListMergeBatch(txCtx.dao.getAllBoards())
        for (entry in effectiveValidated) {
            mergeSingleIncomingBoardInTx(txCtx, entry.dto, entry.validated, batch)
        }
        val (boardsToInsert, boardsToUpdate) =
            partitionChangedRows(batch.touchedBoardIds, batch.originalById, batch.existingById)
        flushBoardsBatch(txCtx.dao, boardsToInsert, boardsToUpdate)
        for ((boardId, snapshot) in batch.pendingSnapshots) {
            txCtx.dao.replaceBoardItemsDirect(boardId, snapshot.items, snapshot.fetchedAt)
        }
        batch.remap
    }
}

private data class BoardMergeInput(
    val targetId: String,
    val validated: FfiValidatedBoardSource,
    val dto: SyncBoardDto,
    val configHlc: String,
    val incomingSnapHlc: String,
    val shouldReplaceSnapshot: Boolean,
    val safeCreatedAt: String,
    val safeUpdatedAt: String,
    val safeSnapshotFetchedAt: String?,
    val nowIso: String,
    val nowMs: Long,
)

private suspend fun mergeSingleIncomingBoardInTx(
    txCtx: SyncTransactionContext,
    dto: SyncBoardDto,
    validated: FfiValidatedBoardSource,
    batch: BoardListMergeBatch,
) {
    val natKey = boardNaturalKey(validated.adapterType, validated.sourceKey)
    val detId = validated.deterministicBoardId
    val rawId = dto.id.trim()
    val configHlc =
        txCtx.resolveHlc(
            dto.hlc,
            hlcClampIncomingTimestampIso(dto.updatedAt ?: dto.createdAt, txCtx.nowMs),
        )
    val boardKeys = listOf(natKey, detId, rawId).filter { it.isNotEmpty() }.distinct()
    if (txCtx.isSuppressedByAnyTombstone(TOMBSTONE_TYPE_BOARD, boardKeys, configHlc)) {
        return
    }

    val existing =
        batch.existingByNatKey[natKey]
            ?: batch.existingById[detId]
            ?: rawId.takeIf { it.isNotEmpty() }?.let { batch.existingById[it] }
    val targetId = existing?.id ?: detId
    recordBoardIdRemaps(batch.remap, rawId, detId, targetId)

    val mergeInput =
        buildBoardMergeInput(
            txCtx = txCtx,
            targetId = targetId,
            validated = validated,
            dto = dto,
            existing = existing,
            configHlc = configHlc,
            pendingSnapshotItemCount = batch.pendingSnapshots[targetId]?.items?.size,
        )
    val mergedBoard = buildMergedBoardEntity(existing, mergeInput)
    if (isUserVisibleBoardChange(existing, mergedBoard, mergeInput.shouldReplaceSnapshot)) {
        txCtx.pullAppliedChanges?.recordBoard(targetId)
    }
    batch.recordMergedBoard(
        targetId = targetId,
        mergedBoard = mergedBoard,
        shouldReplaceSnapshot = mergeInput.shouldReplaceSnapshot,
        snapshotItems = dto.snapshotItems,
        txCtx = txCtx,
    )
}

private suspend fun buildBoardMergeInput(
    txCtx: SyncTransactionContext,
    targetId: String,
    validated: FfiValidatedBoardSource,
    dto: SyncBoardDto,
    existing: BoardEntity?,
    configHlc: String,
    pendingSnapshotItemCount: Int? = null,
): BoardMergeInput {
    val safeCreatedAt = hlcClampIncomingTimestampIso(dto.createdAt, txCtx.nowMs) ?: txCtx.nowIso
    val safeUpdatedAt = hlcClampIncomingTimestampIso(dto.updatedAt, txCtx.nowMs) ?: txCtx.nowIso
    val safeSnapshotFetchedAt = hlcClampIncomingTimestampIso(dto.snapshotFetchedAt, txCtx.nowMs)
    val incomingSnapHlc =
        dto.snapshotHlc
            .trim()
            .takeIf { it.isNotEmpty() }
            ?.let { raw -> txCtx.resolveHlc(raw, safeSnapshotFetchedAt ?: txCtx.nowIso) }
            .orEmpty()
    val shouldReplaceSnapshot =
        shouldReplaceBoardSnapshot(
            dao = txCtx.dao,
            targetId = targetId,
            existing = existing,
            incomingItems = dto.snapshotItems,
            incomingSnapHlc = incomingSnapHlc,
            pendingSnapshotItemCount = pendingSnapshotItemCount,
        )
    return BoardMergeInput(
        targetId = targetId,
        validated = validated,
        dto = dto,
        configHlc = configHlc,
        incomingSnapHlc = incomingSnapHlc,
        shouldReplaceSnapshot = shouldReplaceSnapshot,
        safeCreatedAt = safeCreatedAt,
        safeUpdatedAt = safeUpdatedAt,
        safeSnapshotFetchedAt = safeSnapshotFetchedAt,
        nowIso = txCtx.nowIso,
        nowMs = txCtx.nowMs,
    )
}

private fun recordBoardIdRemaps(
    remap: MutableMap<String, String>,
    rawId: String,
    detId: String,
    targetId: String,
) {
    if (rawId.isNotEmpty() && rawId != targetId) {
        remap[rawId] = targetId
    }
    if (detId != targetId) {
        remap[detId] = targetId
    }
}

private suspend fun shouldReplaceBoardSnapshot(
    dao: RocheDao,
    targetId: String,
    existing: BoardEntity?,
    incomingItems: List<SyncBoardItemDto>?,
    incomingSnapHlc: String,
    pendingSnapshotItemCount: Int? = null,
): Boolean {
    if (incomingItems == null || incomingSnapHlc.isEmpty()) return false
    val existingSnapHlc = existing?.snapshotHlc.orEmpty()
    if (existingSnapHlc.isBlank()) return true
    val cmp = hlcCompare(incomingSnapHlc, existingSnapHlc)
    val existingCount =
        pendingSnapshotItemCount ?: if (cmp == 0) dao.countBoardItems(targetId) else 1
    return cmp > 0 || cmp == 0 && existingCount == 0
}

private fun boardIncomingTelemetryFfi(dto: SyncBoardDto): FfiPollTelemetrySnapshot =
    FfiPollTelemetrySnapshot(
        lastPolledAt = dto.lastPolledAt,
        lastPolledBy = dto.lastPolledBy,
        lastError = dto.lastError,
        lastErrorBy = dto.lastErrorBy,
        consecutiveFailures = dto.consecutiveFailures,
    )

private fun boardExistingTelemetryFfi(existing: BoardEntity): FfiPollTelemetrySnapshot =
    FfiPollTelemetrySnapshot(
        lastPolledAt = existing.lastPolledAt,
        lastPolledBy = existing.lastPolledBy,
        lastError = existing.lastError,
        lastErrorBy = existing.lastErrorBy,
        consecutiveFailures = existing.consecutiveFailures,
    )

private fun buildMergedBoardEntity(existing: BoardEntity?, input: BoardMergeInput): BoardEntity =
    if (existing == null) {
        buildNewBoardEntity(input)
    } else {
        mergeExistingBoardEntity(existing, input)
    }

private fun buildNewBoardEntity(input: BoardMergeInput): BoardEntity {
    val dto = input.dto
    val validated = input.validated
    val telemetry =
        normalizePollTelemetry(
            lastPolledAt = hlcClampIncomingTimestampIso(dto.lastPolledAt, input.nowMs),
            lastPolledBy = dto.lastPolledBy,
            lastError = dto.lastError,
            lastErrorBy = dto.lastErrorBy,
            consecutiveFailures = dto.consecutiveFailures,
        )
    val snapshotFetchedAt =
        if (input.shouldReplaceSnapshot) {
            input.safeSnapshotFetchedAt ?: input.nowIso
        } else {
            null
        }
    return BoardEntity(
        id = input.targetId,
        adapterType = validated.adapterType,
        sourceKey = validated.sourceKey,
        sourceUrl = validated.sourceUrl,
        sourceConfigJson = validated.sourceConfigJson,
        title = normalizePlainText(dto.title).ifEmpty { validated.defaultTitle },
        orderMode = BoardOrderMode.fromWireValue(dto.orderMode).wireValue,
        pollInterval = dto.pollInterval.coerceAtLeast(1),
        isActive = dto.isActive,
        lastPolledAt = telemetry.lastPolledAt,
        lastPolledBy = telemetry.lastPolledBy,
        lastError = telemetry.lastError,
        lastErrorBy = telemetry.lastErrorBy,
        consecutiveFailures = telemetry.consecutiveFailures,
        snapshotFetchedAt = snapshotFetchedAt,
        snapshotHlc = if (input.shouldReplaceSnapshot) input.incomingSnapHlc else "",
        createdAt = input.safeCreatedAt,
        updatedAt = input.safeUpdatedAt,
        hlc = input.configHlc,
        isLocalDirty = false,
        isSnapshotDirty = false,
    )
}

private fun mergeExistingBoardEntity(existing: BoardEntity, input: BoardMergeInput): BoardEntity {
    val dto = input.dto
    val validated = input.validated
    val configWins = shouldIncomingWinHlc(input.configHlc, existing.hlc, existing.isLocalDirty)
    val unarchived = !existing.isActive && dto.isActive
    val telemetry =
        crdtResolveMergedPollTelemetry(
            existing = boardExistingTelemetryFfi(existing),
            incoming = boardIncomingTelemetryFfi(dto),
            nowMs = input.nowMs,
            configWins = configWins,
            urlChanged = false,
            unarchived = unarchived,
        )
    val baseConfig =
        if (configWins) {
            mergeBoardConfigFields(
                existing = existing,
                sameSourceIdentity =
                    existing.adapterType == validated.adapterType &&
                        existing.sourceKey == validated.sourceKey,
                validated = validated,
                dto = dto,
                safeUpdatedAt = input.safeUpdatedAt,
            )
        } else {
            existing
        }
    val nextSnapFetchedAt =
        if (input.shouldReplaceSnapshot) {
            input.safeSnapshotFetchedAt ?: input.nowIso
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
        snapshotHlc =
            if (input.shouldReplaceSnapshot) input.incomingSnapHlc else existing.snapshotHlc,
        hlc = maxHlc(input.configHlc, existing.hlc),
        isSnapshotDirty = !input.shouldReplaceSnapshot && existing.isSnapshotDirty,
    )
}

private fun mergeBoardConfigFields(
    existing: BoardEntity,
    sameSourceIdentity: Boolean,
    validated: FfiValidatedBoardSource,
    dto: SyncBoardDto,
    safeUpdatedAt: String,
): BoardEntity {
    val nextSourceUrl = if (sameSourceIdentity) validated.sourceUrl else existing.sourceUrl
    val nextConfigJson =
        if (sameSourceIdentity) validated.sourceConfigJson else existing.sourceConfigJson
    return existing.copy(
        sourceUrl = nextSourceUrl,
        sourceConfigJson = nextConfigJson,
        title = normalizePlainText(dto.title).ifEmpty { existing.title },
        orderMode = BoardOrderMode.fromWireValue(dto.orderMode).wireValue,
        pollInterval = dto.pollInterval.coerceAtLeast(1),
        isActive = dto.isActive,
        updatedAt = safeUpdatedAt,
        isLocalDirty = false,
    )
}

internal fun mapIncomingBoardItems(
    boardId: String,
    incoming: List<SyncBoardItemDto>,
    defaultFetchedAt: String,
    nowMs: Long,
): List<BoardItemEntity> =
    incoming
        .asSequence()
        .filter { item ->
            item.externalId.isNotBlank() && item.title.isNotBlank() && isSyncablePublicUrl(item.url)
        }
        .distinctBy { it.externalId.trim() }
        .mapIndexed { idx, item ->
            val effectiveRank = if (item.rank >= 1) item.rank else idx + 1
            val safePublishedAt = hlcClampIncomingTimestampIso(item.publishedAt, nowMs)
            val safeFetchedAt =
                hlcClampIncomingTimestampIso(item.fetchedAt, nowMs) ?: defaultFetchedAt
            BoardItemEntity(
                boardId = boardId,
                externalId = item.externalId.trim(),
                rank = effectiveRank,
                title = normalizeTitleText(item.title).ifEmpty { item.title.trim() },
                url = item.url.trim(),
                discussionUrl = item.discussionUrl?.trim()?.takeIf(::isSyncablePublicUrl),
                author = item.author?.let(::normalizePlainText)?.takeIf { it.isNotEmpty() },
                domain = item.domain?.trim()?.takeIf { it.isNotEmpty() },
                publishedAt = safePublishedAt,
                score = item.score,
                commentCount = item.commentCount,
                summary =
                    item.summary
                        ?.let(::normalizePlainText)
                        ?.takeIf { it.isNotEmpty() }
                        ?.take(MAX_SQLITE_SUMMARY_CHARS),
                selfTextHtml = item.selfTextHtml?.take(MAX_SQLITE_HTML_CHARS),
                metadataJson = item.metadataJson.ifBlank { "{}" },
                fetchedAt = safeFetchedAt,
            )
        }
        .toList()

private data class ScopedBoardStateCache(
    val knownBoardIds: Set<String>,
    val liveItemKeys: Set<Pair<String, String>>,
    val originalByKey: Map<Pair<String, String>, BoardItemStateEntity>,
    val workingByKey: MutableMap<Pair<String, String>, BoardItemStateEntity>,
)

private suspend fun loadScopedBoardStateCache(
    dao: RocheDao,
    incoming: List<SyncBoardItemStateDto>,
    boardIdRemap: Map<String, String>,
): ScopedBoardStateCache {
    val candidateBoardIds =
        incoming
            .mapNotNull { dto ->
                val rawBoardId = dto.boardId.trim()
                (boardIdRemap[rawBoardId] ?: rawBoardId).takeIf { it.isNotEmpty() }
            }
            .distinct()
    val knownBoardIds = HashSet<String>(candidateBoardIds.size)
    for (chunk in candidateBoardIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (board in dao.getBoardsByIds(chunk)) {
            knownBoardIds.add(board.id)
        }
    }
    val liveItemKeys = HashSet<Pair<String, String>>()
    val originalByKey = HashMap<Pair<String, String>, BoardItemStateEntity>()
    for (chunk in knownBoardIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (item in dao.getBoardItemsByBoardIds(chunk)) {
            liveItemKeys.add(item.boardId to item.externalId)
        }
        for (state in dao.getBoardItemStatesByBoardIds(chunk)) {
            originalByKey[state.boardId to state.externalId] = state
        }
    }
    return ScopedBoardStateCache(
        knownBoardIds = knownBoardIds,
        liveItemKeys = liveItemKeys,
        originalByKey = originalByKey,
        workingByKey = HashMap(originalByKey),
    )
}

private suspend fun mergeBoardItemStatesInTx(
    txCtx: SyncTransactionContext,
    incoming: List<SyncBoardItemStateDto>,
    boardIdRemap: Map<String, String>,
) {
    val dao = txCtx.dao
    val cache = loadScopedBoardStateCache(dao, incoming, boardIdRemap)
    if (cache.knownBoardIds.isEmpty()) return
    val cutoffInstant =
        Instant.ofEpochMilli(txCtx.nowMs).minus(BOARD_STATE_GRACE_HOURS, ChronoUnit.HOURS)
    val touchedKeys = LinkedHashSet<Pair<String, String>>()

    for (dto in incoming) {
        val merged =
            resolveMergedIncomingState(
                txCtx = txCtx,
                dto = dto,
                boardIdRemap = boardIdRemap,
                knownBoardIds = cache.knownBoardIds,
                liveItemKeys = cache.liveItemKeys,
                existingByKey = cache.workingByKey,
                cutoffInstant = cutoffInstant,
            )
        if (merged != null) {
            val key = merged.boardId to merged.externalId
            if (merged != cache.workingByKey[key]) {
                cache.workingByKey[key] = merged
                touchedKeys.add(key)
            }
        }
    }
    flushBoardItemStateChanges(
        dao = dao,
        touchedKeys = touchedKeys,
        originalByKey = cache.originalByKey,
        workingByKey = cache.workingByKey,
        appliedChanges = txCtx.pullAppliedChanges,
    )
}

private suspend fun flushBoardItemStateChanges(
    dao: RocheDao,
    touchedKeys: Set<Pair<String, String>>,
    originalByKey: Map<Pair<String, String>, BoardItemStateEntity>,
    workingByKey: Map<Pair<String, String>, BoardItemStateEntity>,
    appliedChanges: SyncPullAppliedChanges?,
) {
    if (touchedKeys.isEmpty()) return
    val (toInsert, toUpdate) = partitionChangedRows(touchedKeys, originalByKey, workingByKey)
    for (chunk in toInsert.chunked(SYNC_BIND_CHUNK_SIZE)) {
        dao.upsertBoardItemStates(chunk)
    }
    for (chunk in toUpdate.chunked(SYNC_BIND_CHUNK_SIZE)) {
        dao.updateBoardItemStates(chunk)
    }
    appliedChanges?.let { applied ->
        for (row in toInsert) {
            applied.recordBoardItemState(row.boardId, row.externalId)
        }
        for (row in toUpdate) {
            val prev = originalByKey[row.boardId to row.externalId]
            if (isUserVisibleBoardItemStateChange(prev, row)) {
                applied.recordBoardItemState(row.boardId, row.externalId)
            }
        }
    }
}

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
    val nowInstant = Instant.ofEpochMilli(txCtx.nowMs)
    val rawLastSeen =
        dto.lastSeenInSnapshotAt.trim().ifEmpty { dto.updatedAt.trim().ifEmpty { txCtx.nowIso } }
    val rawUpdated = dto.updatedAt.trim().ifEmpty { rawLastSeen }
    val lastSeenIso = clampIncomingTimestampIso(rawLastSeen, nowInstant) ?: txCtx.nowIso
    val updatedIso = clampIncomingTimestampIso(rawUpdated, nowInstant) ?: lastSeenIso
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
        nowInstant = nowInstant,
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

/** Pure value representation of a board item's user interaction state for CRDT merging. */
internal data class BoardItemStateSnapshot(
    val seenAt: String?,
    val dismissedAt: String?,
    val lastSeenInSnapshotAt: String,
    val updatedAt: String,
    val hlc: String,
)

/**
 * Pure CRDT LWW + equal-HLC commutative join for `board_item_states`, delegating to
 * `roche_core::crdt::resolve_merged_board_item_state_iso`.
 */
internal fun resolveMergedBoardItemState(
    existing: BoardItemStateSnapshot?,
    incoming: BoardItemStateSnapshot,
    nowInstant: Instant,
): BoardItemStateSnapshot =
    crdtResolveMergedBoardItemState(
            existing = existing?.toFfi(),
            incoming = incoming.toFfi(),
            nowMs = nowInstant.toSafeEpochMilli(),
        )
        .toDomain()

private fun BoardItemStateSnapshot.toFfi(): FfiBoardItemStateSnapshot =
    FfiBoardItemStateSnapshot(
        seenAt = seenAt,
        dismissedAt = dismissedAt,
        lastSeenInSnapshotAt = lastSeenInSnapshotAt,
        updatedAt = updatedAt,
        hlc = hlc,
    )

private fun FfiBoardItemStateSnapshot.toDomain(): BoardItemStateSnapshot =
    BoardItemStateSnapshot(
        seenAt = seenAt,
        dismissedAt = dismissedAt,
        lastSeenInSnapshotAt = lastSeenInSnapshotAt,
        updatedAt = updatedAt,
        hlc = hlc,
    )

private fun mergeSingleBoardItemState(
    boardId: String,
    externalId: String,
    dto: SyncBoardItemStateDto,
    existing: BoardItemStateEntity?,
    stateHlc: String,
    lastSeenIso: String,
    updatedIso: String,
    nowInstant: Instant,
): BoardItemStateEntity? {
    val existingSnap = existing?.let {
        BoardItemStateSnapshot(
            seenAt = it.seenAt,
            dismissedAt = it.dismissedAt,
            lastSeenInSnapshotAt = it.lastSeenInSnapshotAt,
            updatedAt = it.updatedAt,
            hlc = it.hlc,
        )
    }
    val clampedSeen = clampIncomingTimestampIso(dto.seenAt, nowInstant)
    val clampedDismissed = clampIncomingTimestampIso(dto.dismissedAt, nowInstant)
    val incomingSnap =
        BoardItemStateSnapshot(
            seenAt = clampedSeen,
            dismissedAt = clampedDismissed,
            lastSeenInSnapshotAt = lastSeenIso,
            updatedAt = updatedIso,
            hlc = stateHlc,
        )
    val merged = resolveMergedBoardItemState(existingSnap, incomingSnap, nowInstant)
    if (existing == null) {
        return merged.toEntity(boardId, externalId, isLocalDirty = false)
    }
    val cmp = hlcCompare(stateHlc, existing.hlc)
    return when {
        cmp > 0 -> merged.toEntity(boardId, externalId, isLocalDirty = false)
        cmp == 0 ->
            equalHlcBoardItemStateEntity(
                boardId = boardId,
                externalId = externalId,
                merged = merged,
                clampedSeen = clampedSeen,
                clampedDismissed = clampedDismissed,
            )
        !sameOptionalTimestamp(merged.lastSeenInSnapshotAt, existing.lastSeenInSnapshotAt) ->
            existing.copy(lastSeenInSnapshotAt = merged.lastSeenInSnapshotAt)
        else -> null
    }
}

private fun equalHlcBoardItemStateEntity(
    boardId: String,
    externalId: String,
    merged: BoardItemStateSnapshot,
    clampedSeen: String?,
    clampedDismissed: String?,
): BoardItemStateEntity {
    val matchesIncoming =
        sameOptionalTimestamp(merged.seenAt, clampedSeen) &&
            sameOptionalTimestamp(merged.dismissedAt, clampedDismissed)
    return merged.toEntity(boardId, externalId, isLocalDirty = !matchesIncoming)
}

private fun BoardItemStateSnapshot.toEntity(
    boardId: String,
    externalId: String,
    isLocalDirty: Boolean,
): BoardItemStateEntity =
    BoardItemStateEntity(
        boardId = boardId,
        externalId = externalId,
        seenAt = seenAt,
        dismissedAt = dismissedAt,
        lastSeenInSnapshotAt = lastSeenInSnapshotAt,
        updatedAt = updatedAt,
        hlc = hlc,
        isLocalDirty = isLocalDirty,
    )
