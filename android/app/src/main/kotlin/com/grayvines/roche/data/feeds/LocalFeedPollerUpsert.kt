package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.DEFAULT_SAVED_HOST
import com.grayvines.roche.core.SCHEME_ARXIV
import com.grayvines.roche.core.SCHEME_FEED_GUID
import com.grayvines.roche.core.STARRED_COLLECTION_ID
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
import com.grayvines.roche.data.boards.resolveDedupEntryIdInDao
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
import java.util.UUID

private const val CONTENT_TYPE_AUDIO = "audio"
private const val CONTENT_TYPE_VIDEO = "video"
private const val INBOX_STATE_DISMISSED = "dismissed"
private const val INBOX_STATE_UNREAD = "unread"

private data class PolledFeedExtraLink(
    val entryId: String,
    val canonicalUrlKey: String,
    val arxivId: String?,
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

    private fun recordGuid(guidValue: String?, row: InboxItemRow) {
        if (guidValue != null) {
            byGuid[guidValue] = row
            guidsByEntryId.getOrPut(row.id) { HashSet() }.add(guidValue)
        }
    }
}

internal data class PolledUpsertResult(
    val newCount: Int,
    val insertedVideoItems: List<InboxItemRow>,
    val insertedArticleItems: List<InboxItemRow> = emptyList(),
    val mutated: Boolean = false,
    val fetchFullContent: Boolean = false,
    val effectiveFeed: FeedRow? = null,
    val canAutoDiscoverFavicon: Boolean = false,
)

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
    val insertedPodcastItems: MutableList<InboxItemRow> = ArrayList(),
    val extraLinks: MutableList<PolledFeedExtraLink> = ArrayList(),
    val guidIdentifiers: MutableList<EntryIdentifierEntity> = ArrayList(),
)

internal suspend fun upsertPolledFeedItems(
    dao: RocheDao,
    feed: FeedRow,
    candidates: List<ParsedFeedCandidateItem>,
    nowIso: String,
    markDirty: Boolean,
    nodeId: String,
    isFirstPoll: Boolean = false,
): Int =
    upsertPolledFeedBatch(
            dao = dao,
            feed = feed,
            candidates = candidates,
            nowIso = nowIso,
            markDirty = markDirty,
            nodeId = nodeId,
            isFirstPoll = isFirstPoll,
        )
        .newCount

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
    val tombstones =
        dao.getAllTombstones()
            .filter { it.entityType.equals("item", ignoreCase = true) }
            .mapTo(HashSet()) { it.naturalKey }
    val batch = PolledUpsertBatch(PolledFeedLookupIndex(existingItems))
    var newCount = 0

    for (candidate in candidates) {
        if (shouldSkipShortCandidate(feed, candidate)) continue
        val cleanUrl = candidate.url.trim()
        if (cleanUrl.isNotBlank() && itemNaturalKey(feed.url, cleanUrl) !in tombstones) {
            val countedNew =
                processSinglePolledCandidate(
                    dao = dao,
                    feed = feed,
                    candidate = candidate,
                    cleanUrl = cleanUrl,
                    nowIso = nowIso,
                    batch = batch,
                )
            if (countedNew) newCount++
        }
    }
    val autoQueued =
        persistPolledBatchSideEffects(
            dao = dao,
            feed = feed,
            batch = batch,
            nowIso = nowIso,
            markDirty = markDirty,
            nodeId = nodeId,
            isFirstPoll = isFirstPoll,
        )
    val mutated =
        batch.toUpsert.isNotEmpty() ||
            batch.extraLinks.isNotEmpty() ||
            batch.guidIdentifiers.isNotEmpty() ||
            autoQueued
    return PolledUpsertResult(
        newCount = newCount,
        insertedVideoItems = batch.insertedVideoItems,
        insertedArticleItems = batch.insertedArticleItems,
        mutated = mutated,
        fetchFullContent = feed.fetchFullContent && feed.feedType.equals("rss", ignoreCase = true),
        effectiveFeed = feed,
    )
}

private suspend fun persistPolledBatchSideEffects(
    dao: RocheDao,
    feed: FeedRow,
    batch: PolledUpsertBatch,
    nowIso: String,
    markDirty: Boolean,
    nodeId: String,
    isFirstPoll: Boolean,
): Boolean {
    if (batch.toUpsert.isNotEmpty()) {
        dao.upsertItems(batch.toUpsert, markDirty = markDirty, nodeId = nodeId)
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
    return applyNewPodcastActionInTx(
        dao = dao,
        feed = feed,
        newlyInsertedPodcastItems = batch.insertedPodcastItems,
        isFirstPoll = isFirstPoll,
        nodeId = nodeId,
    )
}

private suspend fun processSinglePolledCandidate(
    dao: RocheDao,
    feed: FeedRow,
    candidate: ParsedFeedCandidateItem,
    cleanUrl: String,
    nowIso: String,
    batch: PolledUpsertBatch,
): Boolean {
    val canonicalUrlKey = canonicalizeSyncUrl(cleanUrl)
    val arxivId = extractArxivIdentifier(cleanUrl)
    val matchKey = canonicalizeUrlMatchKey(cleanUrl)
    val detId = deterministicItemId(feed.url, cleanUrl)
    val guidValue = feedGuidIdentifierValue(feed.id, candidate.guid)
    val (existingItem, catalogOnly) =
        resolveExistingPolledTarget(
            dao,
            batch,
            feed.id,
            guidValue,
            cleanUrl,
            canonicalUrlKey,
            detId,
            matchKey,
        )
    return when {
        existingItem != null ->
            updateExistingPolledItem(
                dao,
                existingItem,
                feed,
                candidate,
                canonicalUrlKey,
                arxivId,
                matchKey,
                guidValue,
                batch,
            )
        catalogOnly != null ->
            adoptCatalogOnlyEntry(
                dao,
                catalogOnly,
                feed,
                candidate,
                cleanUrl,
                canonicalUrlKey,
                arxivId,
                matchKey,
                guidValue,
                nowIso,
                batch,
            )
        else ->
            insertNewPolledItem(
                dao,
                detId,
                feed,
                candidate,
                cleanUrl,
                canonicalUrlKey,
                matchKey,
                guidValue,
                nowIso,
                batch,
            )
    }
}

private suspend fun resolveExistingPolledTarget(
    dao: RocheDao,
    batch: PolledUpsertBatch,
    feedId: String,
    guidValue: String?,
    cleanUrl: String,
    canonicalUrlKey: String,
    detId: String,
    matchKey: String?,
): Pair<InboxItemRow?, EntryEntity?> {
    val guidTarget = guidValue?.let { resolveGuidMatchedTarget(dao, batch, it) }
    if (guidTarget != null) return guidTarget
    val localExisting = batch.lookup.findLocal(canonicalUrlKey, detId, matchKey)
    val dedupId = if (localExisting == null) resolveDedupEntryIdInDao(dao, cleanUrl) else null
    val existingItem = localExisting ?: dedupId?.let { dao.getItemById(it) }
    val catalogOnly = if (existingItem == null) dedupId?.let { dao.getEntryById(it) } else null
    val candidateId = existingItem?.id ?: catalogOnly?.id
    val conflicts =
        candidateId != null &&
            hasConflictingPolledFeedGuid(dao, batch, candidateId, feedId, guidValue)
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
    dao.getIdentifiersForEntry(entryId)
        .filter { it.scheme.equals(SCHEME_FEED_GUID, ignoreCase = true) }
        .forEach { combined.add(it.value) }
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
    detId: String,
    feed: FeedRow,
    candidate: ParsedFeedCandidateItem,
    cleanUrl: String,
    canonicalUrlKey: String,
    matchKey: String?,
    guidValue: String?,
    nowIso: String,
    batch: PolledUpsertBatch,
): Boolean {
    if (shouldSkipPodcastCandidate(feed, candidate)) return false
    val (targetId, usedGuidFallbackId) =
        resolveNewPolledEntryId(dao, batch, detId, feed.url, candidate.guid)
    val dismissedOnBoard = matchKey?.let { dao.isUrlMatchKeyDismissedOnActiveBoard(it) } == true
    val created =
        buildNewPolledItemEntity(
            detId = targetId,
            feed = feed,
            candidate = candidate,
            cleanUrl = cleanUrl,
            nowIso = nowIso,
            dismissedOnBoard = dismissedOnBoard,
        )
    batch.toUpsert.add(created)
    if (guidValue != null) {
        batch.guidIdentifiers.add(EntryIdentifierEntity(SCHEME_FEED_GUID, guidValue, created.id))
    }
    if (created.duration.isNullOrBlank() && extractYoutubeVideoId(created.url) != null) {
        batch.insertedVideoItems.add(created)
    }
    if (!dismissedOnBoard && created.contentType.equals("article", ignoreCase = true)) {
        batch.insertedArticleItems.add(created)
    }
    if (!dismissedOnBoard && isPlayableNewPodcastRow(feed, created)) {
        batch.insertedPodcastItems.add(created)
    }
    if (usedGuidFallbackId) {
        batch.lookup.putGuidOnly(guidValue, created)
    } else {
        batch.lookup.put(canonicalUrlKey, matchKey, guidValue, created)
    }
    return !dismissedOnBoard
}

private suspend fun resolveNewPolledEntryId(
    dao: RocheDao,
    batch: PolledUpsertBatch,
    detId: String,
    feedUrl: String,
    rawGuid: String?,
): Pair<String, Boolean> {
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
            UUID.randomUUID().toString()
        }
    return resolved to true
}

private suspend fun updateExistingPolledItem(
    dao: RocheDao,
    existingItem: InboxItemRow,
    feed: FeedRow,
    candidate: ParsedFeedCandidateItem,
    canonicalUrlKey: String,
    arxivId: String?,
    matchKey: String?,
    guidValue: String?,
    batch: PolledUpsertBatch,
): Boolean {
    val hadNoEntryState = dao.getEntryStateById(existingItem.id) == null
    val merged = mergeExistingPolledCandidate(dao, existingItem, feed, candidate, matchKey)
    if (merged != existingItem || hadNoEntryState) batch.toUpsert.add(merged)
    if (guidValue != null && dao.getEntryIdByIdentifier(SCHEME_FEED_GUID, guidValue) == null) {
        batch.guidIdentifiers.add(
            EntryIdentifierEntity(SCHEME_FEED_GUID, guidValue, existingItem.id)
        )
    }
    val needsExtraLink =
        existingItem.feedId != feed.id || canonicalizeSyncUrl(existingItem.url) != canonicalUrlKey
    if (needsExtraLink) {
        batch.extraLinks.add(PolledFeedExtraLink(existingItem.id, canonicalUrlKey, arxivId))
    }
    batch.lookup.put(canonicalUrlKey, matchKey, guidValue, merged)
    return hadNoEntryState && merged.inboxState == INBOX_STATE_UNREAD
}

private suspend fun adoptCatalogOnlyEntry(
    dao: RocheDao,
    existingEntry: EntryEntity,
    feed: FeedRow,
    candidate: ParsedFeedCandidateItem,
    cleanUrl: String,
    canonicalUrlKey: String,
    arxivId: String?,
    matchKey: String?,
    guidValue: String?,
    nowIso: String,
    batch: PolledUpsertBatch,
): Boolean {
    val isConsumed =
        dao.getConsumptionLogsForEntry(existingEntry.id).any {
            it.status.equals("consumed", ignoreCase = true)
        }
    val dismissedOnBoard = matchKey?.let { dao.isUrlMatchKeyDismissedOnActiveBoard(it) } == true
    val shouldBeDismissed = isConsumed || dismissedOnBoard
    val isStarred = dao.hasCollectionMembership(STARRED_COLLECTION_ID, existingEntry.id) > 0
    val adopted =
        buildAdoptedPolledRow(
            existingEntry = existingEntry,
            feed = feed,
            candidate = candidate,
            cleanUrl = cleanUrl,
            nowIso = nowIso,
            shouldBeDismissed = shouldBeDismissed,
            isStarred = isStarred,
        )
    batch.toUpsert.add(adopted)
    if (guidValue != null) {
        batch.guidIdentifiers.add(
            EntryIdentifierEntity(SCHEME_FEED_GUID, guidValue, existingEntry.id)
        )
    }
    if (adopted.duration.isNullOrBlank() && extractYoutubeVideoId(adopted.url) != null) {
        batch.insertedVideoItems.add(adopted)
    }
    if (!shouldBeDismissed && adopted.contentType.equals("article", ignoreCase = true)) {
        batch.insertedArticleItems.add(adopted)
    }
    batch.extraLinks.add(PolledFeedExtraLink(existingEntry.id, canonicalUrlKey, arxivId))
    batch.lookup.put(canonicalUrlKey, matchKey, guidValue, adopted)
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
    if (!markDirty) return
    val backfilledOnlyIds = uniqueGuids.map { it.entryId }.filter { it !in upsertedIds }.distinct()
    if (backfilledOnlyIds.isEmpty()) return
    dao.executeInTransaction {
        for (entryId in backfilledOnlyIds) {
            val existing = dao.getEntryById(entryId) ?: continue
            val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
            dao.upsertEntry(existing.copy(updatedAt = nowIso, hlc = hlc, isLocalDirty = true))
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
