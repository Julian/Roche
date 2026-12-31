package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.DEFAULT_SAVED_HOST
import com.grayvines.roche.core.SCHEME_ARXIV
import com.grayvines.roche.core.SCHEME_FEED_GUID
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.canonicalizeUrlMatchKey
import com.grayvines.roche.core.deterministicFeedGuidItemId
import com.grayvines.roche.core.deterministicItemId
import com.grayvines.roche.core.extractArxivIdentifier
import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.feedGuidIdentifierValue
import com.grayvines.roche.core.isEntryUserEdited
import com.grayvines.roche.core.isPlaceholderFeedTitle
import com.grayvines.roche.core.isYoutubeUrl
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.core.normalizePlainText
import com.grayvines.roche.core.normalizeTitleText
import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.core.shouldHealUnnormalizedTitle
import com.grayvines.roche.data.boards.collectDedupEntryIdsInDao
import com.grayvines.roche.data.boards.pickBestDedupEntryInDao
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.MAX_SQLITE_HTML_CHARS
import com.grayvines.roche.data.local.MAX_SQLITE_SUMMARY_CHARS
import com.grayvines.roche.data.local.MAX_SQLITE_TEXT_CHARS
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.followMergedIdInDao
import com.grayvines.roche.data.local.upsertItems
import com.grayvines.roche.model.ItemStatus
import uniffi.roche_core_ffi.antennapodIsFallbackGuid

private const val CONTENT_TYPE_AUDIO = "audio"
private const val CONTENT_TYPE_VIDEO = "video"
private const val INBOX_STATE_DISMISSED = "dismissed"
private const val INBOX_STATE_UNREAD = "unread"
private const val POLL_IDENT_PREFETCH_CHUNK = 450

private data class PreparedPolledCandidate(
    val candidate: ParsedFeedCandidateItem,
    val cleanUrl: String,
    val canonicalUrlKey: String,
)

private data class PolledFeedExtraLink(
    val entryId: String,
    val canonicalUrlKey: String,
    val arxivId: String?,
    val countsAsLinked: Boolean = false,
)

private class PolledFeedLookupIndex(existingItems: List<InboxItemRow>) {
    val byNaturalUrl = existingItems.associateBy { canonicalizeSyncUrl(it.url) }.toMutableMap()
    val byMatchKey =
        existingItems
            .mapNotNull { item -> canonicalizeUrlMatchKey(item.url)?.let { it to item } }
            .toMap()
            .toMutableMap()
    val byId = existingItems.associateBy { it.id }.toMutableMap()
    val byGuid = HashMap<String, InboxItemRow>()
    val guidsByEntryId = HashMap<String, MutableSet<String>>()
    val preloadedGuidEntryIds = HashSet<String>(existingItems.size)

    fun findByGuid(guidValue: String?): InboxItemRow? = guidValue?.let { byGuid[it] }

    fun findLocal(canonicalUrlKey: String, detId: String, matchKey: String?): InboxItemRow? =
        byNaturalUrl[canonicalUrlKey] ?: byId[detId] ?: matchKey?.let { byMatchKey[it] }

    fun put(canonicalUrlKey: String, matchKey: String?, guidValue: String?, row: InboxItemRow) {
        byNaturalUrl[canonicalUrlKey] = row
        byId[row.id] = row
        if (matchKey != null) byMatchKey[matchKey] = row
        recordGuid(guidValue, row)
    }

    fun putGuidOnly(guidValue: String?, row: InboxItemRow) {
        byId[row.id] = row
        recordGuid(guidValue, row)
    }

    fun preloadGuidIdent(entryId: String, guidValue: String) {
        val row = byId[entryId] ?: return
        byGuid[guidValue] = row
        guidsByEntryId.getOrPut(entryId) { HashSet() }.add(guidValue)
    }

    private fun recordGuid(guidValue: String?, row: InboxItemRow) {
        if (guidValue != null) {
            byGuid[guidValue] = row
            guidsByEntryId.getOrPut(row.id) { HashSet() }.add(guidValue)
        }
    }
}

private suspend fun buildPreloadedPollLookup(
    dao: RocheDao,
    existingItems: List<InboxItemRow>,
): PolledFeedLookupIndex {
    val lookup = PolledFeedLookupIndex(existingItems)
    if (existingItems.isEmpty()) return lookup
    val existingIds = existingItems.map { it.id }
    for (chunk in existingIds.chunked(POLL_IDENT_PREFETCH_CHUNK)) {
        for (ident in dao.getIdentifiersForEntries(chunk)) {
            if (ident.scheme.equals(SCHEME_FEED_GUID, ignoreCase = true)) {
                lookup.preloadGuidIdent(ident.entryId, ident.value)
            }
        }
    }
    lookup.preloadedGuidEntryIds.addAll(existingIds)
    return lookup
}

internal data class PolledUpsertResult(
    val newCount: Int,
    val insertedVideoItems: List<InboxItemRow>,
    val insertedArticleItems: List<InboxItemRow> = emptyList(),
    val insertedPaperItems: List<InboxItemRow> = emptyList(),
    val mutated: Boolean = false,
    val fetchFullContent: Boolean = false,
    val effectiveFeed: FeedRow? = null,
    val canAutoDiscoverFavicon: Boolean = false,
    val linkedCount: Int = 0,
    val abortReason: FeedPollAbortReason? = null,
)

private data class PolledBatchSideEffects(val autoQueued: Boolean, val linkedCount: Int)

internal fun shouldSkipShortCandidate(
    feed: FeedRow,
    candidate: ParsedFeedCandidateItem,
): Boolean =
    candidate.isShort &&
        !feed.includeShorts &&
        (feed.feedType.equals(FEED_TYPE_YOUTUBE, ignoreCase = true) || isYoutubeUrl(candidate.url))

private class PolledUpsertBatch(
    val lookup: PolledFeedLookupIndex,
    val toUpsert: MutableList<InboxItemRow> = ArrayList(),
    val insertedVideoItems: MutableList<InboxItemRow> = ArrayList(),
    val insertedArticleItems: MutableList<InboxItemRow> = ArrayList(),
    val insertedPaperItems: MutableList<InboxItemRow> = ArrayList(),
    val insertedPodcastItems: MutableList<InboxItemRow> = ArrayList(),
    val extraLinks: MutableList<PolledFeedExtraLink> = ArrayList(),
    val guidIdentifiers: MutableList<EntryIdentifierEntity> = ArrayList(),
    val skipUrlIdentityIds: MutableSet<String> = HashSet(),
)

internal suspend fun upsertPolledFeedBatch(
    dao: RocheDao,
    feed: FeedRow,
    candidates: List<ParsedFeedCandidateItem>,
    nowIso: String,
    markDirty: Boolean,
    nodeId: String,
    isFirstPoll: Boolean = false,
): PolledUpsertResult {
    val existingItems = dao.getItemsForFeed(feedId = feed.id, feedUrl = feed.url)
    val itemTombstones = dao.getTombstoneNaturalKeysByType("item").toHashSet()
    val entryTombstones = dao.getTombstoneNaturalKeysByType(TOMBSTONE_ENTITY_ENTRY).toHashSet()
    val lookup = buildPreloadedPollLookup(dao, existingItems)
    val prepared = preparePolledCandidates(feed, candidates)
    val sharedBatchUrls = collectSharedBatchUrls(feed, existingItems, lookup, prepared)
    val batch = PolledUpsertBatch(lookup)
    var newCount = 0

    for (entry in prepared) {
        val hasSharedUrl = entry.candidate.hasSharedUrl || entry.canonicalUrlKey in sharedBatchUrls
        val keys = buildPolledCandidateKeys(feed, entry, hasSharedUrl)
        if (!isPolledCandidateTombstoned(feed.url, keys, itemTombstones, entryTombstones)) {
            val countedNew =
                processSinglePolledCandidate(dao, feed, entry.candidate, keys, nowIso, batch)
            if (countedNew) newCount++
        }
    }
    val sideEffects =
        persistPolledBatchSideEffects(dao, feed, batch, nowIso, markDirty, nodeId, isFirstPoll)
    val mutated =
        batch.toUpsert.isNotEmpty() ||
            batch.extraLinks.isNotEmpty() ||
            batch.guidIdentifiers.isNotEmpty() ||
            sideEffects.autoQueued
    return PolledUpsertResult(
        newCount = newCount,
        insertedVideoItems = batch.insertedVideoItems,
        insertedArticleItems = batch.insertedArticleItems,
        insertedPaperItems = batch.insertedPaperItems,
        mutated = mutated,
        fetchFullContent = feed.fetchFullContent && feed.feedType.equals("rss", ignoreCase = true),
        effectiveFeed = feed,
        linkedCount = sideEffects.linkedCount,
    )
}

private fun preparePolledCandidates(
    feed: FeedRow,
    candidates: List<ParsedFeedCandidateItem>,
): List<PreparedPolledCandidate> = candidates.mapNotNull { candidate ->
    val cleanUrl = candidate.url.trim()
    if (shouldSkipShortCandidate(feed, candidate) || cleanUrl.isBlank()) {
        null
    } else {
        PreparedPolledCandidate(candidate, cleanUrl, canonicalizeSyncUrl(cleanUrl))
    }
}

private fun isPolledCandidateTombstoned(
    feedUrl: String,
    keys: PolledCandidateKeys,
    itemTombstones: Set<String>,
    entryTombstones: Set<String>,
): Boolean =
    if (keys.hasSharedUrl) {
        keys.detId in entryTombstones
    } else {
        itemNaturalKey(feedUrl, keys.cleanUrl) in itemTombstones
    }

private suspend fun persistPolledBatchSideEffects(
    dao: RocheDao,
    feed: FeedRow,
    batch: PolledUpsertBatch,
    nowIso: String,
    markDirty: Boolean,
    nodeId: String,
    isFirstPoll: Boolean,
): PolledBatchSideEffects {
    val linkedCount = countUnlinkedExtraFeedCandidates(dao, feed.id, batch.extraLinks)
    if (batch.toUpsert.isNotEmpty()) {
        dao.upsertItems(
            batch.toUpsert,
            markDirty = markDirty,
            nodeId = nodeId,
            skipUrlIdentityIds = batch.skipUrlIdentityIds,
        )
    }
    if (batch.guidIdentifiers.isNotEmpty()) {
        persistBackfilledGuidIdents(
            dao = dao,
            guidIdentifiers = batch.guidIdentifiers,
            upsertedIds = batch.toUpsert.mapTo(HashSet()) { it.id },
            markDirty = markDirty,
            nowIso = nowIso,
            nodeId = nodeId,
        )
    }
    if (batch.extraLinks.isNotEmpty()) {
        persistExtraFeedLinks(dao, feed.id, batch.extraLinks, nowIso, markDirty, nodeId)
    }
    val autoQueued =
        applyNewPodcastActionInTx(
            dao = dao,
            feed = feed,
            newlyInsertedPodcastItems = batch.insertedPodcastItems,
            isFirstPoll = isFirstPoll,
            nodeId = nodeId,
        )
    return PolledBatchSideEffects(autoQueued = autoQueued, linkedCount = linkedCount)
}

private suspend fun countUnlinkedExtraFeedCandidates(
    dao: RocheDao,
    feedId: String,
    extraLinks: List<PolledFeedExtraLink>,
): Int {
    val candidateIds =
        extraLinks.asSequence().filter { it.countsAsLinked }.map { it.entryId }.distinct().toList()
    if (candidateIds.isEmpty() || dao.getEntryById(feedId) == null) return 0
    return candidateIds.count { entryId -> dao.hasCollectionMembership(feedId, entryId) == 0 }
}

private data class PolledCandidateKeys(
    val cleanUrl: String,
    val canonicalUrlKey: String,
    val arxivId: String?,
    val matchKey: String?,
    val detId: String,
    val guidValue: String?,
    val hasSharedUrl: Boolean,
)

private fun buildPolledCandidateKeys(
    feed: FeedRow,
    prepared: PreparedPolledCandidate,
    hasSharedUrl: Boolean,
): PolledCandidateKeys {
    val candidate = prepared.candidate
    val cleanUrl = prepared.cleanUrl
    val rawGuid = candidate.guid?.trim()?.takeIf { it.isNotEmpty() }
    val detId =
        if (hasSharedUrl && rawGuid != null) {
            deterministicFeedGuidItemId(feed.url, rawGuid)
        } else {
            deterministicItemId(feed.url, cleanUrl)
        }
    return PolledCandidateKeys(
        cleanUrl = cleanUrl,
        canonicalUrlKey = prepared.canonicalUrlKey,
        arxivId = if (hasSharedUrl) null else extractArxivIdentifier(cleanUrl),
        matchKey = if (hasSharedUrl) null else canonicalizeUrlMatchKey(cleanUrl),
        detId = detId,
        guidValue = feedGuidIdentifierValue(feed.id, candidate.guid),
        hasSharedUrl = hasSharedUrl,
    )
}

private class SharedUrlTally {
    val counts = HashMap<String, Int>()
    val guidEntryCounts = HashMap<String, Int>()
    val distinctGuids = HashMap<String, MutableSet<String>>()

    fun record(urlKey: String, guid: String?) {
        if (urlKey.isEmpty()) return
        counts[urlKey] = (counts[urlKey] ?: 0) + 1
        if (!guid.isNullOrEmpty()) {
            guidEntryCounts[urlKey] = (guidEntryCounts[urlKey] ?: 0) + 1
            distinctGuids.getOrPut(urlKey) { HashSet() }.add(guid)
        }
    }
}

private fun collectSharedBatchUrls(
    feed: FeedRow,
    existingItems: List<InboxItemRow>,
    lookup: PolledFeedLookupIndex,
    prepared: List<PreparedPolledCandidate>,
): Set<String> {
    val shared = HashSet<String>()
    val isPodcastOrMedia =
        feed.feedType.equals(FEED_TYPE_PODCAST, ignoreCase = true) ||
            prepared.any {
                !it.candidate.audioUrl.isNullOrBlank() || !it.candidate.videoUrl.isNullOrBlank()
            }
    if (isPodcastOrMedia) {
        addCanonicalIfNotBlank(shared, feed.siteUrl)
        addCanonicalIfNotBlank(shared, feed.url)
    }
    val tally = SharedUrlTally()
    val candidateGuidsByUrl = recordPreparedSharedUrlStats(feed.id, prepared, tally)
    recordExistingSharedUrlStats(
        existingItems,
        lookup,
        candidateGuidsByUrl,
        isPodcastOrMedia,
        tally,
        shared,
    )
    collectTalliedSharedUrlKeys(tally, isPodcastOrMedia, shared)
    return shared
}

private fun recordPreparedSharedUrlStats(
    feedId: String,
    prepared: List<PreparedPolledCandidate>,
    tally: SharedUrlTally,
): Map<String, Set<String>> {
    val candidateGuidsByUrl = HashMap<String, MutableSet<String>>()
    for (entry in prepared) {
        val guidVal = feedGuidIdentifierValue(feedId, entry.candidate.guid)
        tally.record(entry.canonicalUrlKey, guidVal)
        if (guidVal != null && entry.canonicalUrlKey.isNotEmpty()) {
            candidateGuidsByUrl.getOrPut(entry.canonicalUrlKey) { HashSet() }.add(guidVal)
        }
    }
    return candidateGuidsByUrl
}

private fun collectTalliedSharedUrlKeys(
    tally: SharedUrlTally,
    isPodcastOrMedia: Boolean,
    shared: MutableSet<String>,
) {
    for ((urlKey, count) in tally.counts) {
        val guidEntries = tally.guidEntryCounts[urlKey] ?: 0
        val distinctGuidCount = tally.distinctGuids[urlKey]?.size ?: 0
        val allSameGuid = guidEntries == count && distinctGuidCount == 1
        val sharedAcrossMedia = isPodcastOrMedia && count > 1 && !allSameGuid
        if (distinctGuidCount > 1 || sharedAcrossMedia) {
            shared.add(urlKey)
        }
    }
}

private fun recordExistingSharedUrlStats(
    existingItems: List<InboxItemRow>,
    lookup: PolledFeedLookupIndex,
    candidateGuidsByUrl: Map<String, Set<String>>,
    isPodcastOrMedia: Boolean,
    tally: SharedUrlTally,
    shared: MutableSet<String>,
) {
    val existingCounts = HashMap<String, Int>()
    for (item in existingItems) {
        val key = canonicalizeSyncUrl(item.url)
        if (key.isEmpty()) continue
        existingCounts[key] = (existingCounts[key] ?: 0) + 1
        val itemGuids =
            lookup.guidsByEntryId[item.id].orEmpty().filterNot(::antennapodIsFallbackGuid)
        val seenInBatch = candidateGuidsByUrl[key].orEmpty()
        if (itemGuids.isNotEmpty() && itemGuids.none { it in seenInBatch }) {
            tally.record(key, itemGuids.first())
        }
    }
    if (isPodcastOrMedia) {
        for ((urlKey, count) in existingCounts) {
            if (count > 1) shared.add(urlKey)
        }
    }
}

private fun addCanonicalIfNotBlank(target: MutableSet<String>, rawUrl: String?) {
    val trimmed = rawUrl?.trim().orEmpty()
    if (trimmed.isNotEmpty()) target.add(canonicalizeSyncUrl(trimmed))
}

private suspend fun processSinglePolledCandidate(
    dao: RocheDao,
    feed: FeedRow,
    candidate: ParsedFeedCandidateItem,
    keys: PolledCandidateKeys,
    nowIso: String,
    batch: PolledUpsertBatch,
): Boolean {
    val (existingItem, catalogOnly) = resolveExistingPolledTarget(dao, batch, feed.id, keys)
    return when {
        existingItem != null ->
            updateExistingPolledItem(dao, existingItem, feed, candidate, keys, batch)
        catalogOnly != null ->
            adoptCatalogOnlyEntry(dao, catalogOnly, feed, candidate, keys, nowIso, batch)
        else -> insertNewPolledItem(dao, feed, candidate, keys, nowIso, batch)
    }
}

private suspend fun resolveExistingPolledTarget(
    dao: RocheDao,
    batch: PolledUpsertBatch,
    feedId: String,
    keys: PolledCandidateKeys,
): Pair<InboxItemRow?, EntryEntity?> {
    val guidTarget = keys.guidValue?.let { resolveGuidMatchedTarget(dao, batch, it) }
    if (guidTarget != null) return guidTarget
    if (keys.hasSharedUrl) return resolveSharedUrlDetIdTarget(dao, batch, feedId, keys)
    val localExisting = batch.lookup.findLocal(keys.canonicalUrlKey, keys.detId, keys.matchKey)
    val dedupId =
        if (localExisting == null) {
            resolveNonConflictingDedupEntryIdForPoll(dao, batch, feedId, keys)
        } else {
            null
        }
    val existingItem = localExisting ?: dedupId?.let { dao.getItemById(it) }
    val catalogOnly = if (existingItem == null) dedupId?.let { dao.getEntryById(it) } else null
    return guardConflictingPolledTarget(
        dao,
        batch,
        feedId,
        keys.guidValue,
        existingItem,
        catalogOnly,
    )
}

private suspend fun resolveNonConflictingDedupEntryIdForPoll(
    dao: RocheDao,
    batch: PolledUpsertBatch,
    feedId: String,
    keys: PolledCandidateKeys,
): String? {
    val candidates = collectDedupEntryIdsInDao(dao, keys.cleanUrl)
    if (candidates.isEmpty()) return null
    val nonConflicting = candidates.filter { cand ->
        !hasConflictingPolledFeedGuid(dao, batch, cand, feedId, keys.guidValue)
    }
    return pickBestDedupEntryInDao(dao, nonConflicting)
}

private suspend fun resolveSharedUrlDetIdTarget(
    dao: RocheDao,
    batch: PolledUpsertBatch,
    feedId: String,
    keys: PolledCandidateKeys,
): Pair<InboxItemRow?, EntryEntity?> {
    val localById = batch.lookup.byId[keys.detId]
    val resolvedId = if (localById == null) followMergedIdInDao(dao, keys.detId) else null
    val existingItem = localById ?: resolvedId?.let { batch.lookup.byId[it] ?: dao.getItemById(it) }
    val catalogOnly = if (existingItem == null) resolvedId?.let { dao.getEntryById(it) } else null
    return guardConflictingPolledTarget(
        dao,
        batch,
        feedId,
        keys.guidValue,
        existingItem,
        catalogOnly,
    )
}

private suspend fun guardConflictingPolledTarget(
    dao: RocheDao,
    batch: PolledUpsertBatch,
    feedId: String,
    incomingFeedGuid: String?,
    existingItem: InboxItemRow?,
    catalogOnly: EntryEntity?,
): Pair<InboxItemRow?, EntryEntity?> {
    val candidateId = existingItem?.id ?: catalogOnly?.id
    val conflicts =
        candidateId != null &&
            hasConflictingPolledFeedGuid(dao, batch, candidateId, feedId, incomingFeedGuid)
    return if (conflicts) null to null else existingItem to catalogOnly
}

private suspend fun hasConflictingPolledFeedGuid(
    dao: RocheDao,
    batch: PolledUpsertBatch,
    entryId: String,
    feedId: String,
    incomingFeedGuid: String?,
): Boolean {
    val combined = HashSet<String>()
    batch.lookup.guidsByEntryId[entryId]?.let(combined::addAll)
    if (entryId !in batch.lookup.preloadedGuidEntryIds) {
        dao.getIdentifiersForEntry(entryId)
            .filter { it.scheme.equals(SCHEME_FEED_GUID, ignoreCase = true) }
            .forEach { combined.add(it.value) }
    }
    return hasConflictingFeedGuid(combined, feedId, incomingFeedGuid)
}

private suspend fun resolveGuidMatchedTarget(
    dao: RocheDao,
    batch: PolledUpsertBatch,
    guidValue: String,
): Pair<InboxItemRow?, EntryEntity?>? {
    val guidLocal = batch.lookup.findByGuid(guidValue)
    if (guidLocal != null) return guidLocal to null
    val guidOwner =
        dao.getEntryIdByIdentifier(SCHEME_FEED_GUID, guidValue)?.let { ownerId ->
            followMergedIdInDao(dao, ownerId) ?: ownerId
        } ?: return null
    val item = batch.lookup.byId[guidOwner] ?: dao.getItemById(guidOwner)
    val catalogOnly = if (item == null) dao.getEntryById(guidOwner) else null
    return if (item != null || catalogOnly != null) item to catalogOnly else null
}

private suspend fun insertNewPolledItem(
    dao: RocheDao,
    feed: FeedRow,
    candidate: ParsedFeedCandidateItem,
    keys: PolledCandidateKeys,
    nowIso: String,
    batch: PolledUpsertBatch,
): Boolean {
    if (shouldSkipPodcastCandidate(feed, candidate)) return false
    val (targetId, usedGuidFallbackId) =
        resolveNewPolledEntryId(dao, batch, keys.detId, feed.url, candidate.guid)
    if (targetId == null) return false
    val omitUrlIdentity = keys.hasSharedUrl || usedGuidFallbackId
    val dismissedOnBoard =
        if (omitUrlIdentity) {
            false
        } else {
            keys.matchKey?.let { dao.isUrlMatchKeyDismissedOnActiveBoard(it) } == true
        }
    val created =
        buildNewPolledItemEntity(
            detId = targetId,
            feed = feed,
            candidate = candidate,
            cleanUrl = keys.cleanUrl,
            nowIso = nowIso,
            dismissedOnBoard = dismissedOnBoard,
        )
    batch.toUpsert.add(created)
    if (omitUrlIdentity) batch.skipUrlIdentityIds.add(created.id)
    if (keys.guidValue != null) {
        batch.guidIdentifiers.add(
            EntryIdentifierEntity(SCHEME_FEED_GUID, keys.guidValue, created.id)
        )
    }
    recordInsertedEnrichmentCandidates(batch, created, dismissedOnBoard)
    if (!dismissedOnBoard && isPlayableNewPodcastRow(feed, created)) {
        batch.insertedPodcastItems.add(created)
    }
    recordBatchLookupEntry(batch, keys, created, omitUrlIdentity)
    return !dismissedOnBoard
}

private fun recordInsertedEnrichmentCandidates(
    batch: PolledUpsertBatch,
    row: InboxItemRow,
    dismissed: Boolean,
) {
    if (row.duration.isNullOrBlank() && extractYoutubeVideoId(row.url) != null) {
        batch.insertedVideoItems.add(row)
    }
    if (!dismissed && row.contentType.equals("article", ignoreCase = true)) {
        batch.insertedArticleItems.add(row)
    }
    val isNonMediaPaperCandidate =
        row.audioUrl.isNullOrBlank() &&
            row.videoUrl.isNullOrBlank() &&
            !row.contentType.equals("audio", ignoreCase = true) &&
            !row.contentType.equals("video", ignoreCase = true)
    if (!dismissed && isNonMediaPaperCandidate && extractArxivIdentifier(row.url) != null) {
        batch.insertedPaperItems.add(row)
    }
}

private suspend fun resolveNewPolledEntryId(
    dao: RocheDao,
    batch: PolledUpsertBatch,
    detId: String,
    feedUrl: String,
    rawGuid: String?,
): Pair<String?, Boolean> {
    val detTaken = detId in batch.lookup.byId || dao.getEntryById(detId) != null
    if (!detTaken) return detId to false
    val guidId =
        rawGuid
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { deterministicFeedGuidItemId(feedUrl, it) }
    val resolved =
        if (guidId != null && guidId !in batch.lookup.byId && dao.getEntryById(guidId) == null) {
            guidId
        } else {
            null
        }
    return resolved to true
}

private suspend fun updateExistingPolledItem(
    dao: RocheDao,
    existingItem: InboxItemRow,
    feed: FeedRow,
    candidate: ParsedFeedCandidateItem,
    keys: PolledCandidateKeys,
    batch: PolledUpsertBatch,
): Boolean {
    val hadNoEntryState = dao.getEntryStateById(existingItem.id) == null
    val merged = mergeExistingPolledCandidate(dao, existingItem, feed, candidate, keys.matchKey)
    if (merged != existingItem || hadNoEntryState) {
        batch.toUpsert.add(merged)
        if (keys.hasSharedUrl) batch.skipUrlIdentityIds.add(merged.id)
    }
    if (
        keys.guidValue != null &&
            batch.lookup.findByGuid(keys.guidValue) == null &&
            dao.getEntryIdByIdentifier(SCHEME_FEED_GUID, keys.guidValue) == null
    ) {
        batch.guidIdentifiers.add(
            EntryIdentifierEntity(SCHEME_FEED_GUID, keys.guidValue, existingItem.id)
        )
    }
    val countedNew = hadNoEntryState && merged.inboxState == INBOX_STATE_UNREAD
    recordExistingPolledExtraLink(existingItem, feed, keys, batch, alreadyCountedNew = countedNew)
    recordBatchLookupEntry(batch, keys, merged, keys.hasSharedUrl)
    return countedNew
}

private fun recordExistingPolledExtraLink(
    existingItem: InboxItemRow,
    feed: FeedRow,
    keys: PolledCandidateKeys,
    batch: PolledUpsertBatch,
    alreadyCountedNew: Boolean,
) {
    val isGuidIdentifiedPodcast =
        feed.feedType.equals(FEED_TYPE_PODCAST, ignoreCase = true) && keys.guidValue != null
    val needsFeedMembership = existingItem.feedId != feed.id
    val needsExtraUrlIdent =
        !keys.hasSharedUrl &&
            !isGuidIdentifiedPodcast &&
            canonicalizeSyncUrl(existingItem.url) != keys.canonicalUrlKey
    if (needsFeedMembership || needsExtraUrlIdent) {
        batch.extraLinks.add(
            PolledFeedExtraLink(
                entryId = existingItem.id,
                canonicalUrlKey = if (needsExtraUrlIdent) keys.canonicalUrlKey else "",
                arxivId = if (needsExtraUrlIdent) keys.arxivId else null,
                countsAsLinked = needsFeedMembership && !alreadyCountedNew,
            )
        )
    }
}

private fun recordBatchLookupEntry(
    batch: PolledUpsertBatch,
    keys: PolledCandidateKeys,
    row: InboxItemRow,
    guidOnly: Boolean,
) {
    if (guidOnly) {
        batch.lookup.putGuidOnly(keys.guidValue, row)
    } else {
        batch.lookup.put(keys.canonicalUrlKey, keys.matchKey, keys.guidValue, row)
    }
}

private suspend fun adoptCatalogOnlyEntry(
    dao: RocheDao,
    existingEntry: EntryEntity,
    feed: FeedRow,
    candidate: ParsedFeedCandidateItem,
    keys: PolledCandidateKeys,
    nowIso: String,
    batch: PolledUpsertBatch,
): Boolean {
    val isConsumed =
        dao.getConsumptionLogsForEntry(existingEntry.id).any {
            it.status.equals("consumed", ignoreCase = true)
        }
    val dismissedOnBoard =
        keys.matchKey?.let { dao.isUrlMatchKeyDismissedOnActiveBoard(it) } == true
    val shouldBeDismissed = isConsumed || dismissedOnBoard
    val isStarred = dao.hasCollectionMembership(STARRED_COLLECTION_ID, existingEntry.id) > 0
    val adopted =
        buildAdoptedPolledRow(
            existingEntry = existingEntry,
            feed = feed,
            candidate = candidate,
            cleanUrl = keys.cleanUrl,
            nowIso = nowIso,
            shouldBeDismissed = shouldBeDismissed,
            isStarred = isStarred,
        )
    batch.toUpsert.add(adopted)
    if (keys.hasSharedUrl) batch.skipUrlIdentityIds.add(adopted.id)
    if (keys.guidValue != null) {
        batch.guidIdentifiers.add(
            EntryIdentifierEntity(SCHEME_FEED_GUID, keys.guidValue, existingEntry.id)
        )
    }
    recordInsertedEnrichmentCandidates(batch, adopted, shouldBeDismissed)
    val isGuidIdentifiedPodcast =
        feed.feedType.equals(FEED_TYPE_PODCAST, ignoreCase = true) && keys.guidValue != null
    val includeExtraUrl = !keys.hasSharedUrl && !isGuidIdentifiedPodcast
    batch.extraLinks.add(
        PolledFeedExtraLink(
            entryId = existingEntry.id,
            canonicalUrlKey = if (includeExtraUrl) keys.canonicalUrlKey else "",
            arxivId = if (includeExtraUrl) keys.arxivId else null,
        )
    )
    recordBatchLookupEntry(batch, keys, adopted, keys.hasSharedUrl)
    return !shouldBeDismissed
}

internal fun buildAdoptedPolledRow(
    existingEntry: EntryEntity,
    feed: FeedRow,
    candidate: ParsedFeedCandidateItem,
    cleanUrl: String,
    nowIso: String,
    shouldBeDismissed: Boolean,
    isStarred: Boolean,
): InboxItemRow {
    val hasCreators =
        existingEntry.creatorsJson.isNotBlank() && existingEntry.creatorsJson.trim() != "[]"
    val isUserEdited = isEntryUserEdited(existingEntry.metadataJson)
    val mergedMetadataJson =
        mergePolledMetadataJson(existingEntry.metadataJson, candidate, candidate.videoUrl)
    return buildNewPolledItemEntity(
            detId = existingEntry.id,
            feed = feed,
            candidate = candidate,
            cleanUrl = existingEntry.url?.takeIf { it.isNotBlank() } ?: cleanUrl,
            nowIso = existingEntry.createdAt.ifBlank { nowIso },
            dismissedOnBoard = shouldBeDismissed,
        )
        .copy(
            title =
                resolveMergedPolledTitle(
                    existingTitle = existingEntry.title,
                    candidateTitle = candidate.title.ifBlank { cleanUrl },
                    isUserEdited = isUserEdited,
                ),
            author = if (hasCreators) null else candidate.author,
            summary =
                existingEntry.summary?.takeIf { it.isNotBlank() }
                    ?: candidate.summary.takeIf { it.isNotBlank() }?.take(MAX_SQLITE_SUMMARY_CHARS),
            publishedAt =
                existingEntry.publishedAt?.takeIf { it.isNotBlank() } ?: candidate.publishedAt,
            thumbnailUrl =
                existingEntry.thumbnailUrl?.takeIf { it.isNotBlank() } ?: candidate.thumbnailUrl,
            isFavorite = isStarred,
            metadataJson = mergedMetadataJson,
        )
}

internal suspend fun persistBackfilledGuidIdents(
    dao: RocheDao,
    guidIdentifiers: List<EntryIdentifierEntity>,
    upsertedIds: Set<String>,
    markDirty: Boolean,
    nowIso: String,
    nodeId: String,
) {
    val uniqueGuids = guidIdentifiers.distinctBy { it.scheme to it.value }
    dao.insertEntryIdentifiersIgnore(uniqueGuids)
    for (ident in uniqueGuids) {
        if (
            ident.scheme == SCHEME_FEED_GUID &&
                dao.getEntryIdByIdentifier(SCHEME_FEED_GUID, ident.value) == ident.entryId
        ) {
            pruneStaleFallbackFeedGuidsInDao(dao, ident.entryId, ident.value)
        }
    }
    if (!markDirty) return
    val backfilledOnlyIds = uniqueGuids.map { it.entryId }.filter { it !in upsertedIds }.distinct()
    if (backfilledOnlyIds.isEmpty()) return
    dao.executeInTransaction {
        for (entryId in backfilledOnlyIds) {
            val existing = dao.getEntryById(entryId) ?: continue
            val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
            dao.upsertEntryPreservingMatchKey(
                existing.copy(updatedAt = nowIso, hlc = hlc, isLocalDirty = true)
            )
        }
    }
}

private suspend fun persistExtraFeedLinks(
    dao: RocheDao,
    feedId: String,
    extraLinks: List<PolledFeedExtraLink>,
    nowIso: String,
    markDirty: Boolean,
    nodeId: String,
) {
    dao.executeInTransaction {
        val hasFeedEntry = dao.getEntryById(feedId) != null
        for (link in extraLinks) {
            if (link.canonicalUrlKey.isNotEmpty()) {
                dao.insertEntryIdentifierIgnore(
                    EntryIdentifierEntity("url", link.canonicalUrlKey, link.entryId)
                )
            }
            link.arxivId
                ?.takeIf { it.isNotEmpty() }
                ?.let { arxiv ->
                    dao.insertEntryIdentifierIgnore(
                        EntryIdentifierEntity(SCHEME_ARXIV, arxiv, link.entryId)
                    )
                }
            if (hasFeedEntry && dao.hasCollectionMembership(feedId, link.entryId) == 0) {
                val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
                dao.upsertCollectionEntry(
                    CollectionEntryEntity(
                        collectionId = feedId,
                        entryId = link.entryId,
                        position = null,
                        addedAt = nowIso,
                        hlc = hlc,
                        isLocalDirty = markDirty,
                    )
                )
            }
        }
    }
}

private suspend fun mergeExistingPolledCandidate(
    dao: RocheDao,
    existing: InboxItemRow,
    feed: FeedRow,
    candidate: ParsedFeedCandidateItem,
    matchKey: String?,
): InboxItemRow {
    val isUserEdited = dao.getEntryById(existing.id)?.metadataJson?.let(::isEntryUserEdited) == true
    val merged = mergePolledCandidate(existing, feed, candidate, isUserEdited)
    if (!merged.inboxState.equals("none", ignoreCase = true)) {
        return merged
    }
    val isConsumed =
        dao.getConsumptionLogsForEntry(existing.id).any {
            it.status.equals("consumed", ignoreCase = true)
        }
    val dismissedOnBoard = matchKey?.let { dao.isUrlMatchKeyDismissedOnActiveBoard(it) } == true
    val shouldBeDismissed = isConsumed || dismissedOnBoard
    return merged.copy(
        status =
            if (shouldBeDismissed) {
                ItemStatus.ARCHIVED.wireValue
            } else {
                ItemStatus.UNREAD.wireValue
            },
        inboxState = if (shouldBeDismissed) INBOX_STATE_DISMISSED else INBOX_STATE_UNREAD,
        readAt = if (shouldBeDismissed) merged.readAt else null,
    )
}

internal fun buildNewPolledItemEntity(
    detId: String,
    feed: FeedRow,
    candidate: ParsedFeedCandidateItem,
    cleanUrl: String,
    nowIso: String,
    dismissedOnBoard: Boolean = false,
): InboxItemRow {
    val contentType =
        resolvePolledContentType(
            feed = feed,
            audioUrl = candidate.audioUrl,
            videoUrl = candidate.videoUrl,
            fallbackType = candidate.contentType,
        )
    val metadataJson = mergePolledMetadataJson("{}", candidate, candidate.videoUrl)
    return InboxItemRow(
        id = detId,
        feedId = feed.id,
        feedUrl = feed.url,
        feedTitle = feed.title,
        title = candidate.title.ifBlank { cleanUrl },
        url = cleanUrl,
        author = candidate.author,
        summary = candidate.summary.takeIf { it.isNotBlank() }?.take(MAX_SQLITE_SUMMARY_CHARS),
        contentText = null,
        contentHtml = candidate.contentHtml?.take(MAX_SQLITE_HTML_CHARS),
        contentType = contentType,
        status =
            if (dismissedOnBoard) {
                ItemStatus.ARCHIVED.wireValue
            } else {
                ItemStatus.UNREAD.wireValue
            },
        inboxState = if (dismissedOnBoard) INBOX_STATE_DISMISSED else INBOX_STATE_UNREAD,
        isFavorite = false,
        isCachedOffline = false,
        publishedAt = candidate.publishedAt,
        createdAt = nowIso,
        readProgress = 0.0,
        thumbnailMediaId = null,
        duration = candidate.duration,
        readAt = null,
        thumbnailUrl = candidate.thumbnailUrl,
        interactionUpdatedAt = null,
        audioUrl = candidate.audioUrl,
        videoUrl = candidate.videoUrl,
        metadataJson = metadataJson,
    )
}

internal fun mergePolledCandidate(
    existing: InboxItemRow,
    feed: FeedRow,
    candidate: ParsedFeedCandidateItem,
    isUserEdited: Boolean = false,
): InboxItemRow {
    val isPodcastFeed = feed.feedType.equals(FEED_TYPE_PODCAST, ignoreCase = true)
    val mergedAudioUrl =
        if (isPodcastFeed) {
            candidate.audioUrl?.takeIf { it.isNotBlank() } ?: existing.audioUrl
        } else {
            existing.audioUrl?.takeIf { it.isNotBlank() } ?: candidate.audioUrl
        }
    val mergedVideoUrl =
        if (isPodcastFeed) {
            candidate.videoUrl?.takeIf { it.isNotBlank() } ?: existing.videoUrl
        } else {
            existing.videoUrl?.takeIf { it.isNotBlank() } ?: candidate.videoUrl
        }
    val videoUrlRotated = isPodcastFeed && mergedVideoUrl != existing.videoUrl
    return existing.copy(
        feedId = existing.feedId ?: feed.id,
        feedUrl = existing.feedUrl ?: feed.url,
        feedTitle = resolveMergedFeedTitle(existing.feedTitle, feed),
        title = resolveMergedPolledTitle(existing.title, candidate.title, isUserEdited),
        url = resolveMergedPolledUrl(existing, mergedAudioUrl, mergedVideoUrl, isUserEdited),
        author = pickEditableField(existing.author, candidate.author, isUserEdited),
        publishedAt = pickEditableField(existing.publishedAt, candidate.publishedAt, isUserEdited),
        summary = pickMergedSummary(existing.summary, candidate.summary, isUserEdited),
        contentText =
            existing.contentText
                ?.takeIf { it.isNotBlank() && it != existing.summary }
                ?.take(MAX_SQLITE_TEXT_CHARS),
        contentHtml =
            pickRicherString(existing.contentHtml, candidate.contentHtml)
                ?.take(MAX_SQLITE_HTML_CHARS),
        thumbnailUrl = existing.thumbnailUrl?.takeIf { it.isNotBlank() } ?: candidate.thumbnailUrl,
        audioUrl = mergedAudioUrl,
        videoUrl = mergedVideoUrl,
        duration = resolveMergedDuration(existing.duration, candidate.duration),
        contentType =
            resolvePolledContentType(feed, mergedAudioUrl, mergedVideoUrl, existing.contentType),
        metadataJson =
            mergePolledMetadataJson(
                existingJson = existing.metadataJson,
                candidate = candidate,
                resolvedVideoUrl = mergedVideoUrl,
                replaceVideoUrl = videoUrlRotated,
            ),
    )
}

internal fun resolvePolledContentType(
    feed: FeedRow,
    audioUrl: String?,
    videoUrl: String?,
    fallbackType: String,
): String {
    val isPodcastFeed = feed.feedType.equals(FEED_TYPE_PODCAST, ignoreCase = true)
    return when {
        isPodcastFeed && !audioUrl.isNullOrBlank() -> CONTENT_TYPE_AUDIO
        isPodcastFeed && !videoUrl.isNullOrBlank() -> CONTENT_TYPE_VIDEO
        else -> fallbackType
    }
}

internal fun pickEditableField(
    existing: String?,
    candidate: String?,
    isUserEdited: Boolean,
): String? = if (isUserEdited) existing else existing?.takeIf { it.isNotBlank() } ?: candidate

internal fun pickMergedSummary(
    existing: String?,
    candidate: String,
    isUserEdited: Boolean,
): String? =
    if (isUserEdited) {
        existing
    } else {
        pickRicherString(existing, candidate)?.take(MAX_SQLITE_SUMMARY_CHARS)
    }

internal fun resolveMergedPolledTitle(
    existingTitle: String,
    candidateTitle: String,
    isUserEdited: Boolean,
): String {
    if (isUserEdited) return existingTitle
    val cleanCandidate = normalizeTitleText(candidateTitle)
    if (existingTitle.isBlank()) return cleanCandidate.ifEmpty { candidateTitle }
    val normExisting = normalizeTitleText(existingTitle)
    return when {
        shouldHealUnnormalizedTitle(existingTitle, cleanCandidate) -> cleanCandidate
        normExisting != existingTitle && normExisting.isNotEmpty() -> normExisting
        else -> existingTitle
    }
}

private fun resolveMergedFeedTitle(existingTitle: String, feed: FeedRow): String {
    val cleanedExisting = normalizePlainText(existingTitle)
    return cleanedExisting.takeIf {
        it.isNotEmpty() && it != DEFAULT_SAVED_HOST && !isPlaceholderFeedTitle(it, feed.url)
    } ?: normalizePlainText(feed.title).ifEmpty { feed.title }
}

private fun resolveMergedDuration(existingDuration: String?, candidateDuration: String?): String? =
    when {
        parseDurationToSecondsLong(existingDuration) != null -> existingDuration
        parseDurationToSecondsLong(candidateDuration) != null -> candidateDuration
        else -> existingDuration?.takeIf { it.isNotBlank() } ?: candidateDuration
    }
