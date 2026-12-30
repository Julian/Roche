package com.grayvines.roche.data.sync

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.TOMBSTONE_ENTITY_FEED
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.WANT_SLUG_PREFIX
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_TITLE
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.deterministicTagId
import com.grayvines.roche.core.isLegacyWantCollectionId
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.core.maxHlc
import com.grayvines.roche.core.normalizeTagName
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.systemCollectionUuid
import com.grayvines.roche.data.catalog.CatalogSyncPort
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.LocalSyncFlagEntity
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.ensureStarredSpecExists
import com.grayvines.roche.data.local.ensureUpNextSpecExists
import com.grayvines.roche.data.local.ensureWantToReadSpecExists
import com.grayvines.roche.data.local.hasOmittedUrlIdentityIdentifiers
import com.grayvines.roche.data.local.isDynamic
import com.grayvines.roche.data.local.reclassifyFeedItemsForType
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncCollectionEntryDto
import com.grayvines.roche.data.remote.SyncCollectionSpecDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.EntryKind
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import uniffi.roche_core_ffi.crdtTombstoneBeatsRecord

private data class ReconcileWriteTxArgs(
    val response: PeerSyncResponseDto,
    val preprocessed: PreprocessedPeerSyncResponse,
    val serverNode: String,
    val localPeerId: String,
    val nowIso: String,
    val nowMs: Long,
    val sentBatch: TrackedOutgoingSyncBatch,
    val catalogStore: CatalogSyncPort?,
    val onEntityStage: (SyncEntityKind) -> Unit,
    val sessionCache: PeerSyncInSessionCache?,
    val persistCursorInTx: String?,
    val onWriteTxEntered: (() -> Unit)?,
    val onCursorCommittedInTx: (() -> Unit)?,
    val pullAppliedChanges: SyncPullAppliedChanges? = null,
)

private data class MergedIncomingEntriesResult(
    val redirects: MergeRedirectIndex,
    val suppressedEntryIds: Set<String>,
    val idRemap: Map<String, String> = emptyMap(),
    val deferredFeedTypeReclassifications: List<Pair<String, String>> = emptyList(),
)

internal data class IncomingEntriesMergeCtx(
    val txCtx: SyncTransactionContext,
    val itemDetIdToNatKey: MutableMap<String, String>,
    val existingFeedIds: Set<String>,
    val movedFeedsById: MutableMap<String, String>,
    val deferredFeedUrlIds: MutableSet<String>,
    val syncedFeedIds: MutableSet<String>,
    val deferredFeedTypeReclassifications: MutableList<Pair<String, String>>,
    val parentFeedsByEntryId: Map<String, Set<String>>,
    val incomingWtrEntryIds: Set<String>,
    val incomingCatalogReferencedIds: Set<String>,
    val idRemap: MutableMap<String, String>,
    val suppressedEntryIds: MutableSet<String>,
)

internal suspend fun reconcilePeerSyncResponse(
    dao: RocheDao,
    response: PeerSyncResponseDto,
    writeLock: DbWriteLock,
    localPeerId: String = DEFAULT_LOCAL_HLC_NODE,
    sentBatch: TrackedOutgoingSyncBatch = TrackedOutgoingSyncBatch(PeerSyncRequestDto(peerId = "")),
    catalogStore: CatalogSyncPort? = null,
    onEntityStage: (SyncEntityKind) -> Unit = {},
    sessionCache: PeerSyncInSessionCache? = null,
    persistCursorInTx: String? = null,
    onWriteTxEntered: (() -> Unit)? = null,
    onCursorCommittedInTx: (() -> Unit)? = null,
    pullAppliedChanges: SyncPullAppliedChanges? = null,
): Map<String, String> {
    require(catalogStore == null || catalogStore.writeLock === writeLock) {
        "CatalogStore must share writeLock"
    }
    catalogStore?.ensureSystemSeeded()
    val serverNode = response.serverPeerId.ifBlank { SERVER_PEER_ID }
    val effectiveLocalPeerId = localPeerId.ifBlank { DEFAULT_LOCAL_HLC_NODE }
    val nowIso = response.syncTimestamp.ifBlank { nowUtcIso() }
    val syncNowMs = System.currentTimeMillis()
    val preprocessed = preprocessPeerSyncResponse(response, serverNode, nowIso, syncNowMs)
    currentCoroutineContext().ensureActive()
    val args =
        ReconcileWriteTxArgs(
            response = response,
            preprocessed = preprocessed,
            serverNode = serverNode,
            localPeerId = effectiveLocalPeerId,
            nowIso = nowIso,
            nowMs = syncNowMs,
            sentBatch = sentBatch,
            catalogStore = catalogStore,
            onEntityStage = onEntityStage,
            sessionCache = sessionCache,
            persistCursorInTx = persistCursorInTx,
            onWriteTxEntered = onWriteTxEntered,
            onCursorCommittedInTx = onCursorCommittedInTx,
            pullAppliedChanges = pullAppliedChanges,
        )
    return writeLock.withBackgroundLock {
        withContext(NonCancellable) {
            val idRemap = dao.executeInTransaction { executeReconcileInWriteTx(dao, args) }
            args.onCursorCommittedInTx?.invoke()
            idRemap
        }
    }
}

private suspend fun executeReconcileInWriteTx(
    dao: RocheDao,
    args: ReconcileWriteTxArgs,
): Map<String, String> {
    dao.ensureStarredSpecExists()
    dao.ensureUpNextSpecExists()
    dao.ensureWantToReadSpecExists(markDirty = false)
    PersistedHlcClock.witnessInTx(
        dao = dao,
        nodeId = args.localPeerId,
        remoteHlcValues = args.preprocessed.remoteHlcs,
        nowMs = args.nowMs,
    )
    args.onWriteTxEntered?.invoke()
    acknowledgeSentDirtyRows(dao, args.sentBatch)
    val txCtx =
        SyncTransactionContext(
            dao = dao,
            serverNode = args.serverNode,
            localPeerId = args.localPeerId,
            nowIso = args.nowIso,
            nowMs = args.nowMs,
            sessionCache = args.sessionCache,
            precomputedUrlMatchKeys = args.preprocessed.urlMatchKeysByRawUrl,
            precomputedCanonSyncUrls = args.preprocessed.canonSyncUrlsByRawUrl,
            bufferTombstoneDeletes = true,
            pullAppliedChanges = args.pullAppliedChanges,
        )
    val idRemap =
        reconcilePeerSyncInTx(
            txCtx = txCtx,
            response = args.response,
            preprocessed = args.preprocessed,
            catalogStore = args.catalogStore,
            onEntityStage = args.onEntityStage,
        )
    if (args.persistCursorInTx != null) {
        dao.upsertLocalSyncFlag(
            LocalSyncFlagEntity(FLAG_LAST_PEER_SYNC_CURSOR, args.persistCursorInTx)
        )
    }
    return idRemap
}

private suspend fun reconcilePeerSyncInTx(
    txCtx: SyncTransactionContext,
    response: PeerSyncResponseDto,
    preprocessed: PreprocessedPeerSyncResponse,
    catalogStore: CatalogSyncPort?,
    onEntityStage: (SyncEntityKind) -> Unit,
): Map<String, String> {
    if (response.tombstones.isNotEmpty()) {
        onEntityStage(SyncEntityKind.DELETIONS)
    }
    val deferred = applyEntryTombstonesInTx(txCtx, preprocessed)
    txCtx.flushPendingTombstones()
    val mergedEntries = mergeIncomingEntriesInTx(txCtx, response, preprocessed, onEntityStage)
    val remainingEntryDeletes =
        applyGraphTombstonesInTx(
            txCtx = txCtx,
            graphTombstones = preprocessed.graphTombstones,
            redirects = mergedEntries.redirects,
            deferred = deferred,
        )
    txCtx.flushPendingTombstones()
    mergeIncomingCollectionEntriesInTx(
        txCtx = txCtx,
        response = response,
        redirects = mergedEntries.redirects,
        suppressedEntryIds = mergedEntries.suppressedEntryIds,
        onEntityStage = onEntityStage,
    )
    applyDeferredFeedTypeReclassificationsInTx(txCtx, mergedEntries)
    mergeIncomingSimulcastLinksInTx(
        txCtx = txCtx,
        feedLinks = response.feedLinks,
        entryLinks = response.entryLinks,
        redirects = mergedEntries.redirects,
    )
    mergeIncomingRebroadcastsInTx(
        txCtx = txCtx,
        rebroadcastLinks = response.rebroadcastLinks,
        rebroadcastCues = response.rebroadcastCues,
        redirects = mergedEntries.redirects,
    )
    mergeIncomingPostLinkGraphEdgesInTx(
        txCtx = txCtx,
        catalogStore = catalogStore,
        response = response,
        redirects = mergedEntries.redirects,
        onEntityStage = onEntityStage,
    )
    finalizeDeferredEntryDeletes(txCtx, remainingEntryDeletes)
    txCtx.flushPendingTombstones()
    if (response.boards.isNotEmpty() || response.boardItemStates.isNotEmpty()) {
        onEntityStage(SyncEntityKind.BOARDS)
    }
    mergeIncomingBoardsInTx(
        txCtx = txCtx,
        response = response,
        validatedBoards = preprocessed.validatedBoards,
    )
    txCtx.flushPendingTombstones()
    return mergedEntries.idRemap
}

private suspend fun acknowledgeSentDirtyRows(
    dao: RocheDao,
    sentBatch: TrackedOutgoingSyncBatch,
) {
    acknowledgeSentAndDeferredRows(dao, sentBatch)
}

private suspend fun mergeIncomingEntriesInTx(
    txCtx: SyncTransactionContext,
    response: PeerSyncResponseDto,
    preprocessed: PreprocessedPeerSyncResponse,
    onEntityStage: (SyncEntityKind) -> Unit,
): MergedIncomingEntriesResult {
    val dao = txCtx.dao
    if (response.entries.isEmpty()) {
        val needsRedirects =
            listOf(
                    response.collectionEntries,
                    response.consumptionLog,
                    response.comparisons,
                    response.collectionGenerators,
                    response.tombstones,
                    response.feedLinks,
                    response.entryLinks,
                    response.rebroadcastLinks,
                    response.rebroadcastCues,
                )
                .any { it.isNotEmpty() }
        val mergeRedirects =
            if (needsRedirects) MergeRedirectIndex.load(dao) else MergeRedirectIndex.EMPTY
        return MergedIncomingEntriesResult(
            redirects = mergeRedirects,
            suppressedEntryIds = emptySet(),
        )
    }
    val ctx = buildIncomingEntriesMergeCtx(txCtx, response, preprocessed)
    val explicitMerges = ArrayList<Pair<String, String>>()
    mergeOrderedIncomingEntries(dao, preprocessed, ctx, explicitMerges, onEntityStage)

    val mergeRedirects = MergeRedirectIndex.load(dao)
    val combinedRedirects = MergeRedirectIndex(ctx.idRemap).mergedWith(mergeRedirects)
    val arrivedIds = HashSet<String>(response.entries.size + ctx.idRemap.size)
    for (rec in response.entries) {
        val rawId = rec.id.trim()
        if (rawId.isNotEmpty()) {
            arrivedIds.add(rawId)
        }
    }
    arrivedIds.addAll(ctx.idRemap.values)
    foldIncomingAndDeferredMerges(
        txCtx = txCtx,
        explicitMerges = explicitMerges,
        mergeRedirects = mergeRedirects,
        combinedRedirects = combinedRedirects,
        arrivedIds = arrivedIds,
    )
    return MergedIncomingEntriesResult(
        redirects = combinedRedirects,
        suppressedEntryIds = ctx.suppressedEntryIds,
        idRemap = ctx.idRemap,
        deferredFeedTypeReclassifications = ctx.deferredFeedTypeReclassifications,
    )
}

private suspend fun applyDeferredFeedTypeReclassificationsInTx(
    txCtx: SyncTransactionContext,
    mergedEntries: MergedIncomingEntriesResult,
) {
    if (mergedEntries.deferredFeedTypeReclassifications.isEmpty()) return
    val dao = txCtx.dao
    val seen = LinkedHashMap<String, String>()
    for ((rawFeedId, targetType) in mergedEntries.deferredFeedTypeReclassifications) {
        seen[mergedEntries.redirects.resolve(rawFeedId)] = targetType
    }
    for ((feedId, targetType) in seen) {
        val liveSource = dao.getFeedSourceById(feedId)
        if (liveSource != null && liveSource.sourceType.equals(targetType, ignoreCase = true)) {
            dao.reclassifyFeedItemsForType(
                feedId = feedId,
                targetFeedType = targetType,
                markDirty = false,
                nowIso = txCtx.nowIso,
                nodeId = txCtx.localPeerId,
                bumpHlc = false,
            )
        }
    }
}

private suspend fun mergeOrderedIncomingEntries(
    dao: RocheDao,
    preprocessed: PreprocessedPeerSyncResponse,
    ctx: IncomingEntriesMergeCtx,
    explicitMerges: MutableList<Pair<String, String>>,
    onEntityStage: (SyncEntityKind) -> Unit,
) {
    if (preprocessed.hasAnyFeed) {
        onEntityStage(SyncEntityKind.FEEDS)
    }
    val (existingFeeds, newFeeds) =
        preprocessed.feedEntries.partition { it.id.trim() in ctx.existingFeedIds }
    mergeExistingFeedsWithRetries(dao, existingFeeds, ctx)
    for (rec in newFeeds) {
        mergeIncomingFeedEntry(dao, rec, ctx)
    }
    for (chunk in ctx.syncedFeedIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        dao.clearFallbackFeedTitleForFeeds(chunk)
    }
    enforceMovedFeedItemTombstones(dao, ctx)
    if (preprocessed.hasAnyCollection) {
        onEntityStage(SyncEntityKind.COLLECTIONS)
    }
    for (rec in preprocessed.specEntries) {
        mergeIncomingSpecEntry(dao, rec, ctx)
    }
    if (preprocessed.hasAnyItem) {
        onEntityStage(SyncEntityKind.ITEMS)
    }
    mergeWorkEntriesBatchInTx(dao, preprocessed.workEntries, ctx)
    for (rec in preprocessed.pendingMerges) {
        mergePendingRedirectEntry(dao, rec, ctx)?.let(explicitMerges::add)
    }
}

private suspend fun mergeExistingFeedsWithRetries(
    dao: RocheDao,
    existingFeeds: List<SyncEntryRecordDto>,
    ctx: IncomingEntriesMergeCtx,
) {
    var pending = existingFeeds
    while (pending.isNotEmpty()) {
        ctx.deferredFeedUrlIds.clear()
        for (rec in pending) {
            mergeIncomingFeedEntry(dao, rec, ctx)
        }
        val nextPending = pending.filter { it.id.trim() in ctx.deferredFeedUrlIds }
        if (nextPending.isEmpty() || nextPending.size >= pending.size) break
        pending = nextPending
    }
}

private suspend fun enforceMovedFeedItemTombstones(dao: RocheDao, ctx: IncomingEntriesMergeCtx) {
    for ((feedId, newCanonUrl) in ctx.movedFeedsById) {
        if (newCanonUrl.isEmpty()) continue
        for (member in dao.getCollectionMemberships(feedId)) {
            enforceMovedMemberTombstone(dao, member.entryId, newCanonUrl, ctx)
        }
    }
}

private suspend fun enforceMovedMemberTombstone(
    dao: RocheDao,
    entryId: String,
    newCanonFeedUrl: String,
    ctx: IncomingEntriesMergeCtx,
) {
    val entry = dao.getEntryById(entryId)?.takeIf { it.mergedIntoId.isNullOrBlank() } ?: return
    if (entry.urlMatchKey == null && dao.hasOmittedUrlIdentityIdentifiers(entryId)) return
    val state = dao.getEntryStateById(entryId) ?: return
    val isLiveInbox =
        state.inboxState == INBOX_STATE_UNREAD || state.inboxState == INBOX_STATE_DISMISSED
    val canonItem =
        if (isLiveInbox) ctx.txCtx.canonicalizeSyncUrlCached(entry.url.orEmpty()) else ""
    val tomb =
        if (canonItem.isNotEmpty()) {
            ctx.txCtx
                .tombstonesFor(TOMBSTONE_ENTITY_ITEM)[itemNaturalKey(newCanonFeedUrl, canonItem)]
        } else {
            null
        }
    if (tomb != null) {
        val liveHlc = maxHlc(state.hlc, entry.hlc)
        if (crdtTombstoneBeatsRecord(tomb.hlc, liveHlc)) {
            deleteSyncedItemPreservingHistoryBulk(
                txCtx = ctx.txCtx,
                entry = entry,
                prevState = state,
                initialMemberships = null,
                detachWantQueues = true,
                syncHlc = tomb.hlc,
                deletedAtIso = tomb.deletedAt,
            )
            ctx.txCtx.invalidateKnownEntry(entryId)
        } else {
            ctx.txCtx.deleteTombstone(TOMBSTONE_ENTITY_ITEM, tomb.naturalKey)
        }
    }
}

private suspend fun buildIncomingEntriesMergeCtx(
    txCtx: SyncTransactionContext,
    response: PeerSyncResponseDto,
    preprocessed: PreprocessedPeerSyncResponse,
): IncomingEntriesMergeCtx {
    val existingFeedCanonById = txCtx.feedCanonUrlById()
    val existingFeedIds = HashSet(existingFeedCanonById.keys)
    val feedUrlsByColId = buildFeedUrlLookup(txCtx, existingFeedCanonById, preprocessed.feedEntries)
    val parentFeedsByEntryId =
        buildParentFeedUrlsByEntry(
            dao = txCtx.dao,
            incomingEntries = response.entries,
            incomingMemberships = response.collectionEntries,
            feedUrlsByColId = feedUrlsByColId,
        )
    val wantColIds = resolveWantCollectionIds(txCtx, response.entries)
    val incomingWtrEntryIds =
        response.collectionEntries
            .filter { ce ->
                val cid = ce.collectionId.trim()
                cid in wantColIds || isLegacyWantCollectionId(cid)
            }
            .mapTo(HashSet()) { it.entryId.trim() }
    val itemDetIdMap = HashMap(txCtx.itemTombstoneIndex().detIdToNaturalKey)
    return IncomingEntriesMergeCtx(
        txCtx = txCtx,
        itemDetIdToNatKey = itemDetIdMap,
        existingFeedIds = existingFeedIds,
        movedFeedsById = LinkedHashMap(),
        deferredFeedUrlIds = HashSet(),
        syncedFeedIds = LinkedHashSet(),
        deferredFeedTypeReclassifications = ArrayList(),
        parentFeedsByEntryId = parentFeedsByEntryId,
        incomingWtrEntryIds = incomingWtrEntryIds,
        incomingCatalogReferencedIds = preprocessed.incomingCatalogReferencedIds,
        idRemap = HashMap(),
        suppressedEntryIds = HashSet(),
    )
}

private suspend fun resolveWantCollectionIds(
    txCtx: SyncTransactionContext,
    incomingEntries: List<SyncEntryRecordDto>,
): Set<String> = buildSet {
    add(WANT_TO_READ_COLLECTION_ID)
    for (spec in txCtx.specsById().values) {
        if (CollectionRole.fromWireValue(spec.role) == CollectionRole.WANT) {
            add(spec.collectionId)
        }
    }
    for (rec in incomingEntries) {
        val spec = rec.collectionSpec ?: continue
        val cleanId = rec.id.trim()
        val cleanSlug = spec.slug?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val role = CollectionRole.fromWireValue(spec.role)
        if (cleanId.isNotEmpty() && isIncomingWantSpec(cleanId, cleanSlug, role)) {
            add(cleanId)
        }
    }
}

private fun buildFeedUrlLookup(
    txCtx: SyncTransactionContext,
    existingFeedCanonById: Map<String, String>,
    incomingFeedEntries: List<SyncEntryRecordDto>,
): Map<String, String> =
    buildMap(existingFeedCanonById.size + incomingFeedEntries.size) {
        putAll(existingFeedCanonById)
        for (rec in incomingFeedEntries) {
            val fs = rec.feedSource ?: continue
            val cleanId = rec.id.trim()
            val canonUrl = txCtx.canonicalizeSyncUrlCached(fs.feedUrl)
            if (cleanId.isNotEmpty() && canonUrl.isNotEmpty()) {
                put(cleanId, canonUrl)
            }
        }
    }

private suspend fun buildParentFeedUrlsByEntry(
    dao: RocheDao,
    incomingEntries: List<SyncEntryRecordDto>,
    incomingMemberships: List<SyncCollectionEntryDto>,
    feedUrlsByColId: Map<String, String>,
): Map<String, Set<String>> {
    if (feedUrlsByColId.isEmpty()) return emptyMap()
    val result = HashMap<String, MutableSet<String>>()
    val candidateEntryIds =
        incomingEntries
            .asSequence()
            .filter { rec ->
                val isPlain = rec.feedSource == null && rec.collectionSpec == null
                isPlain && (rec.state != null || rec.content != null)
            }
            .map { it.id.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
    for (chunk in candidateEntryIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (mem in dao.getMembershipsByEntryIds(chunk)) {
            val feedUrl = feedUrlsByColId[mem.collectionId] ?: continue
            result.getOrPut(mem.entryId) { HashSet() }.add(feedUrl)
        }
    }
    for (ce in incomingMemberships) {
        val feedUrl = feedUrlsByColId[ce.collectionId.trim()] ?: continue
        val entryId = ce.entryId.trim()
        if (entryId.isNotEmpty()) {
            result.getOrPut(entryId) { HashSet() }.add(feedUrl)
        }
    }
    return result
}

private suspend fun mergeIncomingFeedEntry(
    dao: RocheDao,
    rec: SyncEntryRecordDto,
    ctx: IncomingEntriesMergeCtx,
) {
    val fsDto = rec.feedSource ?: return
    val trimmedUrl = fsDto.feedUrl.trim()
    if (trimmedUrl.isEmpty()) return
    val entryHlc = ctx.txCtx.resolveHlc(rec.hlc, rec.updatedAt ?: rec.createdAt)
    val rawId = rec.id.trim()
    if (isSuppressedByTombstone(rec, entryHlc, ctx.txCtx)) {
        rawId.takeIf { it.isNotEmpty() }?.let(ctx.suppressedEntryIds::add)
    } else {
        val targetId = resolveAcceptableFeedTargetId(rawId, trimmedUrl, ctx.txCtx)
        if (targetId != null) {
            upsertAcceptedFeedEntry(dao, rec, fsDto, rawId, targetId, entryHlc, ctx)
        }
    }
}

private suspend fun upsertAcceptedFeedEntry(
    dao: RocheDao,
    rec: SyncEntryRecordDto,
    fsDto: SyncFeedSourceDto,
    rawId: String,
    targetId: String,
    entryHlc: String,
    ctx: IncomingEntriesMergeCtx,
) {
    if (rawId.isNotEmpty() && rawId != targetId) {
        ctx.idRemap[rawId] = targetId
    }
    mergeIncomingFeedSourceInDao(dao, targetId, rec, fsDto, entryHlc, ctx)
}

private suspend fun resolveAcceptableFeedTargetId(
    rawId: String,
    trimmedFeedUrl: String,
    txCtx: SyncTransactionContext,
): String? {
    val feedByCanon = txCtx.feedIdByCanonUrl()
    val targetId = resolveFeedTargetId(txCtx, rawId, trimmedFeedUrl, feedByCanon)
    if (isProtectedSystemCollectionId(targetId)) return null
    val existingFeed = txCtx.feedSourcesById()[targetId]
    val existingSpec = txCtx.specsById()[targetId]
    val specConflicts = existingSpec != null && existingSpec.role != TOMBSTONE_ENTITY_FEED
    val urlBlocked =
        existingFeed == null && !canAcceptSyncedFeedUrl(targetId, null, trimmedFeedUrl, feedByCanon)
    return if (specConflicts || urlBlocked) null else targetId
}

private suspend fun resolveFeedTargetId(
    txCtx: SyncTransactionContext,
    rawId: String,
    trimmedFeedUrl: String,
    feedByCanon: Map<String, String>,
): String {
    val dao = txCtx.dao
    if (rawId.isNotEmpty() && dao.getEntryById(rawId) != null) {
        return txCtx.followMergedId(rawId) ?: rawId
    }
    val canonUrl = txCtx.canonicalizeSyncUrlCached(trimmedFeedUrl)
    return feedByCanon[canonUrl] ?: rawId.ifEmpty { allocateUnoccupiedFeedId(dao, canonUrl) }
}

private suspend fun allocateUnoccupiedFeedId(dao: RocheDao, canonUrl: String): String {
    val detId = deterministicFeedId(canonUrl)
    val occupied = dao.getFeedSourceById(detId) != null || dao.getEntryById(detId) != null
    return if (occupied) UUID.randomUUID().toString() else detId
}

private suspend fun mergeIncomingSpecEntry(
    dao: RocheDao,
    rec: SyncEntryRecordDto,
    ctx: IncomingEntriesMergeCtx,
) {
    val specDto = rec.collectionSpec ?: return
    val cleanTitle = rec.title.trim()
    val effectiveRole =
        if (cleanTitle.isEmpty()) null else resolveAcceptedCollectionRole(rec, specDto)
    if (effectiveRole == null) return
    val rawId = rec.id.trim()
    val entryHlc = ctx.txCtx.resolveHlc(rec.hlc, rec.updatedAt ?: rec.createdAt)
    val targetId =
        resolveCollectionSpecTargetId(ctx.txCtx, rawId, cleanTitle, specDto, effectiveRole)
    if (targetId != null) {
        val suppressed =
            isSpecEntrySuppressedByTombstone(
                rec,
                rawId,
                targetId,
                effectiveRole,
                entryHlc,
                ctx.txCtx,
            )
        if (suppressed) {
            rawId.takeIf { it.isNotEmpty() }?.let(ctx.suppressedEntryIds::add)
        } else {
            upsertAcceptedSpecEntry(
                dao,
                rec,
                specDto,
                effectiveRole,
                cleanTitle,
                rawId,
                targetId,
                entryHlc,
                ctx,
            )
        }
    }
}

private suspend fun upsertAcceptedSpecEntry(
    dao: RocheDao,
    rec: SyncEntryRecordDto,
    specDto: SyncCollectionSpecDto,
    effectiveRole: CollectionRole,
    cleanTitle: String,
    rawId: String,
    targetId: String,
    entryHlc: String,
    ctx: IncomingEntriesMergeCtx,
) {
    val existingEntry = dao.getEntryById(targetId)
    val badExistingTarget =
        existingEntry != null &&
            (EntryKind.fromWireValue(existingEntry.kind) != EntryKind.COLLECTION ||
                !existingEntry.mergedIntoId.isNullOrBlank())
    if (badExistingTarget) return
    recordIncomingSpecIdRemaps(rawId, targetId, specDto, ctx)
    if (isProtectedSystemCollectionId(targetId) && existingEntry != null) return
    val prevSpec = ctx.txCtx.specsById()[targetId]
    val effectiveCleanTitle =
        if (targetId == WANT_TO_READ_COLLECTION_ID) WANT_TO_READ_TITLE else cleanTitle
    val outcome =
        buildMergedEntryOutcome(
            rec = rec,
            targetId = targetId,
            resolvedKind = EntryKind.COLLECTION,
            cleanTitle = effectiveCleanTitle,
            entryHlc = entryHlc,
            existing = existingEntry,
            txCtx = ctx.txCtx,
        )
    upsertEntryDirect(dao, outcome.entity, existingEntry, ctx.txCtx)
    ctx.txCtx.onEntryUpserted(outcome.entity.id)
    mergeIncomingSpecInDao(
        txCtx = ctx.txCtx,
        targetId = targetId,
        specDto = specDto,
        effectiveRole = effectiveRole,
        resolvedKind = EntryKind.COLLECTION,
        existingEntry = existingEntry,
        entryIncomingWins = outcome.metadataIncomingWins,
        mergedEntryTitle = outcome.entity.title,
    )
    recordAcceptedSpecSideEffects(
        existingEntry = existingEntry,
        mergedEntity = outcome.entity,
        prevSpec = prevSpec,
        effectiveRole = effectiveRole,
        ctx = ctx,
    )
}

private fun recordIncomingSpecIdRemaps(
    rawId: String,
    targetId: String,
    specDto: SyncCollectionSpecDto,
    ctx: IncomingEntriesMergeCtx,
) {
    if (rawId.isNotEmpty() && rawId != targetId) {
        ctx.idRemap[rawId] = targetId
    }
    if (targetId != WANT_TO_READ_COLLECTION_ID) return
    val cleanSlug = specDto.slug?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
    if (cleanSlug != null && cleanSlug.startsWith(WANT_SLUG_PREFIX)) {
        val detId = systemCollectionUuid(cleanSlug)
        if (detId != WANT_TO_READ_COLLECTION_ID) {
            ctx.idRemap[detId] = WANT_TO_READ_COLLECTION_ID
        }
    }
}

private suspend fun recordAcceptedSpecSideEffects(
    existingEntry: EntryEntity?,
    mergedEntity: EntryEntity,
    prevSpec: CollectionSpecEntity?,
    effectiveRole: CollectionRole,
    ctx: IncomingEntriesMergeCtx,
) {
    val targetId = mergedEntity.id
    val mergedSpec = ctx.txCtx.specsById()[targetId]
    if (isUserVisibleCollectionChange(existingEntry, mergedEntity, prevSpec, mergedSpec)) {
        ctx.txCtx.pullAppliedChanges?.recordCollection(targetId)
    }
    val isLiveTagSpec =
        effectiveRole == CollectionRole.TAG &&
            mergedSpec != null &&
            !mergedSpec.isDynamic &&
            CollectionRole.fromWireValue(mergedSpec.role) == CollectionRole.TAG
    if (isLiveTagSpec) {
        ctx.txCtx.onTagUpserted(
            entryId = targetId,
            title = mergedEntity.title,
            slug = mergedSpec.slug,
        )
    }
}

private suspend fun resolveCollectionSpecTargetId(
    txCtx: SyncTransactionContext,
    rawId: String,
    cleanTitle: String,
    specDto: SyncCollectionSpecDto,
    effectiveRole: CollectionRole,
): String? {
    if (effectiveRole == CollectionRole.TAG) {
        return resolveTagTargetId(txCtx, rawId, cleanTitle)
    }
    val cleanSlug = specDto.slug?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
    if (isIncomingWantSpec(rawId, cleanSlug, effectiveRole)) {
        return WANT_TO_READ_COLLECTION_ID
    }
    val requestedId = rawId.ifEmpty {
        deriveManualCollectionId(cleanSlug, cleanTitle, effectiveRole)
    }
    val specsById = txCtx.specsById()
    val existingSpec = requestedId?.let { id ->
        specsById[id] ?: cleanSlug?.let { txCtx.findSpecBySlug(it) }
    }
    return when {
        requestedId == null -> null
        existingSpec == null -> requestedId
        existingSpec.isDynamic || existingSpec.role in PROTECTED_TOMBSTONE_ROLES -> null
        else -> existingSpec.collectionId
    }
}

private fun isIncomingWantSpec(
    rawId: String,
    cleanSlug: String?,
    effectiveRole: CollectionRole,
): Boolean =
    effectiveRole == CollectionRole.WANT ||
        cleanSlug?.startsWith(WANT_SLUG_PREFIX) == true ||
        rawId == WANT_TO_READ_COLLECTION_ID ||
        rawId.isNotEmpty() && isLegacyWantCollectionId(rawId)

private suspend fun resolveTagTargetId(
    txCtx: SyncTransactionContext,
    rawId: String,
    cleanTitle: String,
): String {
    val normTag = normalizeTagName(cleanTitle)
    val detId = deterministicTagId(normTag)
    val tagSlug = "$TAG_SLUG_PREFIX$normTag"
    return rawId.takeIf { it.isNotEmpty() && txCtx.isLiveTag(it) }
        ?: detId.takeIf { txCtx.isLiveTag(it) }
        ?: txCtx.findLiveTagIdBySlug(tagSlug)
        ?: txCtx.findLiveTagIdByTitle(normTag)
        ?: rawId.ifEmpty { detId }
}
