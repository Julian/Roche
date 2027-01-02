package com.grayvines.roche.data.sync

import com.grayvines.roche.core.PROTECTED_SYSTEM_COLLECTION_IDS
import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.core.isLocalDocumentUrl
import com.grayvines.roche.data.catalog.isGeneratorEligible
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryLinkEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedLinkEntity
import com.grayvines.roche.data.local.RebroadcastCueEntity
import com.grayvines.roche.data.local.RebroadcastLinkEntity
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.isDynamic
import com.grayvines.roche.model.CollectionRole
import uniffi.roche_core_ffi.FfiSyncProtocolLimits
import uniffi.roche_core_ffi.urlIsSyncableTombstone

private const val MAX_SYNC_TOMBSTONES = 8_000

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

internal fun prepareOutgoingSlices(
    snap: OutgoingGraphSnapshot,
    config: PeerSyncRequestConfig,
    limits: FfiSyncProtocolLimits,
    caches: OutgoingBatchCaches,
): PreparedOutgoingSlices {
    val isInitial = config.isInitialFullSync
    val unsyncedFeedIds = snap.unsyncedFeedIds
    val localOnlyDocumentIds = collectLocalOnlyDocumentIds(snap)
    val catalogRefIds = snap.catalogRefIds - localOnlyDocumentIds
    val unsyncedInboxOnlyIds =
        collectUnsyncedInboxOnlyIds(snap, catalogRefIds, caches) + localOnlyDocumentIds
    val excludedGraphRefIds = unsyncedInboxOnlyIds + unsyncedFeedIds

    val memSel = selectOutgoingMemberships(snap, excludedGraphRefIds, isInitial)
    val logSel = selectOutgoingLogs(snap.logs, excludedGraphRefIds, isInitial)
    val compSel =
        selectOutgoingComparisons(snap.comparisons, excludedGraphRefIds, isInitial, caches)
    val genSel =
        selectOutgoingGenerators(snap, excludedGraphRefIds, isInitial, limits.maxGenerators.toInt())
    val tombSel = selectOutgoingTombstones(snap.tombstones, isInitial)
    val feedLinkSel = selectOutgoingFeedLinks(snap.feedLinks, unsyncedFeedIds, isInitial)
    val entryLinkSel = selectOutgoingEntryLinks(snap.entryLinks, excludedGraphRefIds, isInitial)
    val rebLinkSel =
        selectOutgoingRebroadcastLinks(snap.rebroadcastLinks, excludedGraphRefIds, isInitial)
    val rebCueSel =
        selectOutgoingRebroadcastCues(snap.rebroadcastCues, excludedGraphRefIds, isInitial)

    val outgoingChildRefs =
        resolveOutgoingChildRefs(
            isInitial = isInitial,
            sentMemberships = memSel.sent,
            sentGenerators = genSel.sent,
            sentLogs = logSel.sent,
            sentComparisons = compSel.sent,
            sentFeedLinks = feedLinkSel.sent,
            sentEntryLinks = entryLinkSel.sent,
            sentRebroadcastLinks = rebLinkSel.sent,
            sentRebroadcastCues = rebCueSel.sent,
            caches = caches,
        )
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
        feedLinkSel,
        entryLinkSel,
        rebLinkSel,
        rebCueSel,
        entrySelection,
    )
}

@Suppress("LongParameterList")
private fun buildPreparedOutgoingSlices(
    unsyncedFeedIds: Set<String>,
    memSel: SliceSelection<CollectionEntryEntity, Pair<String, String>>,
    logSel: SliceSelection<ConsumptionLogEntity, String>,
    compSel: SliceSelection<ComparisonEntity, String>,
    genSel: SliceSelection<CollectionGeneratorEntity, String>,
    tombSel: SliceSelection<TombstoneEntity, Pair<String, String>>,
    feedLinkSel: SimulcastLinkSliceSelection<FeedLinkEntity>,
    entryLinkSel: SimulcastLinkSliceSelection<EntryLinkEntity>,
    rebLinkSel: RebroadcastLinkSliceSelection,
    rebCueSel: RebroadcastCueSliceSelection,
    entrySelection: EntrySelectionResult,
): PreparedOutgoingSlices =
    PreparedOutgoingSlices(
        unsyncedFeedIds = unsyncedFeedIds,
        sentMemberships = memSel.sent,
        sentLogs = logSel.sent,
        sentComparisons = compSel.sent,
        sentGenerators = genSel.sent,
        sentTombstones = tombSel.sent,
        sentFeedLinks = feedLinkSel.sent,
        sentEntryLinks = entryLinkSel.sent,
        sentRebroadcastLinks = rebLinkSel.sent,
        sentRebroadcastCues = rebCueSel.sent,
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
                feedLinkHlcByKey = feedLinkSel.skippedDirtyHlcByKey,
                entryLinkHlcByKey = entryLinkSel.skippedDirtyHlcByKey,
                rebroadcastLinkHlcByKey = rebLinkSel.skippedDirtyHlcByKey,
                rebroadcastCueHlcById = rebCueSel.skippedDirtyHlcById,
            ),
        deferredFromCaps =
            DeferredOverflowRows(
                membershipKeys = memSel.deferredKeys,
                generatorIds = genSel.deferredKeys,
                logIds = logSel.deferredKeys,
                comparisonIds = compSel.deferredKeys,
                tombstoneKeys = tombSel.deferredKeys,
                feedLinkKeys = feedLinkSel.deferredKeys,
                entryLinkKeys = entryLinkSel.deferredKeys,
                rebroadcastLinkKeys = rebLinkSel.deferredKeys,
                rebroadcastCueIds = rebCueSel.deferredIds,
            ),
    )

private fun collectLocalOnlyDocumentIds(snap: OutgoingGraphSnapshot): Set<String> =
    snap.entries.filter { isLocalDocumentUrl(it.url) }.mapTo(HashSet()) { it.id }

@Suppress("LongParameterList")
private fun resolveOutgoingChildRefs(
    isInitial: Boolean,
    sentMemberships: List<CollectionEntryEntity>,
    sentGenerators: List<CollectionGeneratorEntity>,
    sentLogs: List<ConsumptionLogEntity>,
    sentComparisons: List<ComparisonEntity>,
    sentFeedLinks: List<FeedLinkEntity>,
    sentEntryLinks: List<EntryLinkEntity>,
    sentRebroadcastLinks: List<RebroadcastLinkEntity>,
    sentRebroadcastCues: List<RebroadcastCueEntity>,
    caches: OutgoingBatchCaches,
): Set<String> {
    val refs =
        collectReferencedIdsFromSlices(
            sentMemberships,
            sentGenerators,
            sentLogs,
            sentComparisons,
            caches,
        ) +
            collectSimulcastLinkRefIds(sentFeedLinks, sentEntryLinks) +
            collectRebroadcastRefIds(sentRebroadcastLinks, sentRebroadcastCues)
    return if (isInitial) refs else refs - PROTECTED_SYSTEM_COLLECTION_IDS
}

internal fun hasBadSyncItemUrl(
    entry: EntryEntity,
    state: EntryStateEntity?,
    caches: OutgoingBatchCaches,
): Boolean {
    val isInbox = state != null && state.inboxState != "none"
    val isLocalDoc = isLocalDocumentUrl(entry.url)
    return (isInbox || isLocalDoc) && !caches.isEntryUrlSyncable(entry)
}

private fun collectUnsyncedInboxOnlyIds(
    snap: OutgoingGraphSnapshot,
    catalogRefIds: Set<String>,
    caches: OutgoingBatchCaches,
): Set<String> =
    snap.entries
        .filter { entry ->
            val isUnsynced =
                entry.id in snap.entryIdsInUnsyncedFeeds ||
                    hasBadSyncItemUrl(entry, snap.statesById[entry.id], caches)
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
    caches: OutgoingBatchCaches,
): SliceSelection<ComparisonEntity, String> {
    val eligible = ArrayList<ComparisonEntity>()
    val skippedDirty = LinkedHashMap<String, String>()
    for (comp in comparisons) {
        if (!isSyncableComparison(comp, excludedGraphRefIds, caches)) {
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

private fun isSyncableComparison(
    comp: ComparisonEntity,
    excludedIds: Set<String>,
    caches: OutgoingBatchCaches,
): Boolean {
    val scopeId = comp.scopeCollectionId?.trim().orEmpty()
    val ids = caches.decodeOrdering(comp)?.flatten()
    return (scopeId.isEmpty() || scopeId !in excludedIds) &&
        ids != null &&
        ids.none { it.trim() in excludedIds }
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

internal fun collectReferencedIdsFromSlices(
    memberships: List<CollectionEntryEntity>,
    generators: List<CollectionGeneratorEntity>,
    logs: List<ConsumptionLogEntity>,
    comparisons: List<ComparisonEntity>,
    caches: OutgoingBatchCaches,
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
        caches.decodeOrdering(comp)?.flatten()?.forEach { id ->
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

internal fun collectStrippedInboxPayloadIds(
    entries: List<EntryEntity>,
    snap: OutgoingGraphSnapshot,
    unsyncedFeedIds: Set<String>,
    caches: OutgoingBatchCaches,
): Set<String> {
    val stripped = HashSet<String>()
    for (entry in entries) {
        if (shouldStripInboxPayload(entry, snap, unsyncedFeedIds, caches)) {
            stripped.add(entry.id)
        }
    }
    return stripped
}

private fun shouldStripInboxPayload(
    entry: EntryEntity,
    snap: OutgoingGraphSnapshot,
    unsyncedFeedIds: Set<String>,
    caches: OutgoingBatchCaches,
): Boolean {
    val isUnsyncedFeed = entry.id in unsyncedFeedIds
    val belongsToUnsyncedFeed = entry.id in snap.entryIdsInUnsyncedFeeds
    val state = snap.statesById[entry.id]
    val hasUnsyncableUrl = !entry.url.isNullOrBlank() && !caches.isEntryUrlSyncable(entry)
    val isUnsyncableBlankInbox =
        entry.url.isNullOrBlank() && state != null && state.inboxState != "none"
    return isUnsyncedFeed || belongsToUnsyncedFeed || hasUnsyncableUrl || isUnsyncableBlankInbox
}
