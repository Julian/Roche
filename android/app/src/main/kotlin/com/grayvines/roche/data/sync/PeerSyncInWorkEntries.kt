package com.grayvines.roche.data.sync

import com.grayvines.roche.core.SCHEME_ARXIV
import com.grayvines.roche.core.SCHEME_DOI
import com.grayvines.roche.core.SCHEME_FEED_GUID
import com.grayvines.roche.core.SCHEME_ISBN
import com.grayvines.roche.core.isLocalDocumentUrl
import com.grayvines.roche.data.catalog.normalizeIdentifierValue
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.model.EntryKind
import uniffi.roche_core.EditMergeAuthority
import uniffi.roche_core_ffi.antennapodFeedGuidSetsConflictFfi
import uniffi.roche_core_ffi.antennapodIsFallbackGuid

private val EDITABLE_IDENT_SCHEMES = listOf(SCHEME_DOI, SCHEME_ISBN, SCHEME_ARXIV)

private class WorkEntriesBatchState(
    val specsById: Map<String, CollectionSpecEntity>,
    val originalEntriesById: Map<String, EntryEntity>,
    val workingEntriesById: MutableMap<String, EntryEntity>,
    val originalContentsById: Map<String, EntryContentEntity>,
    val workingContentsById: MutableMap<String, EntryContentEntity>,
    val originalStatesById: Map<String, EntryStateEntity>,
    val workingStatesById: MutableMap<String, EntryStateEntity>,
    val identsByEntryId: MutableMap<String, MutableList<EntryIdentifierEntity>>,
    val entryIdBySchemeValue: MutableMap<Pair<String, String>, String>,
    val prefetchedIdentOwnerIds: MutableSet<String>,
    val sharedPodcastUrls: Set<String>,
) {
    val touchedEntryIds = LinkedHashSet<String>()
    val touchedContentIds = LinkedHashSet<String>()
    val touchedStateIds = LinkedHashSet<String>()
    val clearedSchemesByOwner = LinkedHashMap<String, MutableSet<String>>()
    val pendingIdentInserts = ArrayList<EntryIdentifierEntity>()
    val skipUrlMatchKeyIds = HashSet<String>()
}

internal suspend fun mergeWorkEntriesBatchInTx(
    dao: RocheDao,
    workEntries: List<PreprocessedWorkEntry>,
    ctx: IncomingEntriesMergeCtx,
) {
    if (workEntries.isEmpty()) return
    val batch = prefetchWorkEntriesBatch(dao, workEntries, ctx)
    for (pre in workEntries) {
        mergeWorkEntryInBatch(dao, pre, ctx, batch)
    }
    flushWorkEntriesBatch(dao, batch, ctx.txCtx)
}

private suspend fun prefetchWorkEntriesBatch(
    dao: RocheDao,
    workEntries: List<PreprocessedWorkEntry>,
    ctx: IncomingEntriesMergeCtx,
): WorkEntriesBatchState {
    val specsById = ctx.txCtx.specsById()
    val (candidateIds, identValuesByScheme) = collectWorkPrefetchKeys(workEntries, ctx.idRemap)
    val entryIdBySchemeValue = HashMap<Pair<String, String>, String>()
    val allLookupIds = LinkedHashSet<String>(candidateIds)
    for ((scheme, values) in identValuesByScheme) {
        for (chunk in values.chunked(SYNC_BIND_CHUNK_SIZE)) {
            for (ident in dao.getIdentifiersBySchemeValues(scheme, chunk)) {
                entryIdBySchemeValue[ident.scheme to ident.value] = ident.entryId
                allLookupIds.add(ident.entryId)
            }
        }
    }
    val workingEntriesById = prefetchWorkEntriesAndRedirects(dao, allLookupIds)
    val originalEntriesById = HashMap(workingEntriesById)
    val existingIds = workingEntriesById.keys.toList()
    val originalContentsById = HashMap<String, EntryContentEntity>()
    val originalStatesById = HashMap<String, EntryStateEntity>()
    val identsByEntryId = HashMap<String, MutableList<EntryIdentifierEntity>>()
    for (chunk in existingIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (content in dao.getEntryContentsByIds(chunk)) {
            originalContentsById[content.entryId] = content
        }
        for (state in dao.getEntryStatesByIds(chunk)) {
            originalStatesById[state.entryId] = state
        }
        for (ident in dao.getIdentifiersForEntries(chunk)) {
            identsByEntryId.getOrPut(ident.entryId) { ArrayList() }.add(ident)
            entryIdBySchemeValue[ident.scheme to ident.value] = ident.entryId
        }
    }
    val sharedPodcastUrls = collectSharedPodcastUrlsForWorkBatch(workEntries, ctx.txCtx)
    return WorkEntriesBatchState(
        specsById = specsById,
        originalEntriesById = originalEntriesById,
        workingEntriesById = workingEntriesById,
        originalContentsById = originalContentsById,
        workingContentsById = HashMap(originalContentsById),
        originalStatesById = originalStatesById,
        workingStatesById = HashMap(originalStatesById),
        identsByEntryId = identsByEntryId,
        entryIdBySchemeValue = entryIdBySchemeValue,
        prefetchedIdentOwnerIds = HashSet(originalEntriesById.keys),
        sharedPodcastUrls = sharedPodcastUrls,
    )
}

private suspend fun collectSharedPodcastUrlsForWorkBatch(
    workEntries: List<PreprocessedWorkEntry>,
    txCtx: SyncTransactionContext,
): Set<String> {
    val omittedEntries = workEntries.filter {
        omitsSharedUrlIdentityForPreprocessed(it.resolvedKind, it.normalizedIdents)
    }
    if (omittedEntries.isEmpty()) return emptySet()
    val shared = HashSet<String>()
    for (feed in txCtx.feedSources()) {
        if (!feed.sourceType.equals("podcast", ignoreCase = true)) continue
        txCtx.canonicalizeSyncUrlCached(feed.feedUrl).takeIf { it.isNotEmpty() }?.let(shared::add)
        feed.siteUrl
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let(txCtx::canonicalizeSyncUrlCached)
            ?.takeIf { it.isNotEmpty() }
            ?.let(shared::add)
    }
    val batchCounts = HashMap<String, Int>()
    for (pre in omittedEntries) {
        val url = pre.canonUrl ?: continue
        val next = (batchCounts[url] ?: 0) + 1
        batchCounts[url] = next
        if (next > 1) shared.add(url)
    }
    return shared
}

private fun collectWorkPrefetchKeys(
    workEntries: List<PreprocessedWorkEntry>,
    idRemap: Map<String, String>,
): Pair<Set<String>, Map<String, Set<String>>> {
    val candidateIds = LinkedHashSet<String>(workEntries.size)
    val valuesByScheme = HashMap<String, MutableSet<String>>()
    for (pre in workEntries) {
        val lookupId = pre.rawId.ifEmpty { pre.deterministicFallbackId.orEmpty() }
        if (lookupId.isNotEmpty()) {
            candidateIds.add(lookupId)
        }
        collectWorkIdentPrefetchValues(pre, idRemap, valuesByScheme)
    }
    return candidateIds to valuesByScheme
}

private fun collectWorkIdentPrefetchValues(
    pre: PreprocessedWorkEntry,
    idRemap: Map<String, String>,
    valuesByScheme: MutableMap<String, MutableSet<String>>,
) {
    for (ident in pre.normalizedIdents) {
        val normalized =
            if (ident.scheme == SCHEME_FEED_GUID) {
                remapFeedGuidValue(ident.rawNormalizedValue, idRemap)
            } else {
                ident.rawNormalizedValue
            }
        if (normalized.isNotEmpty()) {
            valuesByScheme.getOrPut(ident.scheme) { HashSet() }.add(normalized)
        }
    }
    if (!omitsSharedUrlIdentityForPreprocessed(pre.resolvedKind, pre.normalizedIdents)) {
        pre.canonUrl?.let { valuesByScheme.getOrPut(IDENT_SCHEME_URL) { HashSet() }.add(it) }
    }
    pre.arxivIdFromUrl?.let { valuesByScheme.getOrPut(SCHEME_ARXIV) { HashSet() }.add(it) }
}

private suspend fun prefetchWorkEntriesAndRedirects(
    dao: RocheDao,
    initialIds: Set<String>,
): MutableMap<String, EntryEntity> {
    val byId = HashMap<String, EntryEntity>(initialIds.size)
    var frontier: Collection<String> = initialIds
    var hops = 0
    while (frontier.isNotEmpty() && hops <= MAX_MERGE_REDIRECT_HOPS) {
        val fetched =
            frontier
                .filter { it !in byId }
                .chunked(SYNC_BIND_CHUNK_SIZE)
                .flatMap { dao.getEntriesByIds(it) }
        val nextTargets = LinkedHashSet<String>()
        for (entry in fetched) {
            byId[entry.id] = entry
            val target = entry.mergedIntoId?.trim().orEmpty()
            if (target.isNotEmpty() && target !in byId) {
                nextTargets.add(target)
            }
        }
        frontier = nextTargets
        hops++
    }
    return byId
}

private suspend fun mergeWorkEntryInBatch(
    dao: RocheDao,
    pre: PreprocessedWorkEntry,
    ctx: IncomingEntriesMergeCtx,
    batch: WorkEntriesBatchState,
) {
    val itemAction = resolveEntrySuppression(dao, pre, ctx, batch.sharedPodcastUrls)
    if (itemAction == ItemTombstoneAction.SUPPRESS_ENTRY) {
        pre.rawId.takeIf { it.isNotEmpty() }?.let(ctx.suppressedEntryIds::add)
    } else {
        applyAcceptedWorkEntryInBatch(
            dao = dao,
            pre = pre,
            itemAction = itemAction,
            ctx = ctx,
            batch = batch,
        )
    }
}

private suspend fun applyAcceptedWorkEntryInBatch(
    dao: RocheDao,
    pre: PreprocessedWorkEntry,
    itemAction: ItemTombstoneAction,
    ctx: IncomingEntriesMergeCtx,
    batch: WorkEntriesBatchState,
) {
    val rawId = pre.rawId
    val targetId = resolveTargetEntryIdInBatch(pre, ctx.idRemap, batch)
    val existingEntry = batch.workingEntriesById[targetId]
    val blocked =
        isProtectedSystemCollectionId(targetId) ||
            existingEntry?.kind == EntryKind.COLLECTION.wireValue ||
            targetId in batch.specsById
    if (blocked) return
    if (rawId.isNotEmpty() && rawId != targetId) {
        ctx.idRemap[rawId] = targetId
    }
    val existingOmitsUrl =
        existingEntry != null &&
            shouldPreserveOmittedUrlIdentity(
                EntryKind.fromWireValue(existingEntry.kind),
                batch.identsByEntryId[targetId].orEmpty(),
            )
    val existingHasHtml = !batch.workingContentsById[targetId]?.contentHtml.isNullOrBlank()
    val outcome =
        buildMergedEntryOutcome(
            rec = pre.rec,
            targetId = targetId,
            resolvedKind = pre.resolvedKind,
            cleanTitle = pre.cleanTitle,
            entryHlc = pre.entryHlc,
            existing = existingEntry,
            txCtx = ctx.txCtx,
            existingOmitsUrlIdentity = existingOmitsUrl,
            existingHasHtml = existingHasHtml,
        )
    batch.workingEntriesById[targetId] = outcome.entity
    batch.touchedEntryIds.add(targetId)
    if (outcome.omitUrlMatchKey) {
        batch.skipUrlMatchKeyIds.add(targetId)
    } else {
        batch.skipUrlMatchKeyIds.remove(targetId)
    }
    ctx.txCtx.onEntryUpserted(targetId)
    if (itemAction != ItemTombstoneAction.SUPPRESS_INBOX_ONLY) {
        applyWorkContentAndStateInBatch(ctx.txCtx, targetId, pre.rec, outcome, batch)
    }
    mergeWorkIdentifiersInBatch(
        dao = dao,
        outcome = outcome,
        pre = pre,
        existingEntry = existingEntry,
        existingOmitsUrl = existingOmitsUrl,
        idRemap = ctx.idRemap,
        batch = batch,
    )
}

private fun applyWorkContentAndStateInBatch(
    txCtx: SyncTransactionContext,
    targetId: String,
    rec: SyncEntryRecordDto,
    outcome: MergedEntryOutcome,
    batch: WorkEntriesBatchState,
) {
    val nextContent =
        buildMergedEntryContentEntity(
            targetId = targetId,
            existingContent = batch.workingContentsById[targetId],
            contentDto = rec.content,
            summary = outcome.entity.summary,
            entryIncomingWins = outcome.contentIncomingWins,
            authority = outcome.authority,
        )
    if (nextContent != null) {
        batch.workingContentsById[targetId] = nextContent
        batch.touchedContentIds.add(targetId)
    }
    val stateDto = rec.state ?: return
    val nextState =
        buildMergedEntryStateIfAccepted(
            txCtx = txCtx,
            targetId = targetId,
            existingState = batch.workingStatesById[targetId],
            rec = rec,
            stateDto = stateDto,
            mergedEntry = outcome.entity,
        )
    if (nextState != null) {
        batch.workingStatesById[targetId] = nextState
        batch.touchedStateIds.add(targetId)
    }
}

private suspend fun mergeWorkIdentifiersInBatch(
    dao: RocheDao,
    outcome: MergedEntryOutcome,
    pre: PreprocessedWorkEntry,
    existingEntry: EntryEntity?,
    existingOmitsUrl: Boolean,
    idRemap: Map<String, String>,
    batch: WorkEntriesBatchState,
) {
    val mergedEntry = outcome.entity
    val editAuthority = outcome.authority
    val identOwner = resolveWorkIdentOwner(dao, mergedEntry, batch)
    val resolvedKind = EntryKind.fromWireValue(mergedEntry.kind)
    val existingKind = existingEntry?.let { EntryKind.fromWireValue(it.kind) } ?: resolvedKind
    reconcileWorkIdentRemovalsInBatch(
        owner = identOwner,
        outcome = outcome,
        resolvedKind = resolvedKind,
        existingKind = existingKind,
        existingUrl = existingEntry?.url,
        pre = pre,
        idRemap = idRemap,
        batch = batch,
    )
    val rows =
        if (resolvedKind == pre.resolvedKind) {
            collectPreprocessedWorkIdentRows(
                identOwner = identOwner,
                pre = pre,
                editAuthority = editAuthority,
                idRemap = idRemap,
            )
        } else {
            collectIncomingIdentRows(
                identOwner = identOwner,
                resolvedKind = resolvedKind,
                rec = pre.rec,
                cleanUrl = pre.cleanUrl,
                editAuthority = editAuthority,
                isPlainEntry = true,
                idRemap = idRemap,
            )
        }
    val blockStalePodcastIdents = !outcome.contentIncomingWins && existingOmitsUrl
    applyWorkIdentInsertsInBatch(identOwner, rows, blockStalePodcastIdents, batch)
}

private fun reconcileWorkIdentRemovalsInBatch(
    owner: String,
    outcome: MergedEntryOutcome,
    resolvedKind: EntryKind,
    existingKind: EntryKind,
    existingUrl: String?,
    pre: PreprocessedWorkEntry,
    idRemap: Map<String, String>,
    batch: WorkEntriesBatchState,
) {
    val ownerIdents = batch.identsByEntryId[owner]
    if (outcome.authority == EditMergeAuthority.INCOMING_EDIT) {
        for (scheme in EDITABLE_IDENT_SCHEMES) {
            removeOwnerIdentsByScheme(owner, scheme, null, ownerIdents, batch)
        }
    }
    val dropOldUrl =
        (outcome.authority == EditMergeAuthority.INCOMING_EDIT || outcome.contentIncomingWins) &&
            outcome.entity.url != existingUrl &&
            !existingUrl.isNullOrBlank()
    if (dropOldUrl) {
        val oldNorm = normalizeIdentifierValue(existingKind, IDENT_SCHEME_URL, existingUrl)
        if (oldNorm.isNotEmpty()) {
            removeOwnerIdentsByScheme(owner, IDENT_SCHEME_URL, oldNorm, ownerIdents, batch)
        }
    }
    val incomingOmitsUrl =
        if (resolvedKind == pre.resolvedKind) {
            omitsSharedUrlIdentityForPreprocessed(resolvedKind, pre.normalizedIdents)
        } else {
            omitsSharedUrlIdentityForDto(resolvedKind, pre.rec.identifiers)
        }
    if (outcome.contentIncomingWins && incomingOmitsUrl) {
        pruneRepairedPodcastIdentsInBatch(owner, pre, idRemap, ownerIdents, batch)
    }
}

private fun feedGuidPrefixOrNull(feedGuidValue: String): String? =
    feedGuidValue.indexOf(':').takeIf { it > 0 }?.let { feedGuidValue.substring(0, it + 1) }

private fun isStaleFallbackOnlyUpgrade(
    incomingGuids: Set<String>,
    incomingRealPrefixes: Set<String>,
    ownerIdents: List<EntryIdentifierEntity>?,
): Boolean {
    if (incomingGuids.isEmpty() || incomingRealPrefixes.isNotEmpty()) return false
    val existingRealPrefixes =
        ownerIdents
            .orEmpty()
            .filter { it.scheme == SCHEME_FEED_GUID && !antennapodIsFallbackGuid(it.value) }
            .mapNotNull { feedGuidPrefixOrNull(it.value) }
            .toSet()
    return incomingGuids.all { g ->
        antennapodIsFallbackGuid(g) && feedGuidPrefixOrNull(g) in existingRealPrefixes
    }
}

private fun pruneRepairedPodcastIdentsInBatch(
    owner: String,
    pre: PreprocessedWorkEntry,
    idRemap: Map<String, String>,
    ownerIdents: MutableList<EntryIdentifierEntity>?,
    batch: WorkEntriesBatchState,
) {
    val incomingGuids = extractNormalizedIncomingFeedGuids(pre.normalizedIdents, idRemap)
    val incomingRealPrefixes =
        incomingGuids
            .filterNot(::antennapodIsFallbackGuid)
            .mapNotNull(::feedGuidPrefixOrNull)
            .toSet()
    if (isStaleFallbackOnlyUpgrade(incomingGuids, incomingRealPrefixes, ownerIdents)) return
    val existingHadUrl = ownerIdents?.any { it.scheme == IDENT_SCHEME_URL } == true
    if (existingHadUrl) {
        removeOwnerIdentsByScheme(owner, IDENT_SCHEME_URL, null, ownerIdents, batch)
    }
    val incomingPrefixes = incomingGuids.mapNotNull(::feedGuidPrefixOrNull).toSet()
    val fallbackOnlyPrefixes =
        incomingGuids
            .filter(::antennapodIsFallbackGuid)
            .mapNotNull(::feedGuidPrefixOrNull)
            .filterTo(HashSet()) { it !in incomingRealPrefixes }
    val staleGuids =
        ownerIdents
            ?.filter { ident ->
                val protectedReal =
                    !antennapodIsFallbackGuid(ident.value) &&
                        fallbackOnlyPrefixes.any { ident.value.startsWith(it) }
                ident.scheme == SCHEME_FEED_GUID &&
                    !protectedReal &&
                    ident.value !in incomingGuids &&
                    (existingHadUrl || incomingPrefixes.any { ident.value.startsWith(it) })
            }
            ?.map { it.value }
            .orEmpty()
    for (stale in staleGuids) {
        removeOwnerIdentsByScheme(owner, SCHEME_FEED_GUID, stale, ownerIdents, batch)
    }
}

private fun applyWorkIdentInsertsInBatch(
    owner: String,
    rows: List<EntryIdentifierEntity>,
    blockStalePodcastIdents: Boolean,
    batch: WorkEntriesBatchState,
) {
    for (row in rows.distinctBy { it.scheme to it.value }) {
        val key = row.scheme to row.value
        val existingOwner = batch.entryIdBySchemeValue[key]
        val skipStale =
            blockStalePodcastIdents &&
                (row.scheme == IDENT_SCHEME_URL ||
                    row.scheme == SCHEME_FEED_GUID && existingOwner != owner)
        val skipStaleFallback =
            row.scheme == SCHEME_FEED_GUID &&
                ownerHasRealFeedGuidForSameFeed(owner, row.value, batch)
        val ownedAfter =
            if (!skipStale && !skipStaleFallback && existingOwner == null) {
                batch.entryIdBySchemeValue[key] = row.entryId
                batch.identsByEntryId.getOrPut(row.entryId) { ArrayList() }.add(row)
                batch.pendingIdentInserts.add(row)
                true
            } else {
                existingOwner == owner
            }
        if (ownedAfter && row.scheme == SCHEME_FEED_GUID) {
            pruneStaleFallbackFeedGuidsInBatch(owner, row.value, batch)
        }
    }
}

private fun ownerHasRealFeedGuidForSameFeed(
    owner: String,
    feedGuidValue: String,
    batch: WorkEntriesBatchState,
): Boolean {
    val colonIdx = if (antennapodIsFallbackGuid(feedGuidValue)) feedGuidValue.indexOf(':') else -1
    val feedPrefix = if (colonIdx > 0) feedGuidValue.substring(0, colonIdx + 1) else null
    return feedPrefix != null &&
        batch.identsByEntryId[owner].orEmpty().any { ident ->
            ident.scheme == SCHEME_FEED_GUID &&
                ident.value.startsWith(feedPrefix) &&
                !antennapodIsFallbackGuid(ident.value)
        }
}

private fun pruneStaleFallbackFeedGuidsInBatch(
    owner: String,
    realFeedGuidValue: String,
    batch: WorkEntriesBatchState,
) {
    val colonIdx =
        if (antennapodIsFallbackGuid(realFeedGuidValue)) -1 else realFeedGuidValue.indexOf(':')
    val ownerIdents = if (colonIdx > 0) batch.identsByEntryId[owner] else null
    if (ownerIdents != null) {
        val fallbackPrefix = "${realFeedGuidValue.substring(0, colonIdx)}:ap-fallback:"
        val staleValues =
            ownerIdents
                .filter { it.scheme == SCHEME_FEED_GUID && it.value.startsWith(fallbackPrefix) }
                .map { it.value }
        for (stale in staleValues) {
            removeOwnerIdentsByScheme(owner, SCHEME_FEED_GUID, stale, ownerIdents, batch)
        }
    }
}

private suspend fun resolveWorkIdentOwner(
    dao: RocheDao,
    mergedEntry: EntryEntity,
    batch: WorkEntriesBatchState,
): String {
    val mergedInto = mergedEntry.mergedIntoId?.trim()?.takeIf { it.isNotEmpty() }
    return when {
        mergedInto == null -> mergedEntry.id
        mergedInto in batch.workingEntriesById -> mergedInto
        dao.getEntryById(mergedInto) != null -> loadDbOnlyOwnerIdents(dao, mergedInto, batch)
        else -> mergedEntry.id
    }
}

private suspend fun loadDbOnlyOwnerIdents(
    dao: RocheDao,
    ownerId: String,
    batch: WorkEntriesBatchState,
): String {
    if (batch.prefetchedIdentOwnerIds.add(ownerId)) {
        for (ident in dao.getIdentifiersForEntry(ownerId)) {
            batch.identsByEntryId.getOrPut(ident.entryId) { ArrayList() }.add(ident)
            batch.entryIdBySchemeValue.putIfAbsent(ident.scheme to ident.value, ident.entryId)
        }
    }
    return ownerId
}

private fun removeOwnerIdentsByScheme(
    owner: String,
    scheme: String,
    onlyValue: String?,
    ownerIdents: MutableList<EntryIdentifierEntity>?,
    batch: WorkEntriesBatchState,
) {
    val matching =
        ownerIdents
            ?.filter { it.scheme == scheme && (onlyValue == null || it.value == onlyValue) }
            .orEmpty()
    if (matching.isEmpty()) return
    ownerIdents?.removeAll(matching.toSet())
    for (row in matching) {
        if (batch.entryIdBySchemeValue[row.scheme to row.value] == owner) {
            batch.entryIdBySchemeValue.remove(row.scheme to row.value)
        }
    }
    batch.clearedSchemesByOwner.getOrPut(owner) { LinkedHashSet() }.add(scheme)
}

private suspend fun flushWorkEntriesBatch(
    dao: RocheDao,
    batch: WorkEntriesBatchState,
    txCtx: SyncTransactionContext,
) {
    val (entriesToInsert, entriesToUpdate) =
        partitionChangedRows(
            batch.touchedEntryIds,
            batch.originalEntriesById,
            batch.workingEntriesById,
        )
    flushEntriesBatch(dao, entriesToInsert, entriesToUpdate, txCtx, batch.skipUrlMatchKeyIds)

    val (contentsToInsert, contentsToUpdate) =
        partitionChangedRows(
            batch.touchedContentIds,
            batch.originalContentsById,
            batch.workingContentsById,
        )
    flushEntryContentsBatch(dao, contentsToInsert, contentsToUpdate)

    val (statesToInsert, statesToUpdate) =
        partitionChangedRows(
            batch.touchedStateIds,
            batch.originalStatesById,
            batch.workingStatesById,
        )
    flushEntryStatesBatch(dao, statesToInsert, statesToUpdate)
    recordAppliedWorkEntryChanges(
        applied = txCtx.pullAppliedChanges,
        batch = batch,
        entriesToInsert = entriesToInsert,
        entriesToUpdate = entriesToUpdate,
        contentsToInsert = contentsToInsert,
        contentsToUpdate = contentsToUpdate,
        statesToInsert = statesToInsert,
        statesToUpdate = statesToUpdate,
    )
    flushWorkIdentifiersBatch(dao, batch)
}

private fun recordAppliedWorkEntryChanges(
    applied: SyncPullAppliedChanges?,
    batch: WorkEntriesBatchState,
    entriesToInsert: List<EntryEntity>,
    entriesToUpdate: List<EntryEntity>,
    contentsToInsert: List<EntryContentEntity>,
    contentsToUpdate: List<EntryContentEntity>,
    statesToInsert: List<EntryStateEntity>,
    statesToUpdate: List<EntryStateEntity>,
) {
    if (applied == null) return
    recordAppliedWorkEntryRows(applied, batch, entriesToInsert, entriesToUpdate)
    recordAppliedWorkContentRows(applied, batch, contentsToInsert, contentsToUpdate)
    recordAppliedWorkStateRows(applied, batch, statesToInsert, statesToUpdate)
}

private fun recordAppliedWorkEntryRows(
    applied: SyncPullAppliedChanges,
    batch: WorkEntriesBatchState,
    entriesToInsert: List<EntryEntity>,
    entriesToUpdate: List<EntryEntity>,
) {
    for (entry in entriesToInsert) {
        if (entry.mergedIntoId.isNullOrBlank()) applied.recordEntry(entry.id)
    }
    for (entry in entriesToUpdate) {
        if (
            entry.mergedIntoId.isNullOrBlank() &&
                isUserVisibleWorkEntryChange(batch.originalEntriesById[entry.id], entry)
        ) {
            applied.recordEntry(entry.id)
        }
    }
}

private fun recordAppliedWorkContentRows(
    applied: SyncPullAppliedChanges,
    batch: WorkEntriesBatchState,
    contentsToInsert: List<EntryContentEntity>,
    contentsToUpdate: List<EntryContentEntity>,
) {
    for (content in contentsToInsert) {
        if (batch.workingEntriesById[content.entryId]?.mergedIntoId.isNullOrBlank()) {
            applied.recordEntry(content.entryId)
        }
    }
    for (content in contentsToUpdate) {
        if (batch.workingEntriesById[content.entryId]?.mergedIntoId.isNullOrBlank()) {
            applied.recordEntry(content.entryId)
        }
    }
}

private fun recordAppliedWorkStateRows(
    applied: SyncPullAppliedChanges,
    batch: WorkEntriesBatchState,
    statesToInsert: List<EntryStateEntity>,
    statesToUpdate: List<EntryStateEntity>,
) {
    for (state in statesToInsert) {
        if (batch.workingEntriesById[state.entryId]?.mergedIntoId.isNullOrBlank()) {
            applied.recordEntry(state.entryId)
        }
    }
    for (state in statesToUpdate) {
        if (
            batch.workingEntriesById[state.entryId]?.mergedIntoId.isNullOrBlank() &&
                isUserVisibleEntryStateChange(batch.originalStatesById[state.entryId], state)
        ) {
            applied.recordEntry(state.entryId)
        }
    }
}

private suspend fun flushWorkIdentifiersBatch(dao: RocheDao, batch: WorkEntriesBatchState) {
    val finalInserts = LinkedHashMap<Pair<String, String>, EntryIdentifierEntity>()
    for ((owner, schemes) in batch.clearedSchemesByOwner) {
        for (scheme in schemes) {
            dao.deleteEntryIdentifiersByScheme(scheme, owner)
        }
        for (row in batch.identsByEntryId[owner].orEmpty()) {
            if (row.scheme in schemes) {
                finalInserts[row.scheme to row.value] = row
            }
        }
    }
    for (row in batch.pendingIdentInserts) {
        val key = row.scheme to row.value
        if (batch.entryIdBySchemeValue[key] == row.entryId) {
            finalInserts.putIfAbsent(key, row)
        }
    }
    if (finalInserts.isNotEmpty()) {
        for (chunk in finalInserts.values.toList().chunked(SYNC_BIND_CHUNK_SIZE)) {
            dao.insertEntryIdentifiersIgnore(chunk)
        }
    }
}

private fun resolveTargetEntryIdInBatch(
    pre: PreprocessedWorkEntry,
    idRemap: Map<String, String>,
    batch: WorkEntriesBatchState,
): String {
    val rawId = pre.rawId
    val existingById =
        if (rawId.isNotEmpty()) {
            followMergedIdInBatch(rawId, batch.workingEntriesById)
                ?: rawId.takeIf { it in batch.workingEntriesById }
        } else {
            null
        }
    val incomingFeedGuids = extractNormalizedIncomingFeedGuids(pre.normalizedIdents, idRemap)
    val omitSharedUrl =
        omitsSharedUrlIdentityForPreprocessed(pre.resolvedKind, pre.normalizedIdents)
    return existingById
        ?: matchIdentOwnerInBatch(
            normalizedIdents = pre.normalizedIdents,
            resolvedKind = pre.resolvedKind,
            idRemap = idRemap,
            incomingFeedGuids = incomingFeedGuids,
            batch = batch,
        )
        ?: if (omitSharedUrl) {
            null
        } else {
            matchCanonUrlOwnerInBatch(pre.canonUrl, pre.resolvedKind, incomingFeedGuids, batch)
        }
        ?: rawId.ifEmpty { checkNotNull(pre.deterministicFallbackId) }
}

private fun followMergedIdInBatch(
    entryId: String,
    entriesById: Map<String, EntryEntity>,
): String? {
    var current = entryId.trim()
    if (current.isEmpty()) return null
    val visited = HashSet<String>()
    var result: String? = null
    var hops = 0
    while (result == null && hops < MAX_MERGE_REDIRECT_HOPS && visited.add(current)) {
        val row = entriesById[current] ?: break
        val next = row.mergedIntoId?.trim()?.takeIf { it.isNotEmpty() }
        if (next == null) {
            result = row.id
        } else {
            current = next
            hops++
        }
    }
    return result
}

private fun extractNormalizedIncomingFeedGuids(
    normalizedIdents: List<PreNormalizedIdent>,
    idRemap: Map<String, String>,
): Set<String> = buildSet {
    for (ident in normalizedIdents) {
        if (ident.scheme == SCHEME_FEED_GUID) {
            val remapped = remapFeedGuidValue(ident.rawNormalizedValue, idRemap)
            if (remapped.isNotEmpty()) add(remapped)
        }
    }
}

private fun hasConflictingFeedGuidInBatch(
    candidateId: String,
    incomingFeedGuids: Set<String>,
    batch: WorkEntriesBatchState,
): Boolean {
    if (incomingFeedGuids.isEmpty()) return false
    val existingFeedGuids =
        batch.identsByEntryId[candidateId]
            .orEmpty()
            .filter { it.scheme == SCHEME_FEED_GUID }
            .map { it.value }
    return existingFeedGuids.isNotEmpty() &&
        antennapodFeedGuidSetsConflictFfi(existingFeedGuids, incomingFeedGuids.toList())
}

private fun matchIdentOwnerInBatch(
    normalizedIdents: List<PreNormalizedIdent>,
    resolvedKind: EntryKind,
    idRemap: Map<String, String>,
    incomingFeedGuids: Set<String>,
    batch: WorkEntriesBatchState,
): String? {
    // Match strong non-URL identifiers (e.g. `feed_guid`, `doi`, `isbn`) before falling back to
    // `url` so wire ordering never collapses a GUID-bearing episode into a GUID-less URL owner.
    val strongMatch =
        normalizedIdents
            .asSequence()
            .filter { it.scheme != IDENT_SCHEME_URL }
            .firstNotNullOfOrNull { ident ->
                matchSingleIdentInBatch(ident, resolvedKind, idRemap, incomingFeedGuids, batch)
            }
    return strongMatch
        ?: normalizedIdents
            .asSequence()
            .filter { it.scheme == IDENT_SCHEME_URL }
            .firstNotNullOfOrNull { ident ->
                matchSingleIdentInBatch(ident, resolvedKind, idRemap, incomingFeedGuids, batch)
            }
}

private fun isLocalDocumentCandidateInBatch(
    entryId: String,
    batch: WorkEntriesBatchState,
): Boolean = isLocalDocumentUrl(batch.workingEntriesById[entryId]?.url)

private fun matchSingleIdentInBatch(
    ident: PreNormalizedIdent,
    resolvedKind: EntryKind,
    idRemap: Map<String, String>,
    incomingFeedGuids: Set<String>,
    batch: WorkEntriesBatchState,
): String? {
    val s = ident.scheme
    val v =
        if (s == SCHEME_FEED_GUID) {
            remapFeedGuidValue(ident.rawNormalizedValue, idRemap)
        } else {
            ident.rawNormalizedValue
        }
    val owner = v.takeIf { it.isNotEmpty() }?.let { batch.entryIdBySchemeValue[s to it] }
    val resolved = owner?.let { followMergedIdInBatch(it, batch.workingEntriesById) ?: it }
    val compatible =
        resolved != null &&
            !isLocalDocumentCandidateInBatch(resolved, batch) &&
            (s != IDENT_SCHEME_URL ||
                batch.workingEntriesById[resolved]?.let {
                    EntryKind.fromWireValue(it.kind) == resolvedKind
                } != false && !hasConflictingFeedGuidInBatch(resolved, incomingFeedGuids, batch))
    return resolved?.takeIf { compatible }
}

private fun matchCanonUrlOwnerInBatch(
    canonUrl: String?,
    resolvedKind: EntryKind,
    incomingFeedGuids: Set<String>,
    batch: WorkEntriesBatchState,
): String? {
    val urlOwner = canonUrl?.let { batch.entryIdBySchemeValue[IDENT_SCHEME_URL to it] }
    val resolved = urlOwner?.let { followMergedIdInBatch(it, batch.workingEntriesById) ?: it }
    return resolved?.takeIf { id ->
        !isLocalDocumentCandidateInBatch(id, batch) &&
            batch.workingEntriesById[id]?.let {
                EntryKind.fromWireValue(it.kind) == resolvedKind
            } == true &&
            !hasConflictingFeedGuidInBatch(id, incomingFeedGuids, batch)
    }
}
