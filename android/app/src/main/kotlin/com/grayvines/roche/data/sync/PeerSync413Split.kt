package com.grayvines.roche.data.sync

import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.ProblemDetailsException
import com.grayvines.roche.data.remote.SyncEntryRecordDto

private const val MAX_IN_MEMORY_413_ATTEMPTS = 32
private const val HALF_SHRINK_RATIO = 0.5
private const val MIN_DIRECT_SHRINK_RATIO = 0.05
private const val MAX_WIRE_MERGE_PASSES = 16
private const val WIRE_ENTRY_BASE_BYTES = 512
private const val WIRE_MEMBERSHIP_EST_BYTES = 128
private const val WIRE_GENERATOR_EST_BYTES = 128
private const val WIRE_LOG_BASE_BYTES = 192
private const val WIRE_COMPARISON_BASE_BYTES = 192
private const val WIRE_COMPARISON_ID_OVERHEAD = 4
private const val WIRE_TOMBSTONE_BASE_BYTES = 128
private const val WIRE_BOARD_BASE_BYTES = 256
private const val WIRE_BOARD_ITEM_STATE_EST_BYTES = 160
private const val WIRE_ESCAPE_FACTOR = 2

internal data class InMemoryEntrySplitResult(
    val request: PeerSyncRequestDto,
    val hitCountCap: Boolean,
)

internal fun has413SplittablePayload(request: PeerSyncRequestDto): Boolean =
    listOf(
            request.entries,
            request.collectionEntries,
            request.collectionGenerators,
            request.consumptionLog,
            request.comparisons,
            request.tombstones,
            request.boards,
            request.boardItemStates,
            request.feedLinks,
            request.entryLinks,
            request.rebroadcastLinks,
            request.rebroadcastCues,
        )
        .any { it.isNotEmpty() }

internal fun estimateWireEntryBytes(dto: SyncEntryRecordDto): Int {
    val creatorChars = dto.creators.sumOf { it.length.toLong() }
    val identChars = dto.identifiers.sumOf { (it.scheme.length + it.value.length).toLong() }
    val content = dto.content
    val chars =
        dto.title.length.toLong() +
            (dto.url?.length ?: 0) +
            creatorChars +
            (dto.summary?.length ?: 0) +
            (dto.thumbnailUrl?.length ?: 0) +
            (dto.metadata?.toString()?.length ?: 0) +
            identChars +
            (content?.contentHtml?.length ?: 0) +
            (content?.audioUrl?.length ?: 0) +
            (content?.videoUrl?.length ?: 0)
    return (WIRE_ENTRY_BASE_BYTES + chars * WIRE_ESCAPE_FACTOR)
        .coerceAtMost(Int.MAX_VALUE.toLong())
        .toInt()
}

private enum class NonEntrySliceKind {
    COLLECTION_ENTRIES,
    COLLECTION_GENERATORS,
    CONSUMPTION_LOG,
    COMPARISONS,
    TOMBSTONES,
    BOARDS,
    BOARD_ITEM_STATES,
    FEED_LINKS,
    ENTRY_LINKS,
    REBROADCAST_LINKS,
    REBROADCAST_CUES,
}

private fun nonEntrySliceSize(request: PeerSyncRequestDto, kind: NonEntrySliceKind): Int =
    when (kind) {
        NonEntrySliceKind.COLLECTION_ENTRIES -> request.collectionEntries.size
        NonEntrySliceKind.COLLECTION_GENERATORS -> request.collectionGenerators.size
        NonEntrySliceKind.CONSUMPTION_LOG -> request.consumptionLog.size
        NonEntrySliceKind.COMPARISONS -> request.comparisons.size
        NonEntrySliceKind.TOMBSTONES -> request.tombstones.size
        NonEntrySliceKind.BOARDS -> request.boards.size
        NonEntrySliceKind.BOARD_ITEM_STATES -> request.boardItemStates.size
        NonEntrySliceKind.FEED_LINKS -> request.feedLinks.size
        NonEntrySliceKind.ENTRY_LINKS -> request.entryLinks.size
        NonEntrySliceKind.REBROADCAST_LINKS -> request.rebroadcastLinks.size
        NonEntrySliceKind.REBROADCAST_CUES -> request.rebroadcastCues.size
    }

private fun estimateNonEntrySliceKindBytes(
    request: PeerSyncRequestDto,
    kind: NonEntrySliceKind,
): Long =
    when (kind) {
        NonEntrySliceKind.COLLECTION_ENTRIES ->
            request.collectionEntries.size.toLong() * WIRE_MEMBERSHIP_EST_BYTES
        NonEntrySliceKind.COLLECTION_GENERATORS ->
            request.collectionGenerators.size.toLong() * WIRE_GENERATOR_EST_BYTES
        NonEntrySliceKind.CONSUMPTION_LOG ->
            request.consumptionLog.sumOf { log ->
                WIRE_LOG_BASE_BYTES + (log.notes?.length ?: 0).toLong() * WIRE_ESCAPE_FACTOR
            }
        NonEntrySliceKind.COMPARISONS ->
            request.comparisons.sumOf { comp ->
                val idBytes =
                    comp.ordering.sumOf { tier ->
                        tier.sumOf { id -> (id.length + WIRE_COMPARISON_ID_OVERHEAD).toLong() }
                    }
                WIRE_COMPARISON_BASE_BYTES + idBytes
            }
        NonEntrySliceKind.TOMBSTONES ->
            request.tombstones.sumOf { tomb ->
                WIRE_TOMBSTONE_BASE_BYTES + tomb.naturalKey.length.toLong() * WIRE_ESCAPE_FACTOR
            }
        NonEntrySliceKind.BOARDS ->
            request.boards.sumOf { board ->
                val chars =
                    board.title.length.toLong() +
                        board.sourceUrl.length +
                        board.sourceConfigJson.length
                WIRE_BOARD_BASE_BYTES + chars * WIRE_ESCAPE_FACTOR
            }
        NonEntrySliceKind.BOARD_ITEM_STATES ->
            request.boardItemStates.size.toLong() * WIRE_BOARD_ITEM_STATE_EST_BYTES
        NonEntrySliceKind.FEED_LINKS -> request.feedLinks.size.toLong() * FEED_LINK_JSON_EST_BYTES
        NonEntrySliceKind.ENTRY_LINKS ->
            request.entryLinks.size.toLong() * ENTRY_LINK_JSON_EST_BYTES
        NonEntrySliceKind.REBROADCAST_LINKS ->
            request.rebroadcastLinks.sumOf { link ->
                estimateRebroadcastLinkWireBytes(
                    link.reasonsJson,
                    link.updateReasonsJson,
                    WIRE_ESCAPE_FACTOR.toLong(),
                )
            }
        NonEntrySliceKind.REBROADCAST_CUES ->
            request.rebroadcastCues.sumOf { cue ->
                estimateRebroadcastCueWireBytes(
                    cue.cuesJson,
                    cue.updateReasonsJson,
                    cue.originalAirHint,
                    WIRE_ESCAPE_FACTOR.toLong(),
                )
            }
    }

internal fun estimateNonEntrySlicesBytes(request: PeerSyncRequestDto): Int =
    NonEntrySliceKind.entries
        .sumOf { estimateNonEntrySliceKindBytes(request, it) }
        .coerceAtMost(Int.MAX_VALUE.toLong())
        .toInt()

internal fun splitEntriesInMemoryFor413(
    request: PeerSyncRequestDto,
    targetPayloadBytes: Int,
    hasServerMaxBytes: Boolean,
): InMemoryEntrySplitResult {
    val totalEntries = request.entries.size
    val halfCap = (totalEntries / 2).coerceAtLeast(1)
    val initialCap = if (hasServerMaxBytes) (totalEntries - 1).coerceAtLeast(1) else halfCap
    val nonEntryBytes = estimateNonEntrySlicesBytes(request)
    val entryBudget = (targetPayloadBytes - nonEntryBytes).coerceAtLeast(1)
    val rawKeep = packWireEntriesPrefix(request.entries, entryBudget, initialCap)
    val hitCountCap = !hasServerMaxBytes && rawKeep.size >= halfCap || rawKeep.size >= initialCap
    val boundedKeep =
        if (hasServerMaxBytes && rawKeep.size >= initialCap && rawKeep.size > halfCap) {
            ArrayList(rawKeep.subList(0, halfCap))
        } else {
            rawKeep
        }
    val safeKeep = dropWireStubsWithDroppedTargets(request.entries, boundedKeep)
    val subsetRequest = buildSubsetEntryRequest(request, safeKeep)
    return InMemoryEntrySplitResult(request = subsetRequest, hitCountCap = hitCountCap)
}

internal fun splitNonEntrySlicesFor413Retry(
    request: PeerSyncRequestDto,
    targetPayloadBytes: Int = MAX_PEER_SYNC_PAYLOAD_BYTES,
    hasServerMaxBytes: Boolean = false,
): PeerSyncRequestDto? {
    val nonEmptyKinds = NonEntrySliceKind.entries.filter { nonEntrySliceSize(request, it) > 0 }
    if (nonEmptyKinds.isEmpty()) return null
    val hasSplittableSlice = nonEmptyKinds.any { nonEntrySliceSize(request, it) > 1 }
    return when {
        hasSplittableSlice -> {
            val ratio = computeNonEntryShrinkRatio(request, targetPayloadBytes, hasServerMaxBytes)
            shrinkNonEntrySlices(request, ratio)
        }
        nonEmptyKinds.size > 1 -> {
            val heaviest = nonEmptyKinds.maxBy { kind ->
                estimateNonEntrySliceKindBytes(request, kind)
            }
            dropSingleNonEntrySlice(request, heaviest)
        }
        else -> {
            stripNonEntrySlicesKeepEntries(request.copy(entries = emptyList()))
        }
    }
}

private fun computeNonEntryShrinkRatio(
    request: PeerSyncRequestDto,
    targetPayloadBytes: Int,
    hasServerMaxBytes: Boolean,
): Double {
    if (!hasServerMaxBytes) return HALF_SHRINK_RATIO
    val estimated = estimateNonEntrySlicesBytes(request)
    if (estimated <= targetPayloadBytes || estimated <= 0) return HALF_SHRINK_RATIO
    return (targetPayloadBytes.toDouble() / estimated.toDouble()).coerceIn(
        MIN_DIRECT_SHRINK_RATIO,
        HALF_SHRINK_RATIO,
    )
}

private fun shrinkNonEntrySlices(
    request: PeerSyncRequestDto,
    ratio: Double,
): PeerSyncRequestDto {
    val nextBoards = shrinkListIfPlural(request.boards, ratio).map { it.copy(snapshotItems = null) }
    val droppedBoardIds =
        request.boards.mapTo(HashSet()) { it.id } - nextBoards.mapTo(HashSet()) { it.id }
    val filteredBoardStates =
        if (droppedBoardIds.isEmpty()) {
            request.boardItemStates
        } else {
            request.boardItemStates.filter { it.boardId !in droppedBoardIds }
        }
    return request.copy(
        entries = emptyList(),
        collectionEntries = shrinkListIfPlural(request.collectionEntries, ratio),
        collectionGenerators = shrinkListIfPlural(request.collectionGenerators, ratio),
        consumptionLog = shrinkListIfPlural(request.consumptionLog, ratio),
        comparisons = shrinkListIfPlural(request.comparisons, ratio),
        tombstones = shrinkListIfPlural(request.tombstones, ratio),
        boards = nextBoards,
        boardItemStates = shrinkListIfPlural(filteredBoardStates, ratio),
        feedLinks = shrinkListIfPlural(request.feedLinks, ratio),
        entryLinks = shrinkListIfPlural(request.entryLinks, ratio),
        rebroadcastLinks = shrinkListIfPlural(request.rebroadcastLinks, ratio),
        rebroadcastCues = shrinkListIfPlural(request.rebroadcastCues, ratio),
    )
}

private fun dropSingleNonEntrySlice(
    request: PeerSyncRequestDto,
    kind: NonEntrySliceKind,
): PeerSyncRequestDto =
    when (kind) {
        NonEntrySliceKind.COLLECTION_ENTRIES -> request.copy(collectionEntries = emptyList())
        NonEntrySliceKind.COLLECTION_GENERATORS -> request.copy(collectionGenerators = emptyList())
        NonEntrySliceKind.CONSUMPTION_LOG -> request.copy(consumptionLog = emptyList())
        NonEntrySliceKind.COMPARISONS -> request.copy(comparisons = emptyList())
        NonEntrySliceKind.TOMBSTONES -> request.copy(tombstones = emptyList())
        NonEntrySliceKind.BOARDS -> dropBoardsAndTheirStates(request)
        NonEntrySliceKind.BOARD_ITEM_STATES -> request.copy(boardItemStates = emptyList())
        NonEntrySliceKind.FEED_LINKS -> request.copy(feedLinks = emptyList())
        NonEntrySliceKind.ENTRY_LINKS -> request.copy(entryLinks = emptyList())
        NonEntrySliceKind.REBROADCAST_LINKS -> request.copy(rebroadcastLinks = emptyList())
        NonEntrySliceKind.REBROADCAST_CUES -> request.copy(rebroadcastCues = emptyList())
    }

private fun dropBoardsAndTheirStates(request: PeerSyncRequestDto): PeerSyncRequestDto {
    val droppedBoardIds = request.boards.mapTo(HashSet()) { it.id }
    return request.copy(
        boards = emptyList(),
        boardItemStates = request.boardItemStates.filter { it.boardId !in droppedBoardIds },
    )
}

private fun hasNonEntrySlices(request: PeerSyncRequestDto): Boolean =
    NonEntrySliceKind.entries.any { nonEntrySliceSize(request, it) > 0 }

private fun stripNonEntrySlicesKeepEntries(request: PeerSyncRequestDto): PeerSyncRequestDto =
    request.copy(
        collectionEntries = emptyList(),
        collectionGenerators = emptyList(),
        consumptionLog = emptyList(),
        comparisons = emptyList(),
        tombstones = emptyList(),
        boards = emptyList(),
        boardItemStates = emptyList(),
        feedLinks = emptyList(),
        entryLinks = emptyList(),
        rebroadcastLinks = emptyList(),
        rebroadcastCues = emptyList(),
    )

private fun <T> shrinkListIfPlural(list: List<T>, ratio: Double): List<T> {
    if (list.size <= 1) return list
    val target = (list.size * ratio).toInt().coerceIn(1, list.size / 2)
    return list.take(target)
}

private fun packWireEntriesPrefix(
    entries: List<SyncEntryRecordDto>,
    entryBudget: Int,
    maxCount: Int,
): MutableList<SyncEntryRecordDto> {
    val kept = ArrayList<SyncEntryRecordDto>(maxCount)
    var used = 0L
    for (entry in entries) {
        val est = estimateWireEntryBytes(entry)
        val fits = kept.isEmpty() || kept.size < maxCount && used + est <= entryBudget
        if (!fits) break
        kept.add(entry)
        used += est
    }
    return kept
}

private fun dropWireStubsWithDroppedTargets(
    allEntries: List<SyncEntryRecordDto>,
    kept: MutableList<SyncEntryRecordDto>,
): List<SyncEntryRecordDto> {
    if (kept.all { it.mergedIntoId.isNullOrBlank() }) return kept
    val keptIds = kept.mapTo(HashSet(kept.size)) { it.id }
    val droppedIds = allEntries.mapNotNullTo(HashSet()) { it.id.takeIf { id -> id !in keptIds } }
    if (droppedIds.isEmpty()) return kept
    val remaining = ArrayList(kept)
    var pass = 0
    while (pass < MAX_WIRE_MERGE_PASSES && remaining.isNotEmpty()) {
        val removedAny = removeOneWireStubPass(remaining, droppedIds)
        if (!removedAny) break
        pass++
    }
    return if (remaining.isNotEmpty()) {
        remaining
    } else {
        listOf(pickNonStubFallbackEntry(allEntries))
    }
}

private fun pickNonStubFallbackEntry(allEntries: List<SyncEntryRecordDto>): SyncEntryRecordDto {
    val allIds = allEntries.mapTo(HashSet(allEntries.size)) { it.id }
    val nonStub = allEntries.firstOrNull { entry ->
        val target = entry.mergedIntoId?.trim().orEmpty()
        target.isEmpty() || target !in allIds
    }
    return nonStub ?: allEntries.first()
}

private fun removeOneWireStubPass(
    remaining: MutableList<SyncEntryRecordDto>,
    droppedIds: MutableSet<String>,
): Boolean {
    var removedAny = false
    val iter = remaining.iterator()
    while (iter.hasNext()) {
        val entry = iter.next()
        val target = entry.mergedIntoId?.trim().orEmpty()
        if (target.isNotEmpty() && target in droppedIds) {
            iter.remove()
            droppedIds.add(entry.id)
            removedAny = true
        }
    }
    return removedAny
}

internal fun buildSubsetEntryRequest(
    request: PeerSyncRequestDto,
    keptEntries: List<SyncEntryRecordDto>,
): PeerSyncRequestDto {
    val keptEntryIds = keptEntries.mapTo(HashSet(keptEntries.size)) { it.id }
    val droppedEntryIds =
        request.entries.mapNotNullTo(HashSet()) { it.id.takeIf { id -> id !in keptEntryIds } }
    return request.copy(
        entries = keptEntries,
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
        feedLinks =
            request.feedLinks.filter {
                it.feedAId !in droppedEntryIds && it.feedBId !in droppedEntryIds
            },
        entryLinks =
            request.entryLinks.filter {
                it.entryAId !in droppedEntryIds && it.entryBId !in droppedEntryIds
            },
        rebroadcastLinks =
            request.rebroadcastLinks.filter {
                it.originalEntryId !in droppedEntryIds && it.rebroadcastEntryId !in droppedEntryIds
            },
        rebroadcastCues = request.rebroadcastCues.filter { it.entryId !in droppedEntryIds },
    )
}

private data class Planned413RetryStep(
    val nextRequest: PeerSyncRequestDto,
    val wasEntrySplit: Boolean = false,
    val hitCountCap: Boolean = false,
)

private class Retry413LoopState(
    var lastAttempt: PeerSyncRequestDto,
    var lastProblem: ProblemDetailsException,
    var knownServerMaxBytes: Long?,
    var budgetBytes: Int,
    var failedSingleEntryId: String? = null,
    var failedSnapshotIds: Set<String> = emptySet(),
    var failedSnapshotMaxItems: Int = 0,
)

internal suspend fun retrySyncRoundAfter413(
    originalRequest: PeerSyncRequestDto,
    initialProblem: ProblemDetailsException,
    currentMaxPayloadBytes: Int,
    send: suspend (PeerSyncRequestDto) -> PeerSyncResponseDto?,
): SyncRoundCallResult? {
    val initialServerMax = initialProblem.maxBytes?.takeIf { it > 0L }
    val state =
        Retry413LoopState(
            lastAttempt = originalRequest,
            lastProblem = initialProblem,
            knownServerMaxBytes = initialServerMax,
            budgetBytes = compute413RetryPayloadBudget(currentMaxPayloadBytes, initialServerMax),
        )
    var attempt = 0
    while (attempt < MAX_IN_MEMORY_413_ATTEMPTS) {
        val step = planNext413RetryStep(originalRequest, state) ?: break
        val attemptResult = runSuspendCatching { send(step.nextRequest) }
        val err = attemptResult.exceptionOrNull()
        if (err == null) {
            return buildAccepted413CallResult(attemptResult.getOrNull(), step, state)
        }
        val nextProblem = (err as? ProblemDetailsException)?.takeIf(::isPayloadTooLargeProblem)
        if (nextProblem == null) {
            throw err
        }
        advance413LoopStateOnFailure(state, step.nextRequest, nextProblem)
        attempt++
    }
    throw state.lastProblem
}

private fun planNext413RetryStep(
    originalRequest: PeerSyncRequestDto,
    state: Retry413LoopState,
): Planned413RetryStep? {
    val current = state.lastAttempt
    val hasSnapshots = hasNonEmptyBoardSnapshots(current)
    return when {
        current.entries.size == 1 && hasSnapshots -> {
            state.failedSnapshotIds = nonEmptySnapshotBoardIds(current)
            state.failedSnapshotMaxItems = maxBoardSnapshotItemCount(current)
            Planned413RetryStep(
                nextRequest =
                    current.copy(boards = current.boards.map { it.copy(snapshotItems = null) })
            )
        }
        current.entries.size > 1 -> {
            planEntrySplit413Step(current, state)
        }
        current.entries.size == 1 && hasNonEntrySlices(current) -> {
            state.clearFailureBlame()
            Planned413RetryStep(nextRequest = stripNonEntrySlicesKeepEntries(current))
        }
        current.entries.size == 1 -> {
            state.clearFailureBlame()
            state.failedSingleEntryId = current.entries.single().id
            Planned413RetryStep(nextRequest = stripEntriesFor413Retry(originalRequest))
        }
        hasSnapshots -> {
            state.failedSnapshotIds = nonEmptySnapshotBoardIds(current)
            state.failedSnapshotMaxItems = maxBoardSnapshotItemCount(current)
            Planned413RetryStep(nextRequest = stripEntriesFor413Retry(originalRequest))
        }
        else -> {
            state.clearFailureBlame()
            val shrunk =
                splitNonEntrySlicesFor413Retry(
                    request = current,
                    targetPayloadBytes = state.budgetBytes,
                    hasServerMaxBytes = state.knownServerMaxBytes != null,
                )
            shrunk?.let { Planned413RetryStep(nextRequest = it) }
        }
    }
}

private fun planEntrySplit413Step(
    current: PeerSyncRequestDto,
    state: Retry413LoopState,
): Planned413RetryStep {
    val split =
        splitEntriesInMemoryFor413(
            request = current,
            targetPayloadBytes = state.budgetBytes,
            hasServerMaxBytes = state.knownServerMaxBytes != null,
        )
    return Planned413RetryStep(
        nextRequest = split.request,
        wasEntrySplit = true,
        hitCountCap = split.hitCountCap,
    )
}

private fun Retry413LoopState.clearFailureBlame() {
    failedSingleEntryId = null
    failedSnapshotIds = emptySet()
    failedSnapshotMaxItems = 0
}

private fun buildAccepted413CallResult(
    response: PeerSyncResponseDto?,
    step: Planned413RetryStep,
    state: Retry413LoopState,
): SyncRoundCallResult? {
    if (response == null) return null
    val failedEntryIds = state.failedSingleEntryId?.let(::setOf) ?: emptySet()
    return SyncRoundCallResult(
        response = response,
        retriedRequestAfter413 = step.nextRequest,
        serverMaxPayloadBytes = state.knownServerMaxBytes,
        failedEntryIdsOn413 = failedEntryIds,
        failedBoardSnapshotIdsOn413 = state.failedSnapshotIds,
        failedBoardSnapshotMaxItemCount = state.failedSnapshotMaxItems,
        acceptedSplitBudgetBytes = if (step.wasEntrySplit) state.budgetBytes else null,
        acceptedSplitMaxEntries =
            if (step.wasEntrySplit && step.hitCountCap) step.nextRequest.entries.size else null,
    )
}

private fun advance413LoopStateOnFailure(
    state: Retry413LoopState,
    failedRequest: PeerSyncRequestDto,
    problem: ProblemDetailsException,
) {
    state.lastProblem = problem
    val reportedMax = problem.maxBytes?.takeIf { it > 0L }
    if (reportedMax != null) {
        state.knownServerMaxBytes =
            state.knownServerMaxBytes?.let { minOf(it, reportedMax) } ?: reportedMax
    }
    state.budgetBytes = compute413RetryPayloadBudget(state.budgetBytes, reportedMax)
    state.lastAttempt = failedRequest
}

private fun hasNonEmptyBoardSnapshots(request: PeerSyncRequestDto): Boolean =
    request.boards.any { !it.snapshotItems.isNullOrEmpty() }

private fun nonEmptySnapshotBoardIds(request: PeerSyncRequestDto): Set<String> =
    request.boards.filter { !it.snapshotItems.isNullOrEmpty() }.mapTo(LinkedHashSet()) { it.id }

private fun maxBoardSnapshotItemCount(request: PeerSyncRequestDto): Int =
    request.boards.maxOfOrNull { it.snapshotItems?.size ?: 0 } ?: 0
