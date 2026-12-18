package com.grayvines.roche.data.sync

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.FLAG_LOCAL_HLC
import com.grayvines.roche.core.HlcClock
import com.grayvines.roche.core.PROTECTED_SYSTEM_COLLECTION_IDS
import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.core.decodeCreatorsJson
import com.grayvines.roche.core.isLocalPdfUrl
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.isUrlPlaceholderFeedTitle
import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.data.catalog.decodeComparisonOrdering
import com.grayvines.roche.data.catalog.isGeneratorEligible
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.BoardItemStateEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.entryHasCatalogHistory
import com.grayvines.roche.data.local.isDynamic
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.SyncBoardDto
import com.grayvines.roche.data.remote.SyncBoardItemDto
import com.grayvines.roche.data.remote.SyncBoardItemStateDto
import com.grayvines.roche.data.remote.SyncCollectionEntryDto
import com.grayvines.roche.data.remote.SyncCollectionGeneratorDto
import com.grayvines.roche.data.remote.SyncCollectionSpecDto
import com.grayvines.roche.data.remote.SyncComparisonDto
import com.grayvines.roche.data.remote.SyncConsumptionLogDto
import com.grayvines.roche.data.remote.SyncEntryContentDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncEntryStateDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.remote.SyncTombstoneDto
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.NewEpisodesAction
import com.grayvines.roche.model.sanitizePodcastFilter
import com.grayvines.roche.model.sanitizePodcastMinDuration
import com.grayvines.roche.model.sanitizePodcastPlaybackSpeed
import com.grayvines.roche.model.sanitizePodcastSkipSeconds
import java.util.Locale
import kotlinx.serialization.json.JsonObject
import uniffi.roche_core_ffi.FfiSyncProtocolLimits
import uniffi.roche_core_ffi.syncProtocolLimits
import uniffi.roche_core_ffi.urlIsSyncableTombstone

internal const val MAX_PEER_SYNC_PAYLOAD_BYTES = 4 * 1024 * 1024
internal const val MAX_PEER_SYNC_ENTRIES = 2_000
private const val MAX_SYNC_COLLECTION_ENTRIES = 8_000
private const val MAX_SYNC_CONSUMPTION_LOG = 8_000
private const val MAX_SYNC_COMPARISONS = 8_000
private const val MAX_SYNC_TOMBSTONES = 8_000
private const val SYNC_FULL_BUFFER_SLACK = 512
private const val MAX_SYNC_BOARD_ITEM_STATES = 8_000
private const val ENTRY_JSON_BASE_BYTES = 512
private const val BOARD_ITEM_JSON_BASE_BYTES = 256
private const val UTF8_JSON_ESCAPE_FACTOR = 2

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
    val byteOverflowEntryIds: Set<String> = emptySet(),
    val countOverflowEntryIds: Set<String> = emptySet(),
    val quarantineDeferredEntryIds: Set<String> = emptySet(),
    val skippedLocalOnly: SkippedLocalOnlyDirtyRows = SkippedLocalOnlyDirtyRows(),
    val deferredOverflow: DeferredOverflowRows = DeferredOverflowRows(),
    val markDeferredRowsDirty: Boolean = false,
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
                request.boards
                    .filter { !it.snapshotItems.isNullOrEmpty() }
                    .mapTo(LinkedHashSet()) { it.id }
            } else {
                sentBoardSnapshotHlcById.keys
            }
}

private data class OutgoingGraphSnapshot(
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
    val unloadedInitialOverflow: UnloadedInitialOverflow = UnloadedInitialOverflow(),
    val hasTruncatedDirtyPages: Boolean = false,
    val clientHlc: String?,
)

private data class CleanSliceLoadResult<T, K>(
    val rows: List<T>,
    val meta: CleanSliceLoadMeta<K>,
)

private data class SliceSelection<T, K>(
    val sent: List<T>,
    val deferredKeys: Set<K>,
    val skippedDirtyHlcByKey: Map<K, String>,
)

private data class EntrySelectionResult(
    val eligibleEntries: List<EntryEntity>,
    val intentionallySkippedEntryIds: Set<String>,
    val skippedEntryHlcById: Map<String, String>,
)

private data class PreparedOutgoingSlices(
    val unsyncedFeedIds: Set<String>,
    val sentMemberships: List<CollectionEntryEntity>,
    val sentLogs: List<ConsumptionLogEntity>,
    val sentComparisons: List<ComparisonEntity>,
    val sentGenerators: List<CollectionGeneratorEntity>,
    val sentTombstones: List<TombstoneEntity>,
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
    val deferredByOverflow: DeferredOverflowRows,
)

private data class OutgoingTxSnapshot(
    val snap: OutgoingGraphSnapshot,
    val slices: PreparedOutgoingSlices,
    val contentsById: Map<String, EntryContentEntity>,
    val identsByEntryId: Map<String, List<EntryIdentifierDto>>,
)

private data class PartitionedOutgoingEntries(
    val budgetEntries: List<EntryEntity>,
    val wireEntries: List<SyncEntryRecordDto>,
    val countOverflowIds: Set<String>,
    val byteOverflowIds: Set<String>,
    val quarantineDeferredIds: Set<String>,
    val usedBytes: Int,
)

private data class PreparedOutgoingBoards(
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

internal suspend fun buildPeerSyncRequest(
    dao: RocheDao,
    config: PeerSyncRequestConfig,
): PeerSyncRequestDto = buildTrackedPeerSyncRequest(dao, config).request

internal suspend fun buildTrackedPeerSyncRequest(
    dao: RocheDao,
    config: PeerSyncRequestConfig,
): TrackedOutgoingSyncBatch {
    val limits = syncProtocolLimits()
    val txSnap = dao.executeInTransaction {
        val loadedSnap = loadOutgoingGraphSnapshot(dao, config)
        val loadedSlices = prepareOutgoingSlices(loadedSnap, config, limits)
        val cappedIds = loadedSlices.eligibleEntries.take(MAX_PEER_SYNC_ENTRIES).map { it.id }
        val contentsById = loadEntryContentsByIds(dao, cappedIds, loadedSlices.unsyncedFeedIds)
        val identsByEntryId = loadDeltaIdentsByEntryId(dao, cappedIds.toSet())
        OutgoingTxSnapshot(
            snap = loadedSnap,
            slices = loadedSlices,
            contentsById = contentsById,
            identsByEntryId = identsByEntryId,
        )
    }
    val resolvedSnap = txSnap.snap
    val resolvedSlices = txSnap.slices
    val part = partitionOutgoingEntries(txSnap, config, limits)
    val allCountOverflowIds = part.countOverflowIds + resolvedSnap.unloadedInitialOverflow.entryIds
    val nonQuarantineOverflowIds = allCountOverflowIds + part.byteOverflowIds
    val quarantineOverflowIds = config.quarantinedEntryIds + part.quarantineDeferredIds
    val filtered =
        filterNonOverflowSlices(resolvedSlices, nonQuarantineOverflowIds, quarantineOverflowIds)
    val boardSlice =
        prepareOutgoingBoards(
            snap = resolvedSnap,
            config = config,
            limits = limits,
            entriesUsedBytes = part.usedBytes,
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
    )
}

private fun filterNonOverflowSlices(
    slices: PreparedOutgoingSlices,
    nonQuarantineOverflowIds: Set<String>,
    quarantineOverflowIds: Set<String>,
): FilteredOutgoingSlices {
    if (nonQuarantineOverflowIds.isEmpty() && quarantineOverflowIds.isEmpty()) {
        return FilteredOutgoingSlices(
            memberships = slices.sentMemberships,
            generators = slices.sentGenerators,
            logs = slices.sentLogs,
            comparisons = slices.sentComparisons,
            deferredByOverflow = DeferredOverflowRows(),
        )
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
        )
    return FilteredOutgoingSlices(
        memberships = keptMemberships,
        generators = keptGenerators,
        logs = keptLogs,
        comparisons = keptComps,
        deferredByOverflow =
            DeferredOverflowRows(
                membershipKeys = deferredMemKeys,
                generatorIds = deferredGenIds,
                logIds = deferredLogIds,
                comparisonIds = deferredCompIds,
            ),
    )
}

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
): Pair<List<ComparisonEntity>, Set<String>> {
    val kept = ArrayList<ComparisonEntity>(comparisons.size)
    val deferred = LinkedHashSet<String>()
    for (comp in comparisons) {
        val orderingIds = decodeComparisonOrdering(comp.orderingJson)?.flatten() ?: continue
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

private fun prepareOutgoingSlices(
    snap: OutgoingGraphSnapshot,
    config: PeerSyncRequestConfig,
    limits: FfiSyncProtocolLimits,
): PreparedOutgoingSlices {
    val isInitial = config.isInitialFullSync
    val unsyncedFeedIds = snap.unsyncedFeedIds
    val localOnlyPdfIds = collectLocalOnlyPdfIds(snap)
    val catalogRefIds = snap.catalogRefIds - localOnlyPdfIds
    val unsyncedInboxOnlyIds = collectUnsyncedInboxOnlyIds(snap, catalogRefIds) + localOnlyPdfIds
    val excludedGraphRefIds = unsyncedInboxOnlyIds + unsyncedFeedIds

    val memSel = selectOutgoingMemberships(snap, excludedGraphRefIds, isInitial)
    val logSel = selectOutgoingLogs(snap.logs, excludedGraphRefIds, isInitial)
    val compSel = selectOutgoingComparisons(snap.comparisons, excludedGraphRefIds, isInitial)
    val genSel =
        selectOutgoingGenerators(snap, excludedGraphRefIds, isInitial, limits.maxGenerators.toInt())
    val tombSel = selectOutgoingTombstones(snap.tombstones, isInitial)

    val outgoingChildRefs =
        resolveOutgoingChildRefs(isInitial, memSel.sent, genSel.sent, logSel.sent, compSel.sent)
    val entrySelection =
        selectEligibleOutgoingEntries(
            snap = snap,
            config = config,
            excludedGraphRefIds = excludedGraphRefIds,
            outgoingChildRefs = outgoingChildRefs,
        )
    return buildPreparedOutgoingSlices(
        unsyncedFeedIds,
        memSel,
        logSel,
        compSel,
        genSel,
        tombSel,
        entrySelection,
    )
}

private fun buildPreparedOutgoingSlices(
    unsyncedFeedIds: Set<String>,
    memSel: SliceSelection<CollectionEntryEntity, Pair<String, String>>,
    logSel: SliceSelection<ConsumptionLogEntity, String>,
    compSel: SliceSelection<ComparisonEntity, String>,
    genSel: SliceSelection<CollectionGeneratorEntity, String>,
    tombSel: SliceSelection<TombstoneEntity, Pair<String, String>>,
    entrySelection: EntrySelectionResult,
): PreparedOutgoingSlices =
    PreparedOutgoingSlices(
        unsyncedFeedIds = unsyncedFeedIds,
        sentMemberships = memSel.sent,
        sentLogs = logSel.sent,
        sentComparisons = compSel.sent,
        sentGenerators = genSel.sent,
        sentTombstones = tombSel.sent,
        eligibleEntries = entrySelection.eligibleEntries,
        intentionallySkippedEntryIds = entrySelection.intentionallySkippedEntryIds,
        skippedLocalOnly =
            SkippedLocalOnlyDirtyRows(
                entryHlcById = entrySelection.skippedEntryHlcById,
                membershipHlcByKey = memSel.skippedDirtyHlcByKey,
                generatorHlcById = genSel.skippedDirtyHlcByKey,
                logHlcById = logSel.skippedDirtyHlcByKey,
                comparisonHlcById = compSel.skippedDirtyHlcByKey,
                tombstoneHlcByKey = tombSel.skippedDirtyHlcByKey,
            ),
        deferredFromCaps =
            DeferredOverflowRows(
                membershipKeys = memSel.deferredKeys,
                generatorIds = genSel.deferredKeys,
                logIds = logSel.deferredKeys,
                comparisonIds = compSel.deferredKeys,
                tombstoneKeys = tombSel.deferredKeys,
            ),
    )

private fun collectLocalOnlyPdfIds(snap: OutgoingGraphSnapshot): Set<String> =
    snap.entries.filter { isLocalPdfUrl(it.url) }.mapTo(HashSet()) { it.id }

private fun resolveOutgoingChildRefs(
    isInitial: Boolean,
    sentMemberships: List<CollectionEntryEntity>,
    sentGenerators: List<CollectionGeneratorEntity>,
    sentLogs: List<ConsumptionLogEntity>,
    sentComparisons: List<ComparisonEntity>,
): Set<String> {
    val refs =
        collectReferencedIdsFromSlices(sentMemberships, sentGenerators, sentLogs, sentComparisons)
    return if (isInitial) refs else refs - PROTECTED_SYSTEM_COLLECTION_IDS
}

private suspend fun loadEntryContentsByIds(
    dao: RocheDao,
    entryIds: List<String>,
    unsyncedFeedIds: Set<String>,
): Map<String, EntryContentEntity> {
    val fetchIds = entryIds.filter { it !in unsyncedFeedIds }
    if (fetchIds.isEmpty()) return emptyMap()
    val result = HashMap<String, EntryContentEntity>(fetchIds.size)
    for (chunk in fetchIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (row in dao.getEntryContentsByIds(chunk)) {
            result[row.entryId] = row
        }
    }
    return result
}

private fun partitionOutgoingEntries(
    txSnap: OutgoingTxSnapshot,
    config: PeerSyncRequestConfig,
    limits: FfiSyncProtocolLimits,
): PartitionedOutgoingEntries {
    val eligibleEntries = txSnap.slices.eligibleEntries
    val unsyncedFeedIds = txSnap.slices.unsyncedFeedIds
    val cappedEntries = eligibleEntries.take(MAX_PEER_SYNC_ENTRIES)
    val rawCountOverflowIds =
        eligibleEntries.drop(MAX_PEER_SYNC_ENTRIES).mapTo(LinkedHashSet()) { it.id }
    val (rawBudgetEntries, rawByteOverflowIds) =
        splitEntriesByByteBudget(
            cappedEntries = cappedEntries,
            contentsById = txSnap.contentsById,
            unsyncedFeedIds = unsyncedFeedIds,
            maxBytes = config.maxPayloadBytes,
            maxEntries = config.maxEntries,
        )
    val deferred =
        deferMergedStubsInOverflow(
            initialBudgetEntries = rawBudgetEntries,
            countOverflowIds = rawCountOverflowIds,
            byteOverflowIds = rawByteOverflowIds,
            quarantinedIds = config.quarantinedEntryIds,
        )
    val orderedBudgetEntries = orderEntriesMergeTargetsFirst(deferred.budgetEntries)
    val maxInlineHtmlBytes = limits.maxInlineHtmlBytes.toInt()
    val wireEntries = orderedBudgetEntries.map { entry ->
        toSyncEntryRecordDto(
            entry = entry,
            snap = txSnap.snap,
            contentsById = txSnap.contentsById,
            identsByEntryId = txSnap.identsByEntryId,
            unsyncedFeedIds = unsyncedFeedIds,
            maxInlineHtmlBytes = maxInlineHtmlBytes,
        )
    }
    val usedBytes = orderedBudgetEntries.sumOf {
        estimateSyncEntryBytes(it, txSnap.contentsById, unsyncedFeedIds)
    }
    return PartitionedOutgoingEntries(
        budgetEntries = orderedBudgetEntries,
        wireEntries = wireEntries,
        countOverflowIds = deferred.countOverflowIds,
        byteOverflowIds = deferred.byteOverflowIds,
        quarantineDeferredIds = deferred.quarantineDeferredIds,
        usedBytes = usedBytes,
    )
}

private fun selectOutgoingLogs(
    logs: List<ConsumptionLogEntity>,
    excludedGraphRefIds: Set<String>,
    isInitial: Boolean,
): SliceSelection<ConsumptionLogEntity, String> {
    val eligible = ArrayList<ConsumptionLogEntity>()
    val skippedDirty = LinkedHashMap<String, String>()
    for (log in logs) {
        if (log.entryId in excludedGraphRefIds) {
            if (log.isLocalDirty) {
                skippedDirty[log.id] = log.hlc
            }
        } else if (isInitial || log.isLocalDirty) {
            eligible.add(log)
        }
    }
    val sorted =
        eligible.sortedWith(
            compareByDescending<ConsumptionLogEntity> { it.isLocalDirty }
                .thenComparator { a, b -> compareHlc(a.hlc, b.hlc) }
        )
    val sent = sorted.take(MAX_SYNC_CONSUMPTION_LOG)
    val deferred = sorted.drop(MAX_SYNC_CONSUMPTION_LOG).mapTo(LinkedHashSet()) { it.id }
    return SliceSelection(sent, deferred, skippedDirty)
}

private fun selectOutgoingComparisons(
    comparisons: List<ComparisonEntity>,
    excludedGraphRefIds: Set<String>,
    isInitial: Boolean,
): SliceSelection<ComparisonEntity, String> {
    val eligible = ArrayList<ComparisonEntity>()
    val skippedDirty = LinkedHashMap<String, String>()
    for (comp in comparisons) {
        if (!isSyncableComparison(comp, excludedGraphRefIds)) {
            if (comp.isLocalDirty) {
                skippedDirty[comp.id] = comp.hlc
            }
        } else if (isInitial || comp.isLocalDirty) {
            eligible.add(comp)
        }
    }
    val sorted =
        eligible.sortedWith(
            compareByDescending<ComparisonEntity> { it.isLocalDirty }
                .thenComparator { a, b -> compareHlc(a.hlc, b.hlc) }
        )
    val sent = sorted.take(MAX_SYNC_COMPARISONS)
    val deferred = sorted.drop(MAX_SYNC_COMPARISONS).mapTo(LinkedHashSet()) { it.id }
    return SliceSelection(sent, deferred, skippedDirty)
}

private fun isSyncableComparison(comp: ComparisonEntity, excludedIds: Set<String>): Boolean {
    val scopeId = comp.scopeCollectionId?.trim().orEmpty()
    val ids = decodeComparisonOrdering(comp.orderingJson)?.flatten()
    return (scopeId.isEmpty() || scopeId !in excludedIds) &&
        ids != null &&
        ids.none { it.trim() in excludedIds }
}

private suspend fun loadOutgoingGraphSnapshot(
    dao: RocheDao,
    config: PeerSyncRequestConfig,
): OutgoingGraphSnapshot =
    if (config.isInitialFullSync) {
        loadFullOutgoingSnapshot(dao, config)
    } else {
        loadDeltaOutgoingSnapshot(dao, config)
    }

private suspend fun loadFullOutgoingSnapshot(
    dao: RocheDao,
    config: PeerSyncRequestConfig,
): OutgoingGraphSnapshot {
    val specsById = dao.getAllCollectionSpecs().associateBy { it.collectionId }
    val feedSourcesById = dao.getAllFeedSources().associateBy { it.collectionId }
    val unsyncedFeedIds = collectUnsyncedFeedIds(feedSourcesById)
    val entryIdsInUnsyncedFeeds = loadEntryIdsInUnsyncedFeeds(dao, unsyncedFeedIds)
    val dirtySlice = loadDirtyGraphSlice(dao, loadAllGenerators = true)
    val entries = loadBoundedFullEntries(dao, config, specsById, feedSourcesById, dirtySlice)
    val loadedIds = entries.mapTo(LinkedHashSet(entries.size)) { it.id }
    val statesById = loadDeltaStatesById(dao, dirtySlice.states, loadedIds)
    val memLoad = loadFullCleanMemberships(dao, dirtySlice.memberships, loadedIds)
    val logLoad = loadFullCleanLogs(dao, dirtySlice.logs, loadedIds)
    val compLoad = loadFullCleanComparisons(dao, dirtySlice.comparisons, loadedIds)
    val unloadedOverflow =
        loadInitialUnloadedOverflow(
            dao,
            loadedIds,
            specsById,
            unsyncedFeedIds,
            entryIdsInUnsyncedFeeds,
            memLoad.meta,
            logLoad.meta,
            compLoad.meta,
        )
    val allBoards = dao.getAllBoards()
    val catalogRefIds =
        loadDeltaCatalogRefIds(dao, entries, statesById, unsyncedFeedIds, entryIdsInUnsyncedFeeds)
    return OutgoingGraphSnapshot(
        entries = entries,
        statesById = statesById,
        specsById = specsById,
        feedSourcesById = feedSourcesById,
        unsyncedFeedIds = unsyncedFeedIds,
        entryIdsInUnsyncedFeeds = entryIdsInUnsyncedFeeds,
        catalogRefIds = catalogRefIds,
        dirtyChildRefIds = dirtySlice.childRefIds,
        memberships = memLoad.rows,
        generators = dirtySlice.generators,
        logs = logLoad.rows,
        comparisons = compLoad.rows,
        tombstones = dao.getAllTombstones(),
        boards = allBoards,
        unsyncedBoardIds = collectUnsyncedBoardIds(allBoards),
        boardItemsByBoardId = dao.getAllBoardItems().groupBy { it.boardId },
        boardItemStates = dao.getAllBoardItemStates(),
        unloadedInitialOverflow = unloadedOverflow,
        hasTruncatedDirtyPages = dirtySlice.hasTruncatedDirtyPages,
        clientHlc = resolveOutgoingClientHlc(dao, config.peerId),
    )
}

private data class DirtyGraphSlice(
    val states: List<EntryStateEntity>,
    val feedSources: List<FeedSourceEntity>,
    val memberships: List<CollectionEntryEntity>,
    val generators: List<CollectionGeneratorEntity>,
    val logs: List<ConsumptionLogEntity>,
    val comparisons: List<ComparisonEntity>,
    val childRefIds: Set<String>,
    val hasTruncatedDirtyPages: Boolean = false,
)

private suspend fun loadDirtyGraphSlice(
    dao: RocheDao,
    loadAllGenerators: Boolean,
): DirtyGraphSlice {
    val memLimit = MAX_SYNC_COLLECTION_ENTRIES + SYNC_FULL_BUFFER_SLACK
    val logLimit = MAX_SYNC_CONSUMPTION_LOG + SYNC_FULL_BUFFER_SLACK
    val compLimit = MAX_SYNC_COMPARISONS + SYNC_FULL_BUFFER_SLACK
    val memberships = dao.getDirtyMembershipsPage(memLimit)
    val logs = dao.getDirtyLogsPage(logLimit)
    val comparisons = dao.getDirtyComparisonsPage(compLimit)
    val generators =
        if (loadAllGenerators) {
            dao.getAllCollectionGenerators()
        } else {
            dao.getDirtyCollectionGenerators()
        }
    val dirtyGenerators =
        if (loadAllGenerators) generators.filter { it.isLocalDirty } else generators
    val childRefIds =
        collectReferencedIdsFromSlices(memberships, dirtyGenerators, logs, comparisons)
    val hasTruncatedDirtyPages =
        memberships.size >= memLimit || logs.size >= logLimit || comparisons.size >= compLimit
    return DirtyGraphSlice(
        states = dao.getDirtyEntryStates(),
        feedSources = dao.getDirtyFeedSources(),
        memberships = memberships,
        generators = generators,
        logs = logs,
        comparisons = comparisons,
        childRefIds = childRefIds,
        hasTruncatedDirtyPages = hasTruncatedDirtyPages,
    )
}

private suspend fun loadInitialUnloadedOverflow(
    dao: RocheDao,
    loadedIds: Set<String>,
    specsById: Map<String, CollectionSpecEntity>,
    unsyncedFeedIds: Set<String>,
    entryIdsInUnsyncedFeeds: Set<String>,
    memMeta: CleanSliceLoadMeta<Pair<String, String>>,
    logMeta: CleanSliceLoadMeta<String>,
    compMeta: CleanSliceLoadMeta<String>,
): UnloadedInitialOverflow {
    val unloadedEntryIds =
        loadUnloadedInitialEntryIds(dao, loadedIds, unsyncedFeedIds, entryIdsInUnsyncedFeeds)
    return UnloadedInitialOverflow(
        entryIds = unloadedEntryIds,
        membershipKeys =
            loadUnloadedInitialMemberships(
                dao,
                memMeta,
                specsById,
                unsyncedFeedIds,
                unloadedEntryIds,
            ),
        logIds = loadUnloadedInitialLogIds(dao, logMeta),
        comparisonIds = loadUnloadedInitialComparisonIds(dao, compMeta),
    )
}

private suspend fun loadFullCleanMemberships(
    dao: RocheDao,
    dirty: List<CollectionEntryEntity>,
    loadedEntryIds: Set<String>,
): CleanSliceLoadResult<CollectionEntryEntity, Pair<String, String>> {
    val budget = MAX_SYNC_COLLECTION_ENTRIES + SYNC_FULL_BUFFER_SLACK
    val remaining = (budget - dirty.size).coerceAtLeast(0)
    val seen = dirty.mapTo(HashSet(dirty.size)) { it.collectionId to it.entryId }
    if (remaining == 0 || loadedEntryIds.isEmpty()) {
        return CleanSliceLoadResult(dirty, CleanSliceLoadMeta(seen, hitCap = remaining == 0))
    }
    val clean = ArrayList<CollectionEntryEntity>()
    var hitCap = false
    for (chunk in loadedEntryIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        val left = remaining - clean.size
        if (left <= 0) {
            hitCap = true
            break
        }
        val fetched = dao.getCleanMembershipsForEntries(chunk, left)
        if (fetched.size >= left) {
            hitCap = true
        }
        for (mem in fetched) {
            val parentOk =
                mem.collectionId in loadedEntryIds ||
                    mem.collectionId in PROTECTED_SYSTEM_COLLECTION_IDS
            if (parentOk && seen.add(mem.collectionId to mem.entryId)) {
                clean.add(mem)
            }
        }
    }
    return CleanSliceLoadResult(dirty + clean, CleanSliceLoadMeta(seen, hitCap))
}

private suspend fun loadFullCleanLogs(
    dao: RocheDao,
    dirty: List<ConsumptionLogEntity>,
    loadedEntryIds: Set<String>,
): CleanSliceLoadResult<ConsumptionLogEntity, String> {
    val budget = MAX_SYNC_CONSUMPTION_LOG + SYNC_FULL_BUFFER_SLACK
    val remaining = (budget - dirty.size).coerceAtLeast(0)
    val seen = dirty.mapTo(HashSet(dirty.size)) { it.id }
    if (remaining == 0 || loadedEntryIds.isEmpty()) {
        return CleanSliceLoadResult(dirty, CleanSliceLoadMeta(seen, hitCap = remaining == 0))
    }
    val clean = ArrayList<ConsumptionLogEntity>()
    var hitCap = false
    for (chunk in loadedEntryIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        val left = remaining - clean.size
        if (left <= 0) {
            hitCap = true
            break
        }
        val fetched = dao.getCleanLogsForEntries(chunk, left)
        if (fetched.size >= left) {
            hitCap = true
        }
        for (log in fetched) {
            if (seen.add(log.id)) {
                clean.add(log)
            }
        }
    }
    return CleanSliceLoadResult(dirty + clean, CleanSliceLoadMeta(seen, hitCap))
}

private suspend fun loadFullCleanComparisons(
    dao: RocheDao,
    dirty: List<ComparisonEntity>,
    loadedEntryIds: Set<String>,
): CleanSliceLoadResult<ComparisonEntity, String> {
    val budget = MAX_SYNC_COMPARISONS + SYNC_FULL_BUFFER_SLACK
    val remaining = (budget - dirty.size).coerceAtLeast(0)
    val seen = dirty.mapTo(HashSet(dirty.size)) { it.id }
    if (remaining == 0 || loadedEntryIds.isEmpty()) {
        return CleanSliceLoadResult(dirty, CleanSliceLoadMeta(seen, hitCap = remaining == 0))
    }
    val fetched = dao.getCleanComparisonsByTsPage(remaining)
    val hitCap = fetched.size >= remaining
    val clean = ArrayList<ComparisonEntity>(fetched.size)
    val deferredForUnloadedEntries = LinkedHashSet<String>()
    for (comp in fetched) {
        val scopeOk =
            comp.scopeCollectionId.isNullOrBlank() || comp.scopeCollectionId in loadedEntryIds
        val ids = decodeComparisonOrdering(comp.orderingJson)?.flatten()
        if (ids != null) {
            val allLoaded = scopeOk && ids.all { it.trim() in loadedEntryIds }
            if (allLoaded && seen.add(comp.id)) {
                clean.add(comp)
            } else if (!allLoaded && comp.id !in seen) {
                deferredForUnloadedEntries.add(comp.id)
            }
        }
    }
    return CleanSliceLoadResult(
        rows = dirty + clean,
        meta = CleanSliceLoadMeta(seen, hitCap, deferredForUnloadedEntries),
    )
}

private suspend fun loadBoundedFullEntries(
    dao: RocheDao,
    config: PeerSyncRequestConfig,
    specsById: Map<String, CollectionSpecEntity>,
    feedSourcesById: Map<String, FeedSourceEntity>,
    dirtySlice: DirtyGraphSlice,
): List<EntryEntity> {
    val entryBudget = MAX_PEER_SYNC_ENTRIES + SYNC_FULL_BUFFER_SLACK
    val dirtyEntries = dao.getDirtyEntriesPage(entryBudget)
    val byId = LinkedHashMap<String, EntryEntity>(entryBudget)
    dirtyEntries.forEach { byId[it.id] = it }
    val priorityIds = buildSet {
        dirtySlice.states.forEach { add(it.entryId) }
        dirtySlice.feedSources.forEach { add(it.collectionId) }
        addAll(config.forcedEntryIds)
        addAll(dirtySlice.childRefIds)
        addAll(feedSourcesById.keys)
        addAll(specsById.keys)
    }
    fetchMissingEntriesInto(dao, priorityIds, byId)
    val remainingAfterPriority = (entryBudget - byId.size).coerceAtLeast(0)
    if (remainingAfterPriority > 0) {
        val recentStateIds = dao.getRecentEntryStatesPage(remainingAfterPriority).map { it.entryId }
        fetchMissingEntriesInto(dao, recentStateIds, byId, maxTotal = entryBudget)
    }
    if (byId.size < entryBudget) {
        for (entry in dao.getCleanEntriesByUpdatedPage(entryBudget)) {
            if (byId.size >= entryBudget) break
            byId.putIfAbsent(entry.id, entry)
        }
    }
    followMergeTargetChain(dao, byId)
    return byId.values.toList()
}

private suspend fun fetchMissingEntriesInto(
    dao: RocheDao,
    ids: Collection<String>,
    byId: MutableMap<String, EntryEntity>,
    maxTotal: Int = Int.MAX_VALUE,
) {
    val missing = ids.filter { it !in byId }
    for (chunk in missing.chunked(SYNC_BIND_CHUNK_SIZE)) {
        if (byId.size >= maxTotal) break
        for (entry in dao.getEntriesByIds(chunk)) {
            if (byId.size >= maxTotal) break
            byId.putIfAbsent(entry.id, entry)
        }
    }
}

private suspend fun loadDeltaOutgoingSnapshot(
    dao: RocheDao,
    config: PeerSyncRequestConfig,
): OutgoingGraphSnapshot {
    val specsById = dao.getAllCollectionSpecs().associateBy { it.collectionId }
    val feedSourcesById = dao.getAllFeedSources().associateBy { it.collectionId }
    val unsyncedFeedIds = collectUnsyncedFeedIds(feedSourcesById)
    val dirtyEntryLimit = MAX_PEER_SYNC_ENTRIES + SYNC_FULL_BUFFER_SLACK
    val dirtyEntries = dao.getDirtyEntriesPage(dirtyEntryLimit)
    val dirtySlice = loadDirtyGraphSlice(dao, loadAllGenerators = false)
    val allBoards = dao.getAllBoards()
    val unsyncedBoardIds = collectUnsyncedBoardIds(allBoards)
    val dirtyBoards = allBoards.filter { it.isLocalDirty || it.isSnapshotDirty }
    val entryIdsInUnsyncedFeeds = loadEntryIdsInUnsyncedFeeds(dao, unsyncedFeedIds)
    val candidateEntryIds =
        collectDeltaCandidateEntryIds(
            dirtyEntries = dirtyEntries,
            dirtyStates = dirtySlice.states,
            dirtyFeedSources = dirtySlice.feedSources,
            forcedEntryIds = config.forcedEntryIds,
            childRefIds = dirtySlice.childRefIds,
        )
    val entries = loadDeltaEntries(dao, dirtyEntries, candidateEntryIds)
    val loadedIds = entries.mapTo(LinkedHashSet(entries.size)) { it.id }
    val statesById = loadDeltaStatesById(dao, dirtySlice.states, loadedIds)
    return OutgoingGraphSnapshot(
        entries = entries,
        statesById = statesById,
        specsById = specsById,
        feedSourcesById = feedSourcesById,
        unsyncedFeedIds = unsyncedFeedIds,
        entryIdsInUnsyncedFeeds = entryIdsInUnsyncedFeeds,
        catalogRefIds =
            loadDeltaCatalogRefIds(
                dao,
                entries,
                statesById,
                unsyncedFeedIds,
                entryIdsInUnsyncedFeeds,
            ),
        dirtyChildRefIds = dirtySlice.childRefIds,
        memberships = dirtySlice.memberships,
        generators = dirtySlice.generators,
        logs = dirtySlice.logs,
        comparisons = dirtySlice.comparisons,
        tombstones = dao.getDirtyTombstones(),
        boards = dirtyBoards,
        unsyncedBoardIds = unsyncedBoardIds,
        boardItemsByBoardId = loadDeltaBoardItemsByBoardId(dao, dirtyBoards),
        boardItemStates = dao.getDirtyBoardItemStates(),
        hasTruncatedDirtyPages =
            dirtyEntries.size >= dirtyEntryLimit || dirtySlice.hasTruncatedDirtyPages,
        clientHlc = resolveOutgoingClientHlc(dao, config.peerId),
    )
}

private suspend fun loadDeltaBoardItemsByBoardId(
    dao: RocheDao,
    dirtyBoards: List<BoardEntity>,
): Map<String, List<BoardItemEntity>> {
    val dirtySnapshotBoardIds = dirtyBoards.filter { it.isSnapshotDirty }.map { it.id }
    if (dirtySnapshotBoardIds.isEmpty()) return emptyMap()
    return dirtySnapshotBoardIds
        .chunked(SYNC_BIND_CHUNK_SIZE)
        .flatMap { dao.getBoardItemsByBoardIds(it) }
        .groupBy { it.boardId }
}

private suspend fun resolveOutgoingClientHlc(dao: RocheDao, peerId: String): String =
    dao.getLocalSyncFlag(FLAG_LOCAL_HLC)
        ?: HlcClock(peerId.ifBlank { DEFAULT_LOCAL_HLC_NODE }).tick().encode()

private fun collectUnsyncedFeedIds(feedSourcesById: Map<String, FeedSourceEntity>): Set<String> =
    feedSourcesById.values
        .filterNot { isSyncablePublicUrl(it.feedUrl) }
        .mapTo(HashSet()) { it.collectionId }

private fun collectUnsyncedBoardIds(boards: List<BoardEntity>): Set<String> =
    boards.filterNot { isSyncablePublicUrl(it.sourceUrl) }.mapTo(HashSet()) { it.id }

private suspend fun loadEntryIdsInUnsyncedFeeds(
    dao: RocheDao,
    unsyncedFeedIds: Set<String>,
): Set<String> {
    if (unsyncedFeedIds.isEmpty()) return emptySet()
    val result = HashSet<String>()
    for (chunk in unsyncedFeedIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (mem in dao.getMembershipsByColIds(chunk)) {
            result.add(mem.entryId)
        }
    }
    return result
}

private fun collectDeltaCandidateEntryIds(
    dirtyEntries: List<EntryEntity>,
    dirtyStates: List<EntryStateEntity>,
    dirtyFeedSources: List<FeedSourceEntity>,
    forcedEntryIds: Set<String>,
    childRefIds: Set<String>,
): Set<String> = buildSet {
    dirtyEntries.forEach { entry ->
        add(entry.id)
        entry.mergedIntoId?.trim()?.takeIf(String::isNotEmpty)?.let(::add)
    }
    dirtyStates.forEach { add(it.entryId) }
    dirtyFeedSources.forEach { add(it.collectionId) }
    addAll(forcedEntryIds)
    addAll(childRefIds)
}

private suspend fun loadDeltaEntries(
    dao: RocheDao,
    dirtyEntries: List<EntryEntity>,
    candidateEntryIds: Set<String>,
): List<EntryEntity> {
    if (candidateEntryIds.isEmpty()) return emptyList()
    val byId = LinkedHashMap<String, EntryEntity>(candidateEntryIds.size)
    for (entry in dirtyEntries) {
        byId[entry.id] = entry
    }
    val missingIds = candidateEntryIds.filter { it !in byId }
    for (chunk in missingIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (entry in dao.getEntriesByIds(chunk)) {
            byId[entry.id] = entry
        }
    }
    followMergeTargetChain(dao, byId)
    return byId.values.toList()
}

private suspend fun loadDeltaStatesById(
    dao: RocheDao,
    dirtyStates: List<EntryStateEntity>,
    candidateEntryIds: Set<String>,
): Map<String, EntryStateEntity> {
    if (candidateEntryIds.isEmpty()) return emptyMap()
    val byId = HashMap<String, EntryStateEntity>(candidateEntryIds.size)
    for (state in dirtyStates) {
        byId[state.entryId] = state
    }
    val missingIds = candidateEntryIds.filter { it !in byId }
    for (chunk in missingIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (state in dao.getEntryStatesByIds(chunk)) {
            byId[state.entryId] = state
        }
    }
    return byId
}

private suspend fun loadDeltaIdentsByEntryId(
    dao: RocheDao,
    candidateEntryIds: Set<String>,
): Map<String, List<EntryIdentifierDto>> {
    if (candidateEntryIds.isEmpty()) return emptyMap()
    val result = HashMap<String, MutableList<EntryIdentifierDto>>()
    for (chunk in candidateEntryIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (ident in dao.getEntryIdentsByEntryIds(chunk)) {
            result
                .getOrPut(ident.entryId) { ArrayList() }
                .add(EntryIdentifierDto(ident.scheme, ident.value))
        }
    }
    return result
}

private suspend fun loadDeltaCatalogRefIds(
    dao: RocheDao,
    entries: List<EntryEntity>,
    statesById: Map<String, EntryStateEntity>,
    unsyncedFeedIds: Set<String>,
    entryIdsInUnsyncedFeeds: Set<String>,
): Set<String> {
    val result = HashSet<String>()
    for (entry in entries) {
        if (isLocalPdfUrl(entry.url) || entry.id in unsyncedFeedIds) continue
        val needsCheck =
            entry.id in entryIdsInUnsyncedFeeds || hasBadSyncItemUrl(entry, statesById[entry.id])
        if (needsCheck && hasOutgoingCatalogHistory(dao, entry.id)) {
            result.add(entry.id)
        }
    }
    return result
}

private suspend fun hasOutgoingCatalogHistory(dao: RocheDao, entryId: String): Boolean =
    dao.entryHasCatalogHistory(entryId) || dao.hasComparisonScopeRaw(entryId) != 0

private fun hasBadSyncItemUrl(entry: EntryEntity, state: EntryStateEntity?): Boolean {
    val isInbox = state != null && state.inboxState != "none"
    val isLocalPdf = isLocalPdfUrl(entry.url)
    return (isInbox || isLocalPdf) && !isSyncableItemUrl(entry.url.orEmpty())
}

private fun collectUnsyncedInboxOnlyIds(
    snap: OutgoingGraphSnapshot,
    catalogRefIds: Set<String>,
): Set<String> =
    snap.entries
        .filter { entry ->
            val isUnsynced =
                entry.id in snap.entryIdsInUnsyncedFeeds ||
                    hasBadSyncItemUrl(entry, snap.statesById[entry.id])
            isUnsynced && entry.id !in catalogRefIds
        }
        .mapTo(HashSet()) { it.id }

private fun selectOutgoingMemberships(
    snap: OutgoingGraphSnapshot,
    excludedGraphRefIds: Set<String>,
    isInitial: Boolean,
): SliceSelection<CollectionEntryEntity, Pair<String, String>> {
    val eligible = ArrayList<CollectionEntryEntity>()
    val skippedDirty = LinkedHashMap<Pair<String, String>, String>()
    for (mem in snap.memberships) {
        val isExcluded =
            mem.collectionId in excludedGraphRefIds ||
                mem.entryId in excludedGraphRefIds ||
                snap.specsById[mem.collectionId]?.isDynamic == true
        if (isExcluded) {
            if (mem.isLocalDirty) {
                skippedDirty[mem.collectionId to mem.entryId] = mem.hlc
            }
        } else if (isInitial || mem.isLocalDirty) {
            eligible.add(mem)
        }
    }
    val sorted =
        eligible.sortedWith(
            compareByDescending<CollectionEntryEntity> { it.isLocalDirty }
                .thenComparator { a, b -> compareHlc(a.hlc, b.hlc) }
        )
    val sent = sorted.take(MAX_SYNC_COLLECTION_ENTRIES)
    val deferred =
        sorted.drop(MAX_SYNC_COLLECTION_ENTRIES).mapTo(LinkedHashSet()) {
            it.collectionId to it.entryId
        }
    return SliceSelection(sent, deferred, skippedDirty)
}

private fun selectOutgoingGenerators(
    snap: OutgoingGraphSnapshot,
    excludedGraphRefIds: Set<String>,
    isInitial: Boolean,
    maxGenerators: Int,
): SliceSelection<CollectionGeneratorEntity, String> {
    val eligible = ArrayList<CollectionGeneratorEntity>()
    val skippedDirty = LinkedHashMap<String, String>()
    for (gen in snap.generators) {
        val spec = snap.specsById[gen.collectionId]
        val isAllowed =
            gen.collectionId !in excludedGraphRefIds && spec != null && isGeneratorEligible(spec)
        if (!isAllowed) {
            if (gen.isLocalDirty) {
                skippedDirty[gen.collectionId] = gen.hlc
            }
        } else {
            val sanitized = sanitizeOutgoingGenerator(gen, excludedGraphRefIds)
            val includeOnInitial =
                isInitial && (sanitized.enabled || !sanitized.currentEntryId.isNullOrBlank())
            if (sanitized.isLocalDirty || includeOnInitial) {
                eligible.add(sanitized)
            }
        }
    }
    val sorted =
        eligible.sortedWith(
            compareByDescending<CollectionGeneratorEntity> { it.isLocalDirty }
                .thenComparator { a, b -> compareHlc(a.hlc, b.hlc) }
        )
    val safeLimit = maxGenerators.coerceAtLeast(1)
    val sent = sorted.take(safeLimit)
    val deferred = sorted.drop(safeLimit).mapTo(LinkedHashSet()) { it.collectionId }
    return SliceSelection(sent, deferred, skippedDirty)
}

private fun sanitizeOutgoingGenerator(
    gen: CollectionGeneratorEntity,
    excludedGraphRefIds: Set<String>,
): CollectionGeneratorEntity {
    val curId = gen.currentEntryId?.trim().orEmpty()
    return if (curId.isNotEmpty() && curId in excludedGraphRefIds) {
        gen.copy(currentEntryId = null, drawnAt = null)
    } else {
        gen
    }
}

private fun selectOutgoingTombstones(
    tombstones: List<TombstoneEntity>,
    isInitial: Boolean,
): SliceSelection<TombstoneEntity, Pair<String, String>> {
    val eligible = ArrayList<TombstoneEntity>()
    val skippedDirty = LinkedHashMap<Pair<String, String>, String>()
    for (tomb in tombstones) {
        if (!urlIsSyncableTombstone(tomb.entityType, tomb.naturalKey)) {
            if (tomb.isLocalDirty) {
                skippedDirty[tomb.entityType to tomb.naturalKey] = tomb.hlc
            }
        } else if (isInitial || tomb.isLocalDirty) {
            eligible.add(tomb)
        }
    }
    val sorted =
        eligible.sortedWith(
            compareByDescending<TombstoneEntity> { it.isLocalDirty }
                .thenComparator { a, b -> compareHlc(a.hlc, b.hlc) }
        )
    val sent = sorted.take(MAX_SYNC_TOMBSTONES)
    val deferred =
        sorted.drop(MAX_SYNC_TOMBSTONES).mapTo(LinkedHashSet()) { it.entityType to it.naturalKey }
    return SliceSelection(sent, deferred, skippedDirty)
}

private fun collectReferencedIdsFromSlices(
    memberships: List<CollectionEntryEntity>,
    generators: List<CollectionGeneratorEntity>,
    logs: List<ConsumptionLogEntity>,
    comparisons: List<ComparisonEntity>,
): Set<String> = buildSet {
    memberships.forEach {
        add(it.collectionId)
        add(it.entryId)
    }
    generators.forEach {
        add(it.collectionId)
        it.currentEntryId?.takeIf(String::isNotBlank)?.let(::add)
    }
    logs.forEach { add(it.entryId) }
    comparisons.forEach { comp ->
        comp.scopeCollectionId?.takeIf(String::isNotBlank)?.let(::add)
        decodeComparisonOrdering(comp.orderingJson)?.flatten()?.forEach { id ->
            id.trim().takeIf(String::isNotEmpty)?.let(::add)
        }
    }
}

private fun selectEligibleOutgoingEntries(
    snap: OutgoingGraphSnapshot,
    config: PeerSyncRequestConfig,
    excludedGraphRefIds: Set<String>,
    outgoingChildRefs: Set<String>,
): EntrySelectionResult {
    val isInitial = config.isInitialFullSync
    val entriesById = snap.entries.associateBy { it.id }
    val allRequiredRefs =
        resolveAllRequiredEntryRefs(snap, config, entriesById, outgoingChildRefs, isInitial)
    val eligible = ArrayList<EntryEntity>(snap.entries.size)
    val intentionallySkippedIds = HashSet<String>()
    val skippedDirtyEntryHlcs = LinkedHashMap<String, String>()
    for (entry in snap.entries) {
        if (isIntentionallySkippedLocalOnlyEntry(entry, snap, excludedGraphRefIds)) {
            intentionallySkippedIds.add(entry.id)
            if (entry.isLocalDirty) {
                skippedDirtyEntryHlcs[entry.id] = entry.hlc
            }
        } else if (isEntryEligibleForPush(entry, snap, config, isInitial, allRequiredRefs)) {
            eligible.add(entry)
        }
    }
    val sorted = sortEligibleOutgoingEntries(eligible, snap, entriesById)
    return EntrySelectionResult(sorted, intentionallySkippedIds, skippedDirtyEntryHlcs)
}

private fun resolveAllRequiredEntryRefs(
    snap: OutgoingGraphSnapshot,
    config: PeerSyncRequestConfig,
    entriesById: Map<String, EntryEntity>,
    outgoingChildRefs: Set<String>,
    isInitial: Boolean,
): Set<String> {
    val mergeSeedIds =
        snap.entries
            .filter { entry ->
                isInitial ||
                    entry.id in config.forcedEntryIds ||
                    isAnyPartDirty(entry, snap) ||
                    entry.id in outgoingChildRefs
            }
            .mapTo(HashSet()) { it.id }
    val mergeTargetRefs = collectMergeTargetChainIds(entriesById, mergeSeedIds)
    return if (isInitial) {
        outgoingChildRefs + mergeTargetRefs
    } else {
        outgoingChildRefs + mergeTargetRefs - PROTECTED_SYSTEM_COLLECTION_IDS
    }
}

private fun sortEligibleOutgoingEntries(
    eligible: List<EntryEntity>,
    snap: OutgoingGraphSnapshot,
    entriesById: Map<String, EntryEntity>,
): List<EntryEntity> {
    val dirtySeedIds =
        eligible
            .filter { isAnyPartDirty(it, snap) || it.id in snap.dirtyChildRefIds }
            .mapTo(HashSet()) { it.id }
    val dirtyMergeTargetIds = collectMergeTargetChainIds(entriesById, dirtySeedIds)
    val mergeDepths = computeMergeChainDepths(eligible)
    return eligible.sortedWith(
        compareByDescending<EntryEntity> { entry ->
                isAnyPartDirty(entry, snap) ||
                    entry.id in snap.dirtyChildRefIds ||
                    entry.id in dirtyMergeTargetIds
            }
            .thenBy { entry -> mergeDepths[entry.id] ?: 0 }
            .thenByDescending { entry ->
                entry.id in snap.specsById || entry.id in snap.feedSourcesById
            }
            .thenByDescending { snap.statesById[it.id]?.interactionUpdatedAt ?: it.updatedAt }
    )
}

private fun isIntentionallySkippedLocalOnlyEntry(
    entry: EntryEntity,
    snap: OutgoingGraphSnapshot,
    excludedGraphRefIds: Set<String>,
): Boolean {
    val spec = snap.specsById[entry.id]
    val isSeededSystemOrDynamic =
        spec != null &&
            (CollectionRole.fromWireValue(spec.role) == CollectionRole.SYSTEM || spec.isDynamic)
    return entry.id in excludedGraphRefIds || isSeededSystemOrDynamic
}

private fun isEntryEligibleForPush(
    entry: EntryEntity,
    snap: OutgoingGraphSnapshot,
    config: PeerSyncRequestConfig,
    isInitial: Boolean,
    allRequiredRefs: Set<String>,
): Boolean =
    when {
        entry.id in config.excludeEntryIds || entry.id in config.quarantinedEntryIds -> false
        entry.id in PROTECTED_SYSTEM_COLLECTION_IDS ->
            entry.id in config.forcedEntryIds || isAnyPartDirty(entry, snap)
        else ->
            isInitial ||
                entry.id in config.forcedEntryIds ||
                isAnyPartDirty(entry, snap) ||
                entry.id in allRequiredRefs
    }

private fun isAnyPartDirty(entry: EntryEntity, snap: OutgoingGraphSnapshot): Boolean =
    entry.isLocalDirty ||
        snap.statesById[entry.id]?.isLocalDirty == true ||
        snap.feedSourcesById[entry.id]?.isLocalDirty == true

private fun splitEntriesByByteBudget(
    cappedEntries: List<EntryEntity>,
    contentsById: Map<String, EntryContentEntity>,
    unsyncedFeedIds: Set<String>,
    maxBytes: Int,
    maxEntries: Int = MAX_PEER_SYNC_ENTRIES,
): Pair<List<EntryEntity>, Set<String>> {
    val sent = ArrayList<EntryEntity>(cappedEntries.size)
    val overflow = LinkedHashSet<String>()
    var usedBytes = 0
    val safeMaxEntries = maxEntries.coerceAtLeast(1)
    for (entry in cappedEntries) {
        val estBytes = estimateSyncEntryBytes(entry, contentsById, unsyncedFeedIds)
        val fits = sent.isEmpty() || sent.size < safeMaxEntries && usedBytes + estBytes <= maxBytes
        if (fits) {
            sent.add(entry)
            usedBytes += estBytes
        } else {
            overflow.add(entry.id)
        }
    }
    return sent to overflow
}

internal fun estimateSyncEntryBytes(
    entry: EntryEntity,
    contentHtml: String? = null,
    audioUrl: String? = null,
    videoUrl: String? = null,
): Int {
    val chars =
        entry.title.length +
            (entry.url?.length ?: 0) +
            entry.creatorsJson.length +
            (entry.summary?.length ?: 0) +
            entry.metadataJson.length +
            (contentHtml?.length ?: 0) +
            (entry.thumbnailUrl?.length ?: 0) +
            (audioUrl?.length ?: 0) +
            (videoUrl?.length ?: 0)
    return ENTRY_JSON_BASE_BYTES + chars * UTF8_JSON_ESCAPE_FACTOR
}

private fun estimateSyncEntryBytes(
    entry: EntryEntity,
    contentsById: Map<String, EntryContentEntity>,
    unsyncedFeedIds: Set<String>,
): Int {
    val content = if (entry.id in unsyncedFeedIds) null else contentsById[entry.id]
    return estimateSyncEntryBytes(entry, content?.contentHtml, content?.audioUrl, content?.videoUrl)
}

private fun toSyncEntryRecordDto(
    entry: EntryEntity,
    snap: OutgoingGraphSnapshot,
    contentsById: Map<String, EntryContentEntity>,
    identsByEntryId: Map<String, List<EntryIdentifierDto>>,
    unsyncedFeedIds: Set<String>,
    maxInlineHtmlBytes: Int,
): SyncEntryRecordDto {
    val isUnsyncedFeed = entry.id in unsyncedFeedIds
    val belongsToUnsyncedFeed = entry.id in snap.entryIdsInUnsyncedFeeds
    val state = snap.statesById[entry.id]
    val hasUnsyncableUrl = !entry.url.isNullOrBlank() && !isSyncableItemUrl(entry.url)
    val isUnsyncableBlankInbox =
        entry.url.isNullOrBlank() && state != null && state.inboxState != "none"
    val stripInboxPayload =
        isUnsyncedFeed || belongsToUnsyncedFeed || hasUnsyncableUrl || isUnsyncableBlankInbox

    val rawContent = if (stripInboxPayload) null else contentsById[entry.id]
    val rawState = if (stripInboxPayload) null else state
    val rawSpec = if (isUnsyncedFeed) null else snap.specsById[entry.id]
    val rawFeedSource = if (isUnsyncedFeed) null else snap.feedSourcesById[entry.id]
    val safeUrl = resolveSafeOutgoingEntryUrl(entry.url, stripInboxPayload)
    val safeThumb =
        if (stripInboxPayload) null else entry.thumbnailUrl?.trim()?.takeIf(::isSyncablePublicUrl)
    val safeIdents =
        filterSyncableIdentifiers(identsByEntryId[entry.id].orEmpty(), stripInboxPayload)

    return SyncEntryRecordDto(
        id = entry.id,
        kind = entry.kind,
        title = entry.title,
        creators = decodeCreatorsJson(entry.creatorsJson),
        url = safeUrl,
        publishedAt = entry.publishedAt,
        releaseYear = entry.releaseYear,
        summary = entry.summary,
        thumbnailUrl = safeThumb,
        metadata = decodeEntryMetadataObject(entry.metadataJson),
        identifiers = safeIdents,
        mergedIntoId = entry.mergedIntoId,
        createdAt = entry.createdAt,
        updatedAt = entry.updatedAt,
        hlc = entry.hlc,
        content = rawContent?.let { toSyncEntryContentDto(it, maxInlineHtmlBytes) },
        state = rawState?.let(::toSyncEntryStateDto),
        collectionSpec = rawSpec?.let(::toSyncCollectionSpecDto),
        feedSource = rawFeedSource?.let(::toSyncFeedSourceDto),
    )
}

private fun resolveSafeOutgoingEntryUrl(rawUrl: String?, stripInboxPayload: Boolean): String? =
    if (stripInboxPayload) {
        rawUrl?.takeIf { isSyncablePublicUrl(it) }
    } else {
        rawUrl?.takeIf { isSyncableItemUrl(it) }
    }

private fun filterSyncableIdentifiers(
    idents: List<EntryIdentifierDto>,
    stripInboxPayload: Boolean,
): List<EntryIdentifierDto> = idents.filter { ident ->
    when (ident.scheme.lowercase(Locale.ROOT)) {
        "feed_url" -> isSyncablePublicUrl(ident.value)
        "url" ->
            if (stripInboxPayload) {
                isSyncablePublicUrl(ident.value)
            } else {
                isSyncableItemUrl(ident.value)
            }
        else -> true
    }
}

private fun decodeEntryMetadataObject(metadataJson: String): JsonObject? =
    metadataJson
        .takeIf { it.isNotBlank() && it != "{}" }
        ?.let { raw ->
            runCatching { coreJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        }
        ?.takeIf { it.isNotEmpty() }

private fun toSyncEntryContentDto(
    content: EntryContentEntity,
    maxInlineHtmlBytes: Int,
): SyncEntryContentDto =
    SyncEntryContentDto(
        contentType = content.contentType,
        contentHtml = content.contentHtml?.let { truncateUtf8Bytes(it, maxInlineHtmlBytes) },
        audioUrl = content.audioUrl?.trim()?.takeIf(::isSyncablePublicUrl),
        videoUrl = content.videoUrl?.trim()?.takeIf(::isSyncablePublicUrl),
        duration = parseDurationToSecondsLong(content.duration),
    )

private fun toSyncEntryStateDto(state: EntryStateEntity): SyncEntryStateDto =
    SyncEntryStateDto(
        inboxState = state.inboxState,
        readAt = state.readAt?.takeIf { it.isNotBlank() },
        progress = state.progress,
        interactionUpdatedAt = state.interactionUpdatedAt?.takeIf { it.isNotBlank() },
        hlc = state.hlc,
    )

private fun toSyncCollectionSpecDto(spec: CollectionSpecEntity): SyncCollectionSpecDto =
    SyncCollectionSpecDto(
        slug = spec.slug,
        role = spec.role,
        ruleJson = spec.ruleJson,
        color = spec.color,
    )

private fun toSyncFeedSourceDto(source: FeedSourceEntity): SyncFeedSourceDto {
    val telemetry =
        normalizeOutgoingPollTelemetry(
            lastPolledAt = source.lastPolledAt,
            lastPolledBy = source.lastPolledBy,
            lastError = source.lastError,
            lastErrorBy = source.lastErrorBy,
            consecutiveFailures = source.consecutiveFailures,
        )
    return SyncFeedSourceDto(
        feedUrl = source.feedUrl,
        sourceType = source.sourceType,
        feedTitle =
            source.feedTitle?.trim()?.takeIf {
                it.isNotEmpty() && !isUrlPlaceholderFeedTitle(it, source.feedUrl)
            },
        language = source.language,
        pollInterval = source.pollInterval,
        isActive = source.isActive,
        lastPolledAt = telemetry.lastPolledAt,
        lastPolledBy = telemetry.lastPolledBy,
        lastError = telemetry.lastError,
        lastErrorBy = telemetry.lastErrorBy,
        consecutiveFailures = telemetry.consecutiveFailures,
        hlc = source.hlc,
        includeShorts = source.includeShorts,
        fetchFullContent = source.fetchFullContent,
        autoDownloadEpisodes = source.autoDownloadEpisodes,
        customPlaybackSpeed = sanitizePodcastPlaybackSpeed(source.customPlaybackSpeed),
        skipIntroSecs = sanitizePodcastSkipSeconds(source.skipIntroSecs),
        skipEndingSecs = sanitizePodcastSkipSeconds(source.skipEndingSecs),
        skipSilence = source.skipSilence,
        newEpisodesAction = NewEpisodesAction.fromWireValue(source.newEpisodesAction).wireValue,
        includeFilter = sanitizePodcastFilter(source.includeFilter),
        excludeFilter = sanitizePodcastFilter(source.excludeFilter),
        minDurationSecs = sanitizePodcastMinDuration(source.minDurationSecs),
        siteUrl = source.siteUrl?.trim()?.takeIf(::isSyncablePublicUrl),
        showInInbox = source.showInInbox,
    )
}

private fun prepareOutgoingBoards(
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

private data class PartitionedBoards(
    val eligibleBoards: List<BoardEntity>,
    val skippedBoardVersions: Map<String, SentBoardVersion>,
    val skippedSnapshotHlcs: Map<String, String>,
)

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

private fun assembleTrackedBatch(
    config: PeerSyncRequestConfig,
    snap: OutgoingGraphSnapshot,
    slices: PreparedOutgoingSlices,
    part: PartitionedOutgoingEntries,
    allCountOverflowIds: Set<String>,
    filtered: FilteredOutgoingSlices,
    boardSlice: PreparedOutgoingBoards,
): TrackedOutgoingSyncBatch {
    val wireComparisons = toWireComparisonDtos(filtered.comparisons)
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
        sentMembershipHlcByKey =
            filtered.memberships
                .filter { it.isLocalDirty }
                .associate { Pair(it.collectionId, it.entryId) to it.hlc },
        sentGeneratorHlcById =
            filtered.generators.filter { it.isLocalDirty }.associate { it.collectionId to it.hlc },
        sentLogHlcById = filtered.logs.filter { it.isLocalDirty }.associate { it.id to it.hlc },
        sentComparisonHlcById =
            filtered.comparisons
                .filter { it.isLocalDirty && it.id in sentComparisonIds }
                .associate { it.id to it.hlc },
        sentTombstoneHlcByKey =
            slices.sentTombstones
                .filter { it.isLocalDirty }
                .associate { Pair(it.entityType, it.naturalKey) to it.hlc },
        sentBoardVersionById = boardSlice.sentBoardVersionById,
        sentBoardSnapshotHlcById = boardSlice.sentBoardSnapshotHlcById,
        sentBoardItemStateHlcByKey = boardSlice.sentBoardItemStateHlcByKey,
        byteOverflowEntryIds = part.byteOverflowIds,
        countOverflowEntryIds = allCountOverflowIds,
        quarantineDeferredEntryIds = part.quarantineDeferredIds,
        skippedLocalOnly =
            collectAllSkippedLocalOnlyRows(snap, slices, boardSlice, budgetEntryIds, wireStateIds),
        deferredOverflow = mergeDeferredOverflowRows(snap, slices, filtered, boardSlice),
        markDeferredRowsDirty = config.isInitialFullSync,
    )
}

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
        hasTruncatedDirtyPages = snap.hasTruncatedDirtyPages,
    )

private fun toWireCollectionEntryDtos(
    rows: List<CollectionEntryEntity>
): List<SyncCollectionEntryDto> = rows.map {
    SyncCollectionEntryDto(
        collectionId = it.collectionId,
        entryId = it.entryId,
        position = it.position,
        addedAt = it.addedAt,
        hlc = it.hlc,
    )
}

private fun toWireGeneratorDtos(
    rows: List<CollectionGeneratorEntity>
): List<SyncCollectionGeneratorDto> = rows.map {
    SyncCollectionGeneratorDto(
        collectionId = it.collectionId,
        enabled = it.enabled,
        currentEntryId = it.currentEntryId,
        drawnAt = it.drawnAt,
        updatedAt = it.updatedAt,
        hlc = it.hlc,
    )
}

private fun toWireConsumptionLogDtos(
    rows: List<ConsumptionLogEntity>
): List<SyncConsumptionLogDto> = rows.map {
    SyncConsumptionLogDto(
        id = it.id,
        entryId = it.entryId,
        ts = it.ts,
        status = it.status,
        notes = it.notes,
        createdAt = it.createdAt,
        hlc = it.hlc,
    )
}

private fun toWireComparisonDtos(rows: List<ComparisonEntity>): List<SyncComparisonDto> =
    rows.mapNotNull { comp ->
        decodeComparisonOrdering(comp.orderingJson)?.let { ordering ->
            SyncComparisonDto(
                id = comp.id,
                ts = comp.ts,
                scopeCollectionId = comp.scopeCollectionId,
                ordering = ordering,
                createdAt = comp.createdAt,
                hlc = comp.hlc,
            )
        }
    }

private fun toWireTombstoneDtos(rows: List<TombstoneEntity>): List<SyncTombstoneDto> = rows.map {
    SyncTombstoneDto(
        entityType = it.entityType,
        naturalKey = it.naturalKey,
        deletedAt = it.deletedAt,
        hlc = it.hlc,
    )
}
