package com.grayvines.roche.data.sync

import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncEntityCountsDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import java.util.EnumMap

internal const val SYNC_HEADLINE_CONNECTING = "Connecting to server…"
internal const val SYNC_HEADLINE_UPLOADING = "Uploading changes…"
internal const val SYNC_HEADLINE_PULLING = "Syncing library"
internal const val SYNC_HEADLINE_RECONCILING = "Verifying list links…"
internal const val SYNC_HEADLINE_POLLING_FEEDS = "Refreshing feeds…"
internal const val SYNC_HEADLINE_POLLING_BOARDS = "Refreshing boards…"
internal const val SYNC_HEADLINE_POLLING_SOURCES = "Refreshing sources…"
internal const val SYNC_HEADLINE_CANCELLING = "Stopping sync…"
internal const val SYNC_DETAIL_CANCELLING = "Keeping already synced pages"

private const val FRACTION_ZERO = 0f
private const val FRACTION_COMPLETE = 1f
private const val MAX_IN_PROGRESS_FRACTION = 0.99f

internal fun countOutgoingRequestEntities(request: PeerSyncRequestDto): Map<SyncEntityKind, Int> =
    countSyncRecordBuckets(
        entries = request.entries,
        membershipsCount =
            safeAddInt(
                safeAddInt(request.collectionEntries.size, request.collectionGenerators.size),
                safeAddInt(
                    safeAddInt(request.feedLinks.size, request.entryLinks.size),
                    safeAddInt(request.rebroadcastLinks.size, request.rebroadcastCues.size),
                ),
            ),
        diaryCount = request.consumptionLog.size,
        rankingsCount = request.comparisons.size,
        boardsCount = safeAddInt(request.boards.size, request.boardItemStates.size),
        deletionsCount = request.tombstones.size,
    )

internal fun countIncomingResponseEntities(
    response: PeerSyncResponseDto
): Map<SyncEntityKind, Int> =
    countSyncRecordBuckets(
        entries = response.entries,
        membershipsCount =
            safeAddInt(
                safeAddInt(response.collectionEntries.size, response.collectionGenerators.size),
                safeAddInt(
                    safeAddInt(response.feedLinks.size, response.entryLinks.size),
                    safeAddInt(response.rebroadcastLinks.size, response.rebroadcastCues.size),
                ),
            ),
        diaryCount = response.consumptionLog.size,
        rankingsCount = response.comparisons.size,
        boardsCount = safeAddInt(response.boards.size, response.boardItemStates.size),
        deletionsCount = response.tombstones.size,
    )

internal fun mapRemainingCounts(counts: SyncEntityCountsDto): Map<SyncEntityKind, Int> {
    val result = EnumMap<SyncEntityKind, Int>(SyncEntityKind::class.java)
    result[SyncEntityKind.FEEDS] = clampLongToInt(counts.feeds)
    result[SyncEntityKind.COLLECTIONS] = clampLongToInt(counts.collections)
    result[SyncEntityKind.ITEMS] = clampLongToInt(counts.items)
    result[SyncEntityKind.MEMBERSHIPS] =
        safeAddInt(
            safeSumLongCounts(counts.collectionEntries, counts.collectionGenerators),
            safeAddInt(
                safeSumLongCounts(counts.feedLinks, counts.entryLinks),
                safeSumLongCounts(counts.rebroadcastLinks, counts.rebroadcastCues),
            ),
        )
    result[SyncEntityKind.DIARY] = clampLongToInt(counts.consumptionLog)
    result[SyncEntityKind.RANKINGS] = clampLongToInt(counts.comparisons)
    result[SyncEntityKind.BOARDS] = safeSumLongCounts(counts.boards, counts.boardItemStates)
    result[SyncEntityKind.DELETIONS] = clampLongToInt(counts.tombstones)
    return result
}

internal fun hasOutgoingSyncPayload(request: PeerSyncRequestDto): Boolean =
    request.entries.isNotEmpty() ||
        request.collectionEntries.isNotEmpty() ||
        request.collectionGenerators.isNotEmpty() ||
        request.consumptionLog.isNotEmpty() ||
        request.comparisons.isNotEmpty() ||
        request.tombstones.isNotEmpty() ||
        request.boards.isNotEmpty() ||
        request.boardItemStates.isNotEmpty() ||
        request.feedLinks.isNotEmpty() ||
        request.entryLinks.isNotEmpty() ||
        request.rebroadcastLinks.isNotEmpty() ||
        request.rebroadcastCues.isNotEmpty()

internal fun hasIncomingSyncRecords(response: PeerSyncResponseDto): Boolean =
    response.entries.isNotEmpty() ||
        response.collectionEntries.isNotEmpty() ||
        response.collectionGenerators.isNotEmpty() ||
        response.consumptionLog.isNotEmpty() ||
        response.comparisons.isNotEmpty() ||
        response.tombstones.isNotEmpty() ||
        response.boards.isNotEmpty() ||
        response.boardItemStates.isNotEmpty() ||
        response.feedLinks.isNotEmpty() ||
        response.entryLinks.isNotEmpty() ||
        response.rebroadcastLinks.isNotEmpty() ||
        response.rebroadcastCues.isNotEmpty()

internal class SyncProgressTracker(
    private val onUpdate: (SyncProgressState) -> Unit,
    private val canCancel: Boolean = true,
) {
    private val cumulativeUploaded = EnumMap<SyncEntityKind, Int>(SyncEntityKind::class.java)
    private val completedPull = EnumMap<SyncEntityKind, Int>(SyncEntityKind::class.java)
    private val knownPullTotal = EnumMap<SyncEntityKind, Int>(SyncEntityKind::class.java)
    private var currentPageCounts: Map<SyncEntityKind, Int> = emptyMap()
    private var currentRemainingCounts: Map<SyncEntityKind, Int>? = null
    private var currentPageHasMore: Boolean = false
    private val completedPageStages = HashSet<SyncEntityKind>()
    private var activePullStage: SyncEntityKind? = null
    private var reconcileStageActive: Boolean = false
    private var pullStartSeq: Long = 0L
    private var currentPage: Int = 0
    private var currentSeq: Long = 0L
    private var targetSeq: Long? = null
    private val localPollTotals = EnumMap<SyncEntityKind, Int>(SyncEntityKind::class.java)
    private val localPollCompleted = EnumMap<SyncEntityKind, Int>(SyncEntityKind::class.java)

    @Synchronized
    fun startConnecting() {
        onUpdate(
            SyncProgressState(
                isActive = true,
                phase = SyncPhase.CONNECTING,
                headline = SYNC_HEADLINE_CONNECTING,
                canCancel = canCancel,
            )
        )
    }

    @Synchronized
    fun resetUploadForNewCycle() {
        cumulativeUploaded.clear()
    }

    @Synchronized
    fun startUpload(request: PeerSyncRequestDto, extraOverflowEntries: Int = 0) {
        val batchCounts = countOutgoingRequestEntities(request)
        val overflow = extraOverflowEntries.coerceAtLeast(0)
        val entities = buildUploadEntities(batchCounts, overflow)
        val totalDone = entities.sumOf { it.completed.toLong() }
        val totalExpected = entities.sumOf { it.total?.toLong() ?: 0L }
        val fraction =
            if (totalDone > 0L && totalExpected > 0L) {
                (totalDone.toDouble() / totalExpected.toDouble())
                    .toFloat()
                    .coerceIn(FRACTION_ZERO, MAX_IN_PROGRESS_FRACTION)
            } else {
                null
            }
        val batchTotal = batchCounts.values.sumOf { it.toLong() }
        onUpdate(
            SyncProgressState(
                isActive = true,
                phase = SyncPhase.UPLOADING,
                headline = SYNC_HEADLINE_UPLOADING,
                detail = formatUploadDetail(batchTotal, overflow),
                overallFraction = fraction,
                entities = entities,
                canCancel = canCancel,
            )
        )
    }

    @Synchronized
    fun markUploadAccepted(request: PeerSyncRequestDto) {
        val batchCounts = countOutgoingRequestEntities(request)
        for ((kind, count) in batchCounts) {
            if (count > 0) {
                cumulativeUploaded[kind] = safeAddInt(cumulativeUploaded[kind] ?: 0, count)
            }
        }
    }

    @Synchronized
    fun startPull(startSeq: Long) {
        pullStartSeq = startSeq.coerceAtLeast(0L)
        currentPage = 0
        currentSeq = pullStartSeq
        targetSeq = null
        completedPull.clear()
        knownPullTotal.clear()
        currentPageCounts = emptyMap()
        currentRemainingCounts = null
        currentPageHasMore = false
        completedPageStages.clear()
        activePullStage = null
        reconcileStageActive = false
    }

    @Synchronized
    fun onPullPageReceived(pageNumber: Int, response: PeerSyncResponseDto) {
        currentPage = pageNumber.coerceAtLeast(1)
        if (response.syncSeq >= 0L) {
            currentSeq = response.syncSeq
        }
        val headCandidate = response.serverHeadSeq ?: 0L
        targetSeq = maxOf(targetSeq ?: 0L, headCandidate).takeIf { it > 0L }
        val pageCounts = countIncomingResponseEntities(response)
        val remCounts = response.remainingCounts?.let(::mapRemainingCounts)
        currentPageCounts = pageCounts
        currentRemainingCounts = remCounts
        currentPageHasMore = response.hasMore
        completedPageStages.clear()
        reconcileStageActive = false
        updateKnownPullTotalsForPage(pageCounts, remCounts, response.hasMore)
        activePullStage = firstPositiveKind(RECONCILE_STAGE_ORDER, pageCounts)
        emitPullProgress(isPageApplied = false)
    }

    @Synchronized
    fun onReconcileStage(kind: SyncEntityKind) {
        val previous = activePullStage
        if (reconcileStageActive && previous != null && previous != kind) {
            completedPageStages.add(previous)
        }
        completedPageStages.remove(kind)
        reconcileStageActive = true
        activePullStage = kind
        emitPullProgress(isPageApplied = false)
    }

    @Synchronized
    fun onPullPageApplied(response: PeerSyncResponseDto) {
        val pageCounts = countIncomingResponseEntities(response)
        val remCounts = response.remainingCounts?.let(::mapRemainingCounts)
        for (kind in SyncEntityKind.entries) {
            val added = pageCounts[kind] ?: 0
            if (added > 0) {
                completedPull[kind] = safeAddInt(completedPull[kind] ?: 0, added)
            }
        }
        completedPageStages.clear()
        reconcileStageActive = false
        currentPageCounts = emptyMap()
        currentRemainingCounts = remCounts
        currentPageHasMore = response.hasMore
        if (!response.hasMore) {
            knownPullTotal.clear()
            for (kind in SyncEntityKind.entries) {
                val done = completedPull[kind] ?: 0
                if (done > 0) {
                    knownPullTotal[kind] = done
                }
            }
            activePullStage = null
        } else {
            if (remCounts != null) {
                updateKnownPullTotalsAfterApply(remCounts)
            }
            activePullStage = resolveNextActivePullStage(remCounts, pageCounts)
        }
        emitPullProgress(isPageApplied = true)
    }

    @Synchronized
    fun startMembershipReconcile() {
        val entities =
            listOf(
                SyncEntityProgress(
                    kind = SyncEntityKind.MEMBERSHIPS,
                    status = SyncEntityStatus.ACTIVE,
                )
            )
        onUpdate(
            SyncProgressState(
                isActive = true,
                phase = SyncPhase.RECONCILING,
                headline = SYNC_HEADLINE_RECONCILING,
                entities = entities,
                canCancel = canCancel,
            )
        )
    }

    @Synchronized
    fun setLocalPollTotal(kind: SyncEntityKind, total: Int) {
        val cleanTotal = total.coerceAtLeast(0)
        if (cleanTotal == 0) {
            localPollTotals.remove(kind)
            localPollCompleted.remove(kind)
        } else {
            localPollTotals[kind] = cleanTotal
            val currentDone = (localPollCompleted[kind] ?: 0).coerceAtMost(cleanTotal)
            localPollCompleted[kind] = currentDone
        }
        if (localPollTotals.isNotEmpty()) {
            emitLocalPollingProgress()
        }
    }

    @Synchronized
    fun onLocalSourcePolled(kind: SyncEntityKind) {
        val total = localPollTotals[kind] ?: return
        if (total <= 0) return
        val currentDone = localPollCompleted[kind] ?: 0
        localPollCompleted[kind] = (currentDone + 1).coerceAtMost(total)
        emitLocalPollingProgress()
    }

    @Synchronized
    fun finish() {
        cumulativeUploaded.clear()
        completedPull.clear()
        knownPullTotal.clear()
        currentPageCounts = emptyMap()
        currentRemainingCounts = null
        currentPageHasMore = false
        completedPageStages.clear()
        activePullStage = null
        reconcileStageActive = false
        pullStartSeq = 0L
        currentPage = 0
        currentSeq = 0L
        targetSeq = null
        localPollTotals.clear()
        localPollCompleted.clear()
        onUpdate(SyncProgressState.Idle)
    }

    private fun buildUploadEntities(
        batchCounts: Map<SyncEntityKind, Int>,
        overflow: Int,
    ): List<SyncEntityProgress> = buildList {
        for (kind in SyncEntityKind.entries) {
            val done = cumulativeUploaded[kind] ?: 0
            val batch = batchCounts[kind] ?: 0
            val extra = if (kind == SyncEntityKind.ITEMS) overflow else 0
            val total = safeAddInt(safeAddInt(done, batch), extra)
            if (total > 0) {
                val status =
                    when {
                        batch > 0 -> SyncEntityStatus.ACTIVE
                        done >= total -> SyncEntityStatus.COMPLETED
                        else -> SyncEntityStatus.PENDING
                    }
                add(
                    SyncEntityProgress(
                        kind = kind,
                        completed = done,
                        total = total,
                        status = status,
                    )
                )
            }
        }
    }

    private fun updateKnownPullTotalsForPage(
        pageCounts: Map<SyncEntityKind, Int>,
        remCounts: Map<SyncEntityKind, Int>?,
        hasMore: Boolean,
    ) {
        for (kind in SyncEntityKind.entries) {
            val done = completedPull[kind] ?: 0
            val inPage = pageCounts[kind] ?: 0
            when {
                hasMore && remCounts != null -> {
                    val rem = remCounts[kind] ?: 0
                    val total = safeAddInt(safeAddInt(done, inPage), rem)
                    if (total > 0) knownPullTotal[kind] = total else knownPullTotal.remove(kind)
                }
                !hasMore -> {
                    val total = safeAddInt(done, inPage)
                    if (total > 0) knownPullTotal[kind] = total else knownPullTotal.remove(kind)
                }
                else -> {
                    knownPullTotal.remove(kind)
                }
            }
        }
    }

    private fun updateKnownPullTotalsAfterApply(remCounts: Map<SyncEntityKind, Int>) {
        for (kind in SyncEntityKind.entries) {
            val done = completedPull[kind] ?: 0
            val rem = remCounts[kind] ?: 0
            val total = safeAddInt(done, rem)
            if (total > 0) {
                knownPullTotal[kind] = total
            } else {
                knownPullTotal.remove(kind)
            }
        }
    }

    private fun resolveNextActivePullStage(
        remCounts: Map<SyncEntityKind, Int>?,
        pageCounts: Map<SyncEntityKind, Int>,
    ): SyncEntityKind? =
        if (remCounts != null) {
            firstPositiveKind(RECONCILE_STAGE_ORDER, remCounts)
        } else {
            firstPositiveKind(RECONCILE_STAGE_ORDER, pageCounts)
                ?: firstPositiveKind(RECONCILE_STAGE_ORDER, completedPull)
        }

    private fun firstPositiveKind(
        order: List<SyncEntityKind>,
        counts: Map<SyncEntityKind, Int>,
    ): SyncEntityKind? = order.firstOrNull { kind -> counts.getOrDefault(kind, 0) > 0 }

    private fun emitPullProgress(isPageApplied: Boolean) {
        val entities = buildPullEntities(isPageApplied)
        val fraction = computePullFraction(entities, isPageApplied)
        val active = entities.firstOrNull { it.status == SyncEntityStatus.ACTIVE }
        val detail = formatPullDetail(currentPage, active)
        onUpdate(
            SyncProgressState(
                isActive = true,
                phase = SyncPhase.PULLING,
                headline = SYNC_HEADLINE_PULLING,
                detail = detail,
                currentPage = currentPage,
                currentSeq = currentSeq,
                targetSeq = targetSeq,
                overallFraction = fraction,
                entities = entities,
                canCancel = canCancel,
                pullStartSeq = pullStartSeq,
            )
        )
    }

    private fun buildPullEntities(isPageApplied: Boolean): List<SyncEntityProgress> = buildList {
        for (kind in SyncEntityKind.entries) {
            val baseDone = completedPull[kind] ?: 0
            val inPage = if (!isPageApplied) currentPageCounts[kind] ?: 0 else 0
            val displayedDone =
                if (kind in completedPageStages) safeAddInt(baseDone, inPage) else baseDone
            val total = knownPullTotal[kind]?.takeIf { it > 0 }
            val status = resolvePullEntityStatus(kind, displayedDone, inPage, isPageApplied)
            if (displayedDone > 0 || total != null || status == SyncEntityStatus.ACTIVE) {
                add(
                    SyncEntityProgress(
                        kind = kind,
                        completed = displayedDone,
                        total = total,
                        status = status,
                    )
                )
            }
        }
    }

    private fun resolvePullEntityStatus(
        kind: SyncEntityKind,
        displayedDone: Int,
        inPage: Int,
        isPageApplied: Boolean,
    ): SyncEntityStatus {
        if (!currentPageHasMore && isPageApplied) return SyncEntityStatus.COMPLETED
        if (kind == activePullStage) return SyncEntityStatus.ACTIVE
        val rem = currentRemainingCounts?.get(kind)
        val finishedCurrentPage = isPageApplied || inPage == 0 || kind in completedPageStages
        val noMoreRemaining = !currentPageHasMore || rem == 0
        return if (displayedDone > 0 && finishedCurrentPage && noMoreRemaining) {
            SyncEntityStatus.COMPLETED
        } else {
            SyncEntityStatus.PENDING
        }
    }

    private fun computePullFraction(
        entities: List<SyncEntityProgress>,
        isPageApplied: Boolean,
    ): Float? {
        val cap = if (currentPageHasMore) MAX_IN_PROGRESS_FRACTION else FRACTION_COMPLETE
        val hasExactTotals = currentRemainingCounts != null || !currentPageHasMore
        val totalSum = entities.sumOf { it.total?.toLong() ?: 0L }
        val head = targetSeq
        return when {
            !currentPageHasMore && isPageApplied -> {
                FRACTION_COMPLETE
            }
            hasExactTotals && totalSum > 0L -> {
                val doneSum = entities.sumOf { entity ->
                    entity.completed.coerceAtMost(entity.total ?: entity.completed).toLong()
                }
                (doneSum.toDouble() / totalSum.toDouble()).toFloat().coerceIn(FRACTION_ZERO, cap)
            }
            head != null && head > pullStartSeq -> {
                val advanced = (currentSeq - pullStartSeq).coerceAtLeast(0L)
                val span = head - pullStartSeq
                (advanced.toDouble() / span.toDouble()).toFloat().coerceIn(FRACTION_ZERO, cap)
            }
            else -> {
                null
            }
        }
    }

    private fun emitLocalPollingProgress() {
        val feedTotal = localPollTotals[SyncEntityKind.FEEDS] ?: 0
        val boardTotal = localPollTotals[SyncEntityKind.BOARDS] ?: 0
        val entities = buildLocalPollEntities()
        val completedSum = entities.sumOf { it.completed.toLong() }
        val totalSum = entities.sumOf { it.total?.toLong() ?: 0L }
        val fraction =
            if (totalSum > 0L) {
                (completedSum.toDouble() / totalSum.toDouble())
                    .toFloat()
                    .coerceIn(FRACTION_ZERO, FRACTION_COMPLETE)
            } else {
                null
            }
        val headline =
            when {
                feedTotal > 0 && boardTotal == 0 -> SYNC_HEADLINE_POLLING_FEEDS
                boardTotal > 0 && feedTotal == 0 -> SYNC_HEADLINE_POLLING_BOARDS
                else -> SYNC_HEADLINE_POLLING_SOURCES
            }
        val detail =
            if (totalSum > 0L) "$completedSum of $totalSum refreshed" else "Checking due sources"
        onUpdate(
            SyncProgressState(
                isActive = true,
                phase = SyncPhase.POLLING_LOCAL,
                headline = headline,
                detail = detail,
                overallFraction = fraction,
                entities = entities,
                canCancel = canCancel,
            )
        )
    }

    private fun buildLocalPollEntities(): List<SyncEntityProgress> {
        var assignedActive = false
        return buildList {
            for (kind in LOCAL_POLL_ENTITY_KINDS) {
                val total = localPollTotals[kind] ?: 0
                if (total <= 0) continue
                val done = (localPollCompleted[kind] ?: 0).coerceIn(0, total)
                val status =
                    when {
                        done >= total -> {
                            SyncEntityStatus.COMPLETED
                        }
                        !assignedActive -> {
                            assignedActive = true
                            SyncEntityStatus.ACTIVE
                        }
                        else -> {
                            SyncEntityStatus.PENDING
                        }
                    }
                add(
                    SyncEntityProgress(
                        kind = kind,
                        completed = done,
                        total = total,
                        status = status,
                    )
                )
            }
        }
    }
}

internal val RECONCILE_STAGE_ORDER =
    listOf(
        SyncEntityKind.DELETIONS,
        SyncEntityKind.FEEDS,
        SyncEntityKind.COLLECTIONS,
        SyncEntityKind.ITEMS,
        SyncEntityKind.MEMBERSHIPS,
        SyncEntityKind.DIARY,
        SyncEntityKind.RANKINGS,
        SyncEntityKind.BOARDS,
    )

internal val LOCAL_POLL_ENTITY_KINDS = listOf(SyncEntityKind.FEEDS, SyncEntityKind.BOARDS)

private fun countSyncRecordBuckets(
    entries: List<SyncEntryRecordDto>,
    membershipsCount: Int,
    diaryCount: Int,
    rankingsCount: Int,
    boardsCount: Int,
    deletionsCount: Int,
): Map<SyncEntityKind, Int> {
    var feeds = 0
    var collections = 0
    var items = 0
    for (entry in entries) {
        when {
            entry.feedSource != null -> feeds += 1
            entry.collectionSpec != null -> collections += 1
            else -> items += 1
        }
    }
    val counts = EnumMap<SyncEntityKind, Int>(SyncEntityKind::class.java)
    counts[SyncEntityKind.FEEDS] = feeds
    counts[SyncEntityKind.COLLECTIONS] = collections
    counts[SyncEntityKind.ITEMS] = items
    counts[SyncEntityKind.MEMBERSHIPS] = membershipsCount.coerceAtLeast(0)
    counts[SyncEntityKind.DIARY] = diaryCount.coerceAtLeast(0)
    counts[SyncEntityKind.RANKINGS] = rankingsCount.coerceAtLeast(0)
    counts[SyncEntityKind.BOARDS] = boardsCount.coerceAtLeast(0)
    counts[SyncEntityKind.DELETIONS] = deletionsCount.coerceAtLeast(0)
    return counts
}

internal fun formatUploadDetail(batchTotal: Long, overflow: Int): String {
    val totalPending = batchTotal.coerceAtLeast(0L) + overflow.coerceAtLeast(0).toLong()
    return if (totalPending > 0L) {
        val unit = if (totalPending == 1L) "change" else "changes"
        "Sending $totalPending $unit"
    } else {
        ""
    }
}

internal fun formatPullDetail(currentPage: Int, active: SyncEntityProgress?): String =
    when {
        currentPage > 0 && active != null -> "Page $currentPage · ${active.kind.label}"
        currentPage > 0 -> "Page $currentPage"
        active != null -> active.kind.label
        else -> ""
    }

private fun clampLongToInt(value: Long): Int = value.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

private fun safeSumLongCounts(first: Long, second: Long): Int {
    val a = first.coerceAtLeast(0L)
    val b = second.coerceAtLeast(0L)
    val maxInt = Int.MAX_VALUE.toLong()
    return if (a >= maxInt || b >= maxInt - a) Int.MAX_VALUE else (a + b).toInt()
}

internal fun safeAddInt(first: Int, second: Int): Int {
    val a = first.coerceAtLeast(0)
    val b = second.coerceAtLeast(0)
    return if (a >= Int.MAX_VALUE - b) Int.MAX_VALUE else a + b
}
