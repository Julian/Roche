package com.grayvines.roche.data.sync

import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.BoardItemStateEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentSyncMetaRow
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryLinkEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedLinkEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.RebroadcastCueEntity
import com.grayvines.roche.data.local.RebroadcastLinkEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.SyncComparisonDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.model.EntryIdentifierDto
import uniffi.roche_core_ffi.FfiSyncProtocolLimits
import uniffi.roche_core_ffi.syncProtocolLimits

internal const val MAX_PEER_SYNC_PAYLOAD_BYTES = 4 * 1024 * 1024
internal const val MAX_PEER_SYNC_ENTRIES = 2_000
internal const val MAX_SYNC_COLLECTION_ENTRIES = 8_000
internal const val MAX_SYNC_CONSUMPTION_LOG = 8_000
internal const val MAX_SYNC_COMPARISONS = 8_000
internal const val MAX_SYNC_BOARD_ITEM_STATES = 8_000
internal const val UTF8_JSON_ESCAPE_FACTOR = 2
private const val ENTRY_JSON_BASE_BYTES = 512
private const val MEMBERSHIP_JSON_EST_BYTES = 128
private const val GENERATOR_JSON_EST_BYTES = 128
private const val LOG_JSON_BASE_BYTES = 192
private const val COMPARISON_JSON_BASE_BYTES = 192
private const val TOMBSTONE_JSON_BASE_BYTES = 128
private const val BOARD_ITEM_STATE_JSON_EST_BYTES = 160
private const val MAX_NON_ENTRY_BUDGET_DIVISOR = 2

internal data class PeerSyncRequestConfig(
    val peerId: String,
    val deviceName: String,
    val networkTier: NetworkTier = NetworkTier.WIFI,
    val sinceSeq: Long = 0L,
    val isResetRetry: Boolean = false,
    val weightOverride: Double? = null,
    val forcedEntryIds: Set<String> = emptySet(),
    val excludeEntryIds: Set<String> = emptySet(),
    val quarantinedEntryIds: Set<String> = emptySet(),
    val maxPayloadBytes: Int = MAX_PEER_SYNC_PAYLOAD_BYTES,
    val maxEntries: Int = MAX_PEER_SYNC_ENTRIES,
    val maxBoardSnapshotItems: Int = Int.MAX_VALUE,
    val quarantinedBoardSnapshotIds: Set<String> = emptySet(),
) {
    val isInitialFullSync: Boolean
        get() = sinceSeq <= 0L && !isResetRetry
}

internal data class TrackedOutgoingSyncBatch(
    val request: PeerSyncRequestDto,
    val sentEntryHlcById: Map<String, String> = emptyMap(),
    val sentStateHlcById: Map<String, String> = emptyMap(),
    val sentFeedSourceVersionById: Map<String, SentFeedSourceVersion> = emptyMap(),
    val sentMembershipHlcByKey: Map<Pair<String, String>, String> = emptyMap(),
    val sentGeneratorHlcById: Map<String, String> = emptyMap(),
    val sentLogHlcById: Map<String, String> = emptyMap(),
    val sentComparisonHlcById: Map<String, String> = emptyMap(),
    val sentTombstoneHlcByKey: Map<Pair<String, String>, String> = emptyMap(),
    val sentBoardVersionById: Map<String, SentBoardVersion> = emptyMap(),
    val sentBoardSnapshotHlcById: Map<String, String> = emptyMap(),
    val sentBoardItemStateHlcByKey: Map<Pair<String, String>, String> = emptyMap(),
    val sentFeedLinkHlcByKey: Map<Pair<String, String>, String> = emptyMap(),
    val sentEntryLinkHlcByKey: Map<Pair<String, String>, String> = emptyMap(),
    val sentRebroadcastLinkHlcByKey: Map<Pair<String, String>, String> = emptyMap(),
    val sentRebroadcastCueHlcById: Map<String, String> = emptyMap(),
    val byteOverflowEntryIds: Set<String> = emptySet(),
    val countOverflowEntryIds: Set<String> = emptySet(),
    val quarantineDeferredEntryIds: Set<String> = emptySet(),
    val skippedLocalOnly: SkippedLocalOnlyDirtyRows = SkippedLocalOnlyDirtyRows(),
    val deferredOverflow: DeferredOverflowRows = DeferredOverflowRows(),
    val markDeferredRowsDirty: Boolean = false,
    val isInitialFullSync: Boolean = false,
    val telemetryOnlySourceIds: Set<String> = emptySet(),
) {
    val sentEntryIds: Set<String>
        get() =
            if (request.entries.isNotEmpty()) {
                request.entries.mapTo(LinkedHashSet(request.entries.size)) { it.id }
            } else {
                sentEntryHlcById.keys
            }

    val sentBoardSnapshotIds: Set<String>
        get() =
            if (request.boards.isNotEmpty()) {
                request.boards.filter { it.snapshotItems != null }.mapTo(LinkedHashSet()) { it.id }
            } else {
                sentBoardSnapshotHlcById.keys
            }
}

internal data class OutgoingGraphSnapshot(
    val entries: List<EntryEntity>,
    val statesById: Map<String, EntryStateEntity>,
    val specsById: Map<String, CollectionSpecEntity>,
    val feedSourcesById: Map<String, FeedSourceEntity>,
    val unsyncedFeedIds: Set<String>,
    val entryIdsInUnsyncedFeeds: Set<String>,
    val catalogRefIds: Set<String>,
    val dirtyChildRefIds: Set<String> = emptySet(),
    val memberships: List<CollectionEntryEntity>,
    val generators: List<CollectionGeneratorEntity>,
    val logs: List<ConsumptionLogEntity>,
    val comparisons: List<ComparisonEntity>,
    val tombstones: List<TombstoneEntity>,
    val boards: List<BoardEntity> = emptyList(),
    val unsyncedBoardIds: Set<String> = emptySet(),
    val boardItemsByBoardId: Map<String, List<BoardItemEntity>> = emptyMap(),
    val boardItemStates: List<BoardItemStateEntity> = emptyList(),
    val feedLinks: List<FeedLinkEntity> = emptyList(),
    val entryLinks: List<EntryLinkEntity> = emptyList(),
    val rebroadcastLinks: List<RebroadcastLinkEntity> = emptyList(),
    val rebroadcastCues: List<RebroadcastCueEntity> = emptyList(),
    val unloadedInitialOverflow: UnloadedInitialOverflow = UnloadedInitialOverflow(),
    val hasTruncatedDirtyPages: Boolean = false,
    val pollOnlyDirtySources: Map<String, String> = emptyMap(),
    val clientHlc: String?,
)

internal data class PreparedOutgoingSlices(
    val unsyncedFeedIds: Set<String>,
    val sentMemberships: List<CollectionEntryEntity>,
    val sentLogs: List<ConsumptionLogEntity>,
    val sentComparisons: List<ComparisonEntity>,
    val sentGenerators: List<CollectionGeneratorEntity>,
    val sentTombstones: List<TombstoneEntity>,
    val sentFeedLinks: List<FeedLinkEntity> = emptyList(),
    val sentEntryLinks: List<EntryLinkEntity> = emptyList(),
    val sentRebroadcastLinks: List<RebroadcastLinkEntity> = emptyList(),
    val sentRebroadcastCues: List<RebroadcastCueEntity> = emptyList(),
    val eligibleEntries: List<EntryEntity>,
    val intentionallySkippedEntryIds: Set<String>,
    val skippedLocalOnly: SkippedLocalOnlyDirtyRows,
    val deferredFromCaps: DeferredOverflowRows,
)

private data class FilteredOutgoingSlices(
    val memberships: List<CollectionEntryEntity>,
    val generators: List<CollectionGeneratorEntity>,
    val logs: List<ConsumptionLogEntity>,
    val comparisons: List<ComparisonEntity>,
    val feedLinks: List<FeedLinkEntity> = emptyList(),
    val entryLinks: List<EntryLinkEntity> = emptyList(),
    val rebroadcastLinks: List<RebroadcastLinkEntity> = emptyList(),
    val rebroadcastCues: List<RebroadcastCueEntity> = emptyList(),
    val deferredByOverflow: DeferredOverflowRows,
)

private data class EntryBudgetSplit(
    val sent: List<EntryEntity>,
    val overflowIds: Set<String>,
    val usedBytes: Int,
    val bytesByEntryId: Map<String, Int>,
)

internal data class OutgoingTxSnapshot(
    val snap: OutgoingGraphSnapshot,
    val slices: PreparedOutgoingSlices,
    val budgetEntries: List<EntryEntity>,
    val strippedEntryIds: Set<String>,
    val contentMetaById: Map<String, EntryContentSyncMetaRow>,
    val contentHtmlById: Map<String, String>,
    val identsByEntryId: Map<String, List<EntryIdentifierDto>>,
    val countOverflowIds: Set<String>,
    val byteOverflowIds: Set<String>,
    val quarantineDeferredIds: Set<String>,
    val entriesUsedBytes: Int,
    val nonEntrySliceBytes: Int,
)

internal data class PartitionedOutgoingEntries(
    val budgetEntries: List<EntryEntity>,
    val wireEntries: List<SyncEntryRecordDto>,
    val countOverflowIds: Set<String>,
    val byteOverflowIds: Set<String>,
    val quarantineDeferredIds: Set<String>,
    val usedBytes: Int,
)

internal suspend fun buildTrackedPeerSyncRequest(
    dao: RocheDao,
    config: PeerSyncRequestConfig,
): TrackedOutgoingSyncBatch {
    if (
        !config.isInitialFullSync &&
            config.forcedEntryIds.isEmpty() &&
            dao.hasAnyLocalDirtyRowsRaw() == 0
    ) {
        return buildEmptyDeltaTrackedBatch(config)
    }
    val limits = syncProtocolLimits()
    val caches = OutgoingBatchCaches()
    val txSnap = dao.executeInReadTransaction {
        val loadedSnap = loadOutgoingGraphSnapshot(dao, config, caches)
        val loadedSlices = prepareOutgoingSlices(loadedSnap, config, limits, caches)
        selectBudgetedOutgoingTxSnapshot(dao, loadedSnap, loadedSlices, config, limits, caches)
    }
    val resolvedSnap = txSnap.snap
    val resolvedSlices = txSnap.slices
    val part = buildPartitionedWireEntries(txSnap, limits, caches)
    val allCountOverflowIds = part.countOverflowIds + resolvedSnap.unloadedInitialOverflow.entryIds
    val nonQuarantineOverflowIds = allCountOverflowIds + part.byteOverflowIds
    val quarantineOverflowIds = config.quarantinedEntryIds + part.quarantineDeferredIds
    val filtered =
        filterNonOverflowSlices(
            resolvedSlices,
            nonQuarantineOverflowIds,
            quarantineOverflowIds,
            caches,
        )
    val boardSlice =
        prepareOutgoingBoards(
            snap = resolvedSnap,
            config = config,
            limits = limits,
            entriesUsedBytes = part.usedBytes + txSnap.nonEntrySliceBytes,
            hasEntries = part.wireEntries.isNotEmpty(),
        )
    return assembleTrackedBatch(
        config = config,
        snap = resolvedSnap,
        slices = resolvedSlices,
        part = part,
        allCountOverflowIds = allCountOverflowIds,
        filtered = filtered,
        boardSlice = boardSlice,
        caches = caches,
    )
}

private fun buildEmptyDeltaTrackedBatch(config: PeerSyncRequestConfig): TrackedOutgoingSyncBatch {
    val effectiveWeight =
        if (config.networkTier == NetworkTier.OFFLINE) 0.0 else config.weightOverride
    val sinceSeq = config.sinceSeq.coerceAtLeast(0L)
    return TrackedOutgoingSyncBatch(
        request =
            PeerSyncRequestDto(
                peerId = config.peerId,
                deviceName = config.deviceName,
                networkTier = config.networkTier.wireValue,
                weight = effectiveWeight,
                sinceSeq = sinceSeq,
                clientHlc = null,
                omitUnchangedEcho = sinceSeq > 0L && !config.isResetRetry,
            ),
        markDeferredRowsDirty = false,
    )
}

private suspend fun selectBudgetedOutgoingTxSnapshot(
    dao: RocheDao,
    loadedSnap: OutgoingGraphSnapshot,
    loadedSlices: PreparedOutgoingSlices,
    config: PeerSyncRequestConfig,
    limits: FfiSyncProtocolLimits,
    caches: OutgoingBatchCaches,
): OutgoingTxSnapshot {
    val eligibleEntries = loadedSlices.eligibleEntries
    val effectiveMaxEntries = minOf(MAX_PEER_SYNC_ENTRIES, config.maxEntries.coerceAtLeast(1))
    val cappedEntries = eligibleEntries.take(effectiveMaxEntries)
    val strippedEntryIds =
        collectStrippedInboxPayloadIds(
            cappedEntries,
            loadedSnap,
            loadedSlices.unsyncedFeedIds,
            caches,
        )
    val contentMetaById = loadEntryContentSyncMetaByIds(dao, cappedEntries, strippedEntryIds)
    val fixedNonEntryBytes =
        estimateFixedNonEntrySliceBytes(
            slices = loadedSlices,
            eligibleEntries = eligibleEntries,
            boardItemStates = loadedSnap.boardItemStates,
            unsyncedBoardIds = loadedSnap.unsyncedBoardIds,
            caches = caches,
        )
    val nonEntrySliceBytes =
        minOf(fixedNonEntryBytes, config.maxPayloadBytes / MAX_NON_ENTRY_BUDGET_DIVISOR)
    val maxInlineHtmlBytes = limits.maxInlineHtmlBytes.toInt()
    val split =
        splitEntriesByByteBudget(
            cappedEntries = cappedEntries,
            contentMetaById = contentMetaById,
            strippedEntryIds = strippedEntryIds,
            maxInlineHtmlBytes = maxInlineHtmlBytes,
            maxBytes = (config.maxPayloadBytes - nonEntrySliceBytes).coerceAtLeast(1),
            maxEntries = effectiveMaxEntries,
        )
    val deferred = deferBudgetOverflowEntries(eligibleEntries, effectiveMaxEntries, split, config)
    val orderedBudgetEntries = orderEntriesMergeTargetsFirst(deferred.budgetEntries)
    val contentHtmlById =
        loadWinnerHtmlPrefixes(
            dao = dao,
            winners = orderedBudgetEntries,
            strippedEntryIds = strippedEntryIds,
            contentMetaById = contentMetaById,
            maxInlineHtmlBytes = maxInlineHtmlBytes,
        )
    val winnerIdSet = orderedBudgetEntries.mapTo(HashSet(orderedBudgetEntries.size)) { it.id }
    return OutgoingTxSnapshot(
        snap = loadedSnap,
        slices = loadedSlices,
        budgetEntries = orderedBudgetEntries,
        strippedEntryIds = strippedEntryIds,
        contentMetaById = contentMetaById,
        contentHtmlById = contentHtmlById,
        identsByEntryId = loadDeltaIdentsByEntryId(dao, winnerIdSet),
        countOverflowIds = deferred.countOverflowIds,
        byteOverflowIds = deferred.byteOverflowIds,
        quarantineDeferredIds = deferred.quarantineDeferredIds,
        entriesUsedBytes = resolveBudgetUsedBytes(split, deferred.budgetEntries),
        nonEntrySliceBytes = nonEntrySliceBytes,
    )
}

private fun deferBudgetOverflowEntries(
    eligibleEntries: List<EntryEntity>,
    effectiveMaxEntries: Int,
    split: EntryBudgetSplit,
    config: PeerSyncRequestConfig,
): MergeDeferralResult {
    val extraByteOverflowIds =
        collectSlicedEntryIds(
            eligibleEntries,
            fromIndex = effectiveMaxEntries,
            toIndex = MAX_PEER_SYNC_ENTRIES,
        )
    val rawCountOverflowIds =
        collectSlicedEntryIds(
            eligibleEntries,
            fromIndex = MAX_PEER_SYNC_ENTRIES,
            toIndex = eligibleEntries.size,
        )
    return deferMergedStubsInOverflow(
        initialBudgetEntries = split.sent,
        countOverflowIds = rawCountOverflowIds,
        byteOverflowIds = split.overflowIds + extraByteOverflowIds,
        quarantinedIds = config.quarantinedEntryIds,
    )
}

private fun collectSlicedEntryIds(
    entries: List<EntryEntity>,
    fromIndex: Int,
    toIndex: Int,
): Set<String> {
    val start = fromIndex.coerceAtLeast(0)
    val end = toIndex.coerceAtMost(entries.size)
    if (start >= end) return emptySet()
    val ids = LinkedHashSet<String>(end - start)
    for (idx in start until end) {
        ids.add(entries[idx].id)
    }
    return ids
}

private fun resolveBudgetUsedBytes(
    split: EntryBudgetSplit,
    finalBudgetEntries: List<EntryEntity>,
): Int =
    if (finalBudgetEntries.size == split.sent.size) {
        split.usedBytes
    } else {
        finalBudgetEntries.sumOf { split.bytesByEntryId[it.id] ?: 0 }
    }

private fun estimateFixedNonEntrySliceBytes(
    slices: PreparedOutgoingSlices,
    eligibleEntries: List<EntryEntity>,
    boardItemStates: List<BoardItemStateEntity>,
    unsyncedBoardIds: Set<String>,
    caches: OutgoingBatchCaches,
): Int {
    val eligibleEntryIds = eligibleEntries.mapTo(HashSet(eligibleEntries.size)) { it.id }
    val fixedMemberships =
        slices.sentMemberships.count {
            it.collectionId !in eligibleEntryIds && it.entryId !in eligibleEntryIds
        }
    val fixedGenerators =
        slices.sentGenerators.count {
            it.collectionId !in eligibleEntryIds && it.currentEntryId !in eligibleEntryIds
        }
    val syncableBoardStates =
        boardItemStates
            .count { it.boardId !in unsyncedBoardIds }
            .coerceAtMost(MAX_SYNC_BOARD_ITEM_STATES)
    val fixedFeedLinks =
        slices.sentFeedLinks.count {
            it.feedAId !in eligibleEntryIds && it.feedBId !in eligibleEntryIds
        }
    val fixedEntryLinks =
        slices.sentEntryLinks.count {
            it.entryAId !in eligibleEntryIds && it.entryBId !in eligibleEntryIds
        }
    val fixedRebroadcastBytes = estimateFixedRebroadcastBytes(slices, eligibleEntryIds)
    var total =
        fixedMemberships.toLong() * MEMBERSHIP_JSON_EST_BYTES +
            fixedGenerators.toLong() * GENERATOR_JSON_EST_BYTES +
            syncableBoardStates.toLong() * BOARD_ITEM_STATE_JSON_EST_BYTES +
            fixedFeedLinks.toLong() * FEED_LINK_JSON_EST_BYTES +
            fixedEntryLinks.toLong() * ENTRY_LINK_JSON_EST_BYTES +
            fixedRebroadcastBytes
    total += estimateFixedLogsAndComparisonsBytes(slices, eligibleEntryIds, caches)
    for (tomb in slices.sentTombstones) {
        total +=
            TOMBSTONE_JSON_BASE_BYTES + tomb.naturalKey.length.toLong() * UTF8_JSON_ESCAPE_FACTOR
    }
    return total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

private fun estimateFixedRebroadcastBytes(
    slices: PreparedOutgoingSlices,
    eligibleEntryIds: Set<String>,
): Long {
    val escape = UTF8_JSON_ESCAPE_FACTOR.toLong()
    val linkBytes =
        slices.sentRebroadcastLinks.sumOf { link ->
            if (
                link.originalEntryId !in eligibleEntryIds &&
                    link.rebroadcastEntryId !in eligibleEntryIds
            ) {
                estimateRebroadcastLinkWireBytes(link.reasonsJson, link.updateReasonsJson, escape)
            } else {
                0L
            }
        }
    val cueBytes =
        slices.sentRebroadcastCues.sumOf { cue ->
            if (cue.entryId !in eligibleEntryIds) {
                estimateRebroadcastCueWireBytes(
                    cue.cuesJson,
                    cue.updateReasonsJson,
                    cue.originalAirHint,
                    escape,
                )
            } else {
                0L
            }
        }
    return linkBytes + cueBytes
}

private fun estimateFixedLogsAndComparisonsBytes(
    slices: PreparedOutgoingSlices,
    eligibleEntryIds: Set<String>,
    caches: OutgoingBatchCaches,
): Long {
    var total = 0L
    for (log in slices.sentLogs) {
        if (log.entryId !in eligibleEntryIds) {
            total +=
                LOG_JSON_BASE_BYTES + (log.notes?.length ?: 0).toLong() * UTF8_JSON_ESCAPE_FACTOR
        }
    }
    for (comp in slices.sentComparisons) {
        val isEntryIndependent =
            comp.scopeCollectionId !in eligibleEntryIds &&
                caches.decodeOrdering(comp).orEmpty().flatten().none { it in eligibleEntryIds }
        if (isEntryIndependent) {
            total +=
                COMPARISON_JSON_BASE_BYTES +
                    comp.orderingJson.length.toLong() * UTF8_JSON_ESCAPE_FACTOR
        }
    }
    return total
}

private fun splitEntriesByByteBudget(
    cappedEntries: List<EntryEntity>,
    contentMetaById: Map<String, EntryContentSyncMetaRow>,
    strippedEntryIds: Set<String>,
    maxInlineHtmlBytes: Int,
    maxBytes: Int,
    maxEntries: Int = MAX_PEER_SYNC_ENTRIES,
): EntryBudgetSplit {
    val sent = ArrayList<EntryEntity>(cappedEntries.size)
    val overflow = LinkedHashSet<String>()
    val bytesByEntryId = HashMap<String, Int>(cappedEntries.size)
    var usedBytes = 0L
    val safeMaxEntries = maxEntries.coerceAtLeast(1)
    for (entry in cappedEntries) {
        val estBytes =
            estimateSyncEntryBytes(entry, contentMetaById, strippedEntryIds, maxInlineHtmlBytes)
        val fits = sent.isEmpty() || sent.size < safeMaxEntries && usedBytes + estBytes <= maxBytes
        if (fits) {
            sent.add(entry)
            bytesByEntryId[entry.id] = estBytes
            usedBytes += estBytes
        } else {
            overflow.add(entry.id)
        }
    }
    return EntryBudgetSplit(
        sent = sent,
        overflowIds = overflow,
        usedBytes = usedBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        bytesByEntryId = bytesByEntryId,
    )
}

internal fun estimateSyncEntryBytes(
    entry: EntryEntity,
    contentHtmlBytes: Int,
    audioUrl: String? = null,
    videoUrl: String? = null,
): Int {
    val chars =
        entry.title.length.toLong() +
            (entry.url?.length ?: 0) +
            entry.creatorsJson.length +
            (entry.summary?.length ?: 0) +
            entry.metadataJson.length +
            contentHtmlBytes.coerceAtLeast(0) +
            (entry.thumbnailUrl?.length ?: 0) +
            (audioUrl?.length ?: 0) +
            (videoUrl?.length ?: 0)
    return (ENTRY_JSON_BASE_BYTES + chars * UTF8_JSON_ESCAPE_FACTOR)
        .coerceAtMost(Int.MAX_VALUE.toLong())
        .toInt()
}

private fun estimateSyncEntryBytes(
    entry: EntryEntity,
    contentMetaById: Map<String, EntryContentSyncMetaRow>,
    strippedEntryIds: Set<String>,
    maxInlineHtmlBytes: Int,
): Int {
    val meta = if (entry.id in strippedEntryIds) null else contentMetaById[entry.id]
    val rawHtmlBytes = meta?.contentHtmlBytes ?: 0
    val clampedHtmlBytes = minOf(rawHtmlBytes, maxInlineHtmlBytes.coerceAtLeast(0))
    return estimateSyncEntryBytes(
        entry = entry,
        contentHtmlBytes = clampedHtmlBytes,
        audioUrl = meta?.audioUrl,
        videoUrl = meta?.videoUrl,
    )
}

private fun filterNonOverflowSlices(
    slices: PreparedOutgoingSlices,
    nonQuarantineOverflowIds: Set<String>,
    quarantineOverflowIds: Set<String>,
    caches: OutgoingBatchCaches,
): FilteredOutgoingSlices {
    if (nonQuarantineOverflowIds.isEmpty() && quarantineOverflowIds.isEmpty()) {
        return passThroughNonOverflowSlices(slices)
    }
    val (keptMemberships, deferredMemKeys) =
        filterMembershipsByOverflow(
            slices.sentMemberships,
            nonQuarantineOverflowIds,
            quarantineOverflowIds,
        )
    val (keptGenerators, deferredGenIds) =
        filterGeneratorsByOverflow(
            slices.sentGenerators,
            nonQuarantineOverflowIds,
            quarantineOverflowIds,
        )
    val (keptLogs, deferredLogIds) =
        filterLogsByOverflow(slices.sentLogs, nonQuarantineOverflowIds, quarantineOverflowIds)
    val (keptComps, deferredCompIds) =
        filterComparisonsByOverflow(
            slices.sentComparisons,
            nonQuarantineOverflowIds,
            quarantineOverflowIds,
            caches,
        )
    val sim =
        filterSimulcastLinksByOverflow(
            slices.sentFeedLinks,
            slices.sentEntryLinks,
            nonQuarantineOverflowIds,
            quarantineOverflowIds,
        )
    val reb =
        filterRebroadcastsByOverflow(
            slices.sentRebroadcastLinks,
            slices.sentRebroadcastCues,
            nonQuarantineOverflowIds,
            quarantineOverflowIds,
        )
    return buildFilteredOutgoingSlices(
        keptMemberships,
        keptGenerators,
        keptLogs,
        keptComps,
        sim,
        reb,
        deferredMemKeys,
        deferredGenIds,
        deferredLogIds,
        deferredCompIds,
    )
}

@Suppress("LongParameterList")
private fun buildFilteredOutgoingSlices(
    keptMemberships: List<CollectionEntryEntity>,
    keptGenerators: List<CollectionGeneratorEntity>,
    keptLogs: List<ConsumptionLogEntity>,
    keptComps: List<ComparisonEntity>,
    sim: FilteredSimulcastLinks,
    reb: FilteredRebroadcastSlices,
    deferredMemKeys: Set<Pair<String, String>>,
    deferredGenIds: Set<String>,
    deferredLogIds: Set<String>,
    deferredCompIds: Set<String>,
): FilteredOutgoingSlices =
    FilteredOutgoingSlices(
        memberships = keptMemberships,
        generators = keptGenerators,
        logs = keptLogs,
        comparisons = keptComps,
        feedLinks = sim.feedLinks,
        entryLinks = sim.entryLinks,
        rebroadcastLinks = reb.rebroadcastLinks,
        rebroadcastCues = reb.rebroadcastCues,
        deferredByOverflow =
            DeferredOverflowRows(
                membershipKeys = deferredMemKeys,
                generatorIds = deferredGenIds,
                logIds = deferredLogIds,
                comparisonIds = deferredCompIds,
                feedLinkKeys = sim.deferredFeedLinkKeys,
                entryLinkKeys = sim.deferredEntryLinkKeys,
                rebroadcastLinkKeys = reb.deferredRebroadcastLinkKeys,
                rebroadcastCueIds = reb.deferredRebroadcastCueIds,
            ),
    )

private fun passThroughNonOverflowSlices(slices: PreparedOutgoingSlices): FilteredOutgoingSlices =
    FilteredOutgoingSlices(
        memberships = slices.sentMemberships,
        generators = slices.sentGenerators,
        logs = slices.sentLogs,
        comparisons = slices.sentComparisons,
        feedLinks = slices.sentFeedLinks,
        entryLinks = slices.sentEntryLinks,
        rebroadcastLinks = slices.sentRebroadcastLinks,
        rebroadcastCues = slices.sentRebroadcastCues,
        deferredByOverflow = DeferredOverflowRows(),
    )

private fun filterMembershipsByOverflow(
    memberships: List<CollectionEntryEntity>,
    nonQuarantineOverflowIds: Set<String>,
    quarantineOverflowIds: Set<String>,
): Pair<List<CollectionEntryEntity>, Set<Pair<String, String>>> {
    val kept = ArrayList<CollectionEntryEntity>(memberships.size)
    val deferred = LinkedHashSet<Pair<String, String>>()
    for (mem in memberships) {
        val blockedByQ =
            mem.collectionId in quarantineOverflowIds || mem.entryId in quarantineOverflowIds
        val blockedByOv =
            mem.collectionId in nonQuarantineOverflowIds || mem.entryId in nonQuarantineOverflowIds
        if (!blockedByQ && !blockedByOv) {
            kept.add(mem)
        } else if (blockedByOv && !blockedByQ) {
            deferred.add(mem.collectionId to mem.entryId)
        }
    }
    return kept to deferred
}

private fun filterGeneratorsByOverflow(
    generators: List<CollectionGeneratorEntity>,
    nonQuarantineOverflowIds: Set<String>,
    quarantineOverflowIds: Set<String>,
): Pair<List<CollectionGeneratorEntity>, Set<String>> {
    val kept = ArrayList<CollectionGeneratorEntity>(generators.size)
    val deferred = LinkedHashSet<String>()
    for (gen in generators) {
        val curId = gen.currentEntryId?.trim().orEmpty()
        val blockedByQ = gen.collectionId in quarantineOverflowIds || curId in quarantineOverflowIds
        val blockedByOv =
            gen.collectionId in nonQuarantineOverflowIds || curId in nonQuarantineOverflowIds
        if (!blockedByQ && !blockedByOv) {
            kept.add(gen)
        } else if (blockedByOv && !blockedByQ) {
            deferred.add(gen.collectionId)
        }
    }
    return kept to deferred
}

private fun filterLogsByOverflow(
    logs: List<ConsumptionLogEntity>,
    nonQuarantineOverflowIds: Set<String>,
    quarantineOverflowIds: Set<String>,
): Pair<List<ConsumptionLogEntity>, Set<String>> {
    val kept = ArrayList<ConsumptionLogEntity>(logs.size)
    val deferred = LinkedHashSet<String>()
    for (log in logs) {
        val blockedByQ = log.entryId in quarantineOverflowIds
        val blockedByOv = log.entryId in nonQuarantineOverflowIds
        if (!blockedByQ && !blockedByOv) {
            kept.add(log)
        } else if (blockedByOv && !blockedByQ) {
            deferred.add(log.id)
        }
    }
    return kept to deferred
}

private fun filterComparisonsByOverflow(
    comparisons: List<ComparisonEntity>,
    nonQuarantineOverflowIds: Set<String>,
    quarantineOverflowIds: Set<String>,
    caches: OutgoingBatchCaches,
): Pair<List<ComparisonEntity>, Set<String>> {
    val kept = ArrayList<ComparisonEntity>(comparisons.size)
    val deferred = LinkedHashSet<String>()
    for (comp in comparisons) {
        val orderingIds = caches.decodeOrdering(comp)?.flatten() ?: continue
        val scopeId = comp.scopeCollectionId?.trim().orEmpty()
        val blockedByQ =
            scopeId in quarantineOverflowIds ||
                orderingIds.any { it.trim() in quarantineOverflowIds }
        val blockedByOv =
            scopeId in nonQuarantineOverflowIds ||
                orderingIds.any { it.trim() in nonQuarantineOverflowIds }
        if (!blockedByQ && !blockedByOv) {
            kept.add(comp)
        } else if (blockedByOv && !blockedByQ) {
            deferred.add(comp.id)
        }
    }
    return kept to deferred
}

private fun assembleTrackedBatch(
    config: PeerSyncRequestConfig,
    snap: OutgoingGraphSnapshot,
    slices: PreparedOutgoingSlices,
    part: PartitionedOutgoingEntries,
    allCountOverflowIds: Set<String>,
    filtered: FilteredOutgoingSlices,
    boardSlice: PreparedOutgoingBoards,
    caches: OutgoingBatchCaches,
): TrackedOutgoingSyncBatch {
    val wireComparisons = toWireComparisonDtos(filtered.comparisons, caches)
    val sentComparisonIds = wireComparisons.mapTo(HashSet(wireComparisons.size)) { it.id }
    val request =
        buildPeerSyncRequestDto(config, snap, slices, part, filtered, wireComparisons, boardSlice)
    val budgetEntryIds = part.budgetEntries.mapTo(HashSet(part.budgetEntries.size)) { it.id }
    val wireStateIds = part.wireEntries.filter { it.state != null }.mapTo(HashSet()) { it.id }
    return TrackedOutgoingSyncBatch(
        request = request,
        sentEntryHlcById =
            part.budgetEntries.filter { it.isLocalDirty }.associate { it.id to it.hlc },
        sentStateHlcById =
            collectSentDirtyStateHlcs(part.budgetEntries, wireStateIds, snap.statesById),
        sentFeedSourceVersionById =
            collectSentDirtyFeedVersions(
                part.budgetEntries,
                slices.unsyncedFeedIds,
                snap.feedSourcesById,
            ),
        sentMembershipHlcByKey = collectSentDirtyMembershipHlcs(filtered.memberships),
        sentGeneratorHlcById =
            filtered.generators.filter { it.isLocalDirty }.associate { it.collectionId to it.hlc },
        sentLogHlcById = filtered.logs.filter { it.isLocalDirty }.associate { it.id to it.hlc },
        sentComparisonHlcById =
            collectSentDirtyComparisonHlcs(filtered.comparisons, sentComparisonIds),
        sentTombstoneHlcByKey = collectSentDirtyTombstoneHlcs(slices.sentTombstones),
        sentBoardVersionById = boardSlice.sentBoardVersionById,
        sentBoardSnapshotHlcById = boardSlice.sentBoardSnapshotHlcById,
        sentBoardItemStateHlcByKey = boardSlice.sentBoardItemStateHlcByKey,
        sentFeedLinkHlcByKey = collectSentDirtyFeedLinkHlcs(filtered.feedLinks),
        sentEntryLinkHlcByKey = collectSentDirtyEntryLinkHlcs(filtered.entryLinks),
        sentRebroadcastLinkHlcByKey =
            collectSentDirtyRebroadcastLinkHlcs(filtered.rebroadcastLinks),
        sentRebroadcastCueHlcById =
            filtered.rebroadcastCues.filter { it.isLocalDirty }.associate { it.entryId to it.hlc },
        byteOverflowEntryIds = part.byteOverflowIds,
        countOverflowEntryIds = allCountOverflowIds,
        quarantineDeferredEntryIds = part.quarantineDeferredIds,
        skippedLocalOnly =
            collectAllSkippedLocalOnlyRows(snap, slices, boardSlice, budgetEntryIds, wireStateIds),
        deferredOverflow = mergeDeferredOverflowRows(snap, slices, filtered, boardSlice),
        markDeferredRowsDirty = config.isInitialFullSync,
        isInitialFullSync = config.isInitialFullSync,
        telemetryOnlySourceIds =
            collectTelemetryOnlySourceIds(
                snap = snap,
                budgetEntries = part.budgetEntries,
                sentBoardIds = boardSlice.sentBoardVersionById.keys,
            ),
    )
}

private fun collectTelemetryOnlySourceIds(
    snap: OutgoingGraphSnapshot,
    budgetEntries: List<EntryEntity>,
    sentBoardIds: Set<String>,
): Set<String> {
    val pollOnly = snap.pollOnlyDirtySources
    if (pollOnly.isEmpty()) return emptySet()
    return buildSet {
        budgetEntries.forEach { entry ->
            if (
                isTelemetryOnlyFeedEntry(entry, snap.feedSourcesById[entry.id], pollOnly[entry.id])
            ) {
                add(entry.id)
            }
        }
        snap.boards.forEach { board ->
            if (board.id in sentBoardIds && board.hlc == pollOnly[board.id]) {
                add(board.id)
            }
        }
    }
}

private fun isTelemetryOnlyFeedEntry(
    entry: EntryEntity,
    feedSource: FeedSourceEntity?,
    pollOnlyHlc: String?,
): Boolean =
    pollOnlyHlc != null &&
        feedSource != null &&
        entry.hlc == pollOnlyHlc &&
        feedSource.hlc == pollOnlyHlc

private fun collectSentDirtyMembershipHlcs(
    rows: List<CollectionEntryEntity>
): Map<Pair<String, String>, String> =
    rows.filter { it.isLocalDirty }.associate { Pair(it.collectionId, it.entryId) to it.hlc }

private fun collectSentDirtyComparisonHlcs(
    rows: List<ComparisonEntity>,
    sentIds: Set<String>,
): Map<String, String> =
    rows.filter { it.isLocalDirty && it.id in sentIds }.associate { it.id to it.hlc }

private fun collectSentDirtyTombstoneHlcs(
    rows: List<TombstoneEntity>
): Map<Pair<String, String>, String> =
    rows.filter { it.isLocalDirty }.associate { Pair(it.entityType, it.naturalKey) to it.hlc }

private fun collectSentDirtyFeedLinkHlcs(
    rows: List<FeedLinkEntity>
): Map<Pair<String, String>, String> =
    rows.filter { it.isLocalDirty }.associate { Pair(it.feedAId, it.feedBId) to it.hlc }

private fun collectSentDirtyEntryLinkHlcs(
    rows: List<EntryLinkEntity>
): Map<Pair<String, String>, String> =
    rows.filter { it.isLocalDirty }.associate { Pair(it.entryAId, it.entryBId) to it.hlc }

private fun collectSentDirtyRebroadcastLinkHlcs(
    rows: List<RebroadcastLinkEntity>
): Map<Pair<String, String>, String> =
    rows
        .filter { it.isLocalDirty }
        .associate { Pair(it.originalEntryId, it.rebroadcastEntryId) to it.hlc }

private fun collectSentDirtyStateHlcs(
    budgetEntries: List<EntryEntity>,
    wireStateIds: Set<String>,
    statesById: Map<String, EntryStateEntity>,
): Map<String, String> =
    budgetEntries
        .filter { it.id in wireStateIds }
        .mapNotNull { entry ->
            statesById[entry.id]?.takeIf { it.isLocalDirty }?.let { entry.id to it.hlc }
        }
        .toMap()

private fun collectSentDirtyFeedVersions(
    budgetEntries: List<EntryEntity>,
    unsyncedFeedIds: Set<String>,
    feedSourcesById: Map<String, FeedSourceEntity>,
): Map<String, SentFeedSourceVersion> =
    budgetEntries
        .filter { it.id !in unsyncedFeedIds }
        .mapNotNull { entry ->
            feedSourcesById[entry.id]
                ?.takeIf { it.isLocalDirty }
                ?.let { entry.id to it.toSentVersion() }
        }
        .toMap()

private fun buildPeerSyncRequestDto(
    config: PeerSyncRequestConfig,
    snap: OutgoingGraphSnapshot,
    slices: PreparedOutgoingSlices,
    part: PartitionedOutgoingEntries,
    filtered: FilteredOutgoingSlices,
    wireComparisons: List<SyncComparisonDto>,
    boardSlice: PreparedOutgoingBoards,
): PeerSyncRequestDto {
    val effectiveWeight =
        if (config.networkTier == NetworkTier.OFFLINE) 0.0 else config.weightOverride
    val sinceSeq = config.sinceSeq.coerceAtLeast(0L)
    return PeerSyncRequestDto(
        peerId = config.peerId,
        deviceName = config.deviceName,
        networkTier = config.networkTier.wireValue,
        weight = effectiveWeight,
        sinceSeq = sinceSeq,
        clientHlc = snap.clientHlc,
        entries = part.wireEntries,
        collectionEntries = toWireCollectionEntryDtos(filtered.memberships),
        collectionGenerators = toWireGeneratorDtos(filtered.generators),
        consumptionLog = toWireConsumptionLogDtos(filtered.logs),
        comparisons = wireComparisons,
        tombstones = toWireTombstoneDtos(slices.sentTombstones),
        boards = boardSlice.wireBoards,
        boardItemStates = boardSlice.wireBoardItemStates,
        feedLinks = toWireFeedLinkDtos(filtered.feedLinks),
        entryLinks = toWireEntryLinkDtos(filtered.entryLinks),
        rebroadcastLinks = toWireRebroadcastLinkDtos(filtered.rebroadcastLinks),
        rebroadcastCues = toWireRebroadcastCueDtos(filtered.rebroadcastCues),
        omitUnchangedEcho = sinceSeq > 0L && !config.isResetRetry,
    )
}

private fun collectAllSkippedLocalOnlyRows(
    snap: OutgoingGraphSnapshot,
    slices: PreparedOutgoingSlices,
    boardSlice: PreparedOutgoingBoards,
    budgetEntryIds: Set<String>,
    wireStateIds: Set<String>,
): SkippedLocalOnlyDirtyRows {
    val skippedStates = LinkedHashMap<String, String>()
    for (state in snap.statesById.values) {
        if (!state.isLocalDirty) continue
        val skippedForEntry = state.entryId in slices.intentionallySkippedEntryIds
        val strippedOnSentEntry = state.entryId in budgetEntryIds && state.entryId !in wireStateIds
        if (skippedForEntry || strippedOnSentEntry) {
            skippedStates[state.entryId] = state.hlc
        }
    }
    val skippedFeeds =
        snap.feedSourcesById.values
            .filter { it.isLocalDirty && it.collectionId in slices.unsyncedFeedIds }
            .associate { it.collectionId to it.toSentVersion() }
    return slices.skippedLocalOnly.copy(
        stateHlcById = skippedStates,
        feedSourceVersionById = skippedFeeds,
        boardVersionById = boardSlice.skippedBoardVersionById,
        boardSnapshotHlcById = boardSlice.skippedBoardSnapshotHlcById,
        boardItemStateHlcByKey = boardSlice.skippedBoardItemStateHlcByKey,
    )
}

private fun mergeDeferredOverflowRows(
    snap: OutgoingGraphSnapshot,
    slices: PreparedOutgoingSlices,
    filtered: FilteredOutgoingSlices,
    boardSlice: PreparedOutgoingBoards,
): DeferredOverflowRows =
    DeferredOverflowRows(
        membershipKeys =
            slices.deferredFromCaps.membershipKeys +
                filtered.deferredByOverflow.membershipKeys +
                snap.unloadedInitialOverflow.membershipKeys,
        generatorIds =
            slices.deferredFromCaps.generatorIds + filtered.deferredByOverflow.generatorIds,
        logIds =
            slices.deferredFromCaps.logIds +
                filtered.deferredByOverflow.logIds +
                snap.unloadedInitialOverflow.logIds,
        comparisonIds =
            slices.deferredFromCaps.comparisonIds +
                filtered.deferredByOverflow.comparisonIds +
                snap.unloadedInitialOverflow.comparisonIds,
        tombstoneKeys = slices.deferredFromCaps.tombstoneKeys,
        boardIds = boardSlice.deferredBoardIds,
        boardSnapshotIds = boardSlice.deferredBoardSnapshotIds,
        boardItemStateKeys = boardSlice.deferredBoardItemStateKeys,
        feedLinkKeys =
            slices.deferredFromCaps.feedLinkKeys +
                filtered.deferredByOverflow.feedLinkKeys +
                snap.unloadedInitialOverflow.feedLinkKeys,
        entryLinkKeys =
            slices.deferredFromCaps.entryLinkKeys +
                filtered.deferredByOverflow.entryLinkKeys +
                snap.unloadedInitialOverflow.entryLinkKeys,
        rebroadcastLinkKeys =
            slices.deferredFromCaps.rebroadcastLinkKeys +
                filtered.deferredByOverflow.rebroadcastLinkKeys +
                snap.unloadedInitialOverflow.rebroadcastLinkKeys,
        rebroadcastCueIds =
            slices.deferredFromCaps.rebroadcastCueIds +
                filtered.deferredByOverflow.rebroadcastCueIds +
                snap.unloadedInitialOverflow.rebroadcastCueIds,
        hasTruncatedDirtyPages = snap.hasTruncatedDirtyPages,
    )
