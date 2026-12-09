package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.DEFAULT_SAVED_HOST
import com.grayvines.roche.core.SCHEME_ARXIV
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.canonicalizeUrlMatchKey
import com.grayvines.roche.core.deterministicItemId
import com.grayvines.roche.core.extractArxivIdentifier
import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.isEntryUserEdited
import com.grayvines.roche.core.isPlaceholderFeedTitle
import com.grayvines.roche.core.isYoutubeUrl
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.core.parseDurationToSecondsLong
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
import com.grayvines.roche.data.local.upsertItems
import com.grayvines.roche.model.ItemStatus

private const val CONTENT_TYPE_AUDIO = "audio"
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

    fun findLocal(canonicalUrlKey: String, detId: String, matchKey: String?): InboxItemRow? =
        byNaturalUrl[canonicalUrlKey] ?: byId[detId] ?: matchKey?.let { byMatchKey[it] }

    fun put(canonicalUrlKey: String, matchKey: String?, row: InboxItemRow) {
        byNaturalUrl[canonicalUrlKey] = row
        byId[row.id] = row
        if (matchKey != null) byMatchKey[matchKey] = row
    }
}

internal data class PolledUpsertResult(
    val newCount: Int,
    val insertedVideoItems: List<InboxItemRow>,
    val insertedArticleItems: List<InboxItemRow> = emptyList(),
    val mutated: Boolean = false,
    val fetchFullContent: Boolean = false,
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
    val extraLinks: MutableList<PolledFeedExtraLink> = ArrayList(),
)

@Suppress("LongParameterList")
internal suspend fun upsertPolledFeedItems(
    dao: RocheDao,
    feed: FeedRow,
    candidates: List<ParsedFeedCandidateItem>,
    nowIso: String,
    markDirty: Boolean,
    nodeId: String,
): Int =
    upsertPolledFeedBatch(
            dao = dao,
            feed = feed,
            candidates = candidates,
            nowIso = nowIso,
            markDirty = markDirty,
            nodeId = nodeId,
        )
        .newCount

@Suppress("LongParameterList")
internal suspend fun upsertPolledFeedBatch(
    dao: RocheDao,
    feed: FeedRow,
    candidates: List<ParsedFeedCandidateItem>,
    nowIso: String,
    markDirty: Boolean,
    nodeId: String,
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
    if (batch.toUpsert.isNotEmpty()) {
        dao.upsertItems(batch.toUpsert, markDirty = markDirty, nodeId = nodeId)
    }
    if (batch.extraLinks.isNotEmpty()) {
        persistExtraFeedLinks(dao, feed.id, batch.extraLinks, nowIso, markDirty, nodeId)
    }
    val mutated = batch.toUpsert.isNotEmpty() || batch.extraLinks.isNotEmpty()
    return PolledUpsertResult(
        newCount = newCount,
        insertedVideoItems = batch.insertedVideoItems,
        insertedArticleItems = batch.insertedArticleItems,
        mutated = mutated,
        fetchFullContent = feed.fetchFullContent && feed.feedType.equals("rss", ignoreCase = true),
    )
}

@Suppress("LongParameterList")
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

    val localExisting = batch.lookup.findLocal(canonicalUrlKey, detId, matchKey)
    val dedupId = if (localExisting == null) resolveDedupEntryIdInDao(dao, cleanUrl) else null
    val existingItem = localExisting ?: dedupId?.let { dao.getItemById(it) }
    val catalogOnly = if (existingItem == null) dedupId?.let { dao.getEntryById(it) } else null

    return when {
        existingItem != null -> {
            updateExistingPolledItem(
                dao = dao,
                existingItem = existingItem,
                feed = feed,
                candidate = candidate,
                canonicalUrlKey = canonicalUrlKey,
                arxivId = arxivId,
                matchKey = matchKey,
                batch = batch,
            )
        }
        catalogOnly != null -> {
            adoptCatalogOnlyEntry(
                dao = dao,
                existingEntry = catalogOnly,
                feed = feed,
                candidate = candidate,
                cleanUrl = cleanUrl,
                canonicalUrlKey = canonicalUrlKey,
                arxivId = arxivId,
                matchKey = matchKey,
                nowIso = nowIso,
                batch = batch,
            )
        }
        else -> {
            val dismissedOnBoard =
                matchKey?.let { dao.isUrlMatchKeyDismissedOnActiveBoard(it) } == true
            val created =
                buildNewPolledItemEntity(
                    detId = detId,
                    feed = feed,
                    candidate = candidate,
                    cleanUrl = cleanUrl,
                    nowIso = nowIso,
                    dismissedOnBoard = dismissedOnBoard,
                )
            batch.toUpsert.add(created)
            if (created.duration.isNullOrBlank() && extractYoutubeVideoId(created.url) != null) {
                batch.insertedVideoItems.add(created)
            }
            if (!dismissedOnBoard && created.contentType.equals("article", ignoreCase = true)) {
                batch.insertedArticleItems.add(created)
            }
            batch.lookup.put(canonicalUrlKey, matchKey, created)
            !dismissedOnBoard
        }
    }
}

@Suppress("LongParameterList")
private suspend fun updateExistingPolledItem(
    dao: RocheDao,
    existingItem: InboxItemRow,
    feed: FeedRow,
    candidate: ParsedFeedCandidateItem,
    canonicalUrlKey: String,
    arxivId: String?,
    matchKey: String?,
    batch: PolledUpsertBatch,
): Boolean {
    val hadNoEntryState = dao.getEntryStateById(existingItem.id) == null
    val merged = mergeExistingPolledCandidate(dao, existingItem, feed, candidate, matchKey)
    if (merged != existingItem || hadNoEntryState) batch.toUpsert.add(merged)
    val needsExtraLink =
        existingItem.feedId != feed.id || canonicalizeSyncUrl(existingItem.url) != canonicalUrlKey
    if (needsExtraLink) {
        batch.extraLinks.add(PolledFeedExtraLink(existingItem.id, canonicalUrlKey, arxivId))
    }
    batch.lookup.put(canonicalUrlKey, matchKey, merged)
    return hadNoEntryState && merged.inboxState == INBOX_STATE_UNREAD
}

@Suppress("LongParameterList")
private suspend fun adoptCatalogOnlyEntry(
    dao: RocheDao,
    existingEntry: EntryEntity,
    feed: FeedRow,
    candidate: ParsedFeedCandidateItem,
    cleanUrl: String,
    canonicalUrlKey: String,
    arxivId: String?,
    matchKey: String?,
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
    val hasCreators =
        existingEntry.creatorsJson.isNotBlank() && existingEntry.creatorsJson.trim() != "[]"
    val adopted =
        buildNewPolledItemEntity(
                detId = existingEntry.id,
                feed = feed,
                candidate = candidate,
                cleanUrl = existingEntry.url?.takeIf { it.isNotBlank() } ?: cleanUrl,
                nowIso = existingEntry.createdAt.ifBlank { nowIso },
                dismissedOnBoard = shouldBeDismissed,
            )
            .copy(
                title = existingEntry.title.ifBlank { candidate.title.ifBlank { cleanUrl } },
                author = if (hasCreators) null else candidate.author,
                summary =
                    existingEntry.summary?.takeIf { it.isNotBlank() }
                        ?: candidate.summary
                            .takeIf { it.isNotBlank() }
                            ?.take(MAX_SQLITE_SUMMARY_CHARS),
                publishedAt =
                    existingEntry.publishedAt?.takeIf { it.isNotBlank() } ?: candidate.publishedAt,
                thumbnailUrl =
                    existingEntry.thumbnailUrl?.takeIf { it.isNotBlank() }
                        ?: candidate.thumbnailUrl,
                isFavorite = isStarred,
            )
    batch.toUpsert.add(adopted)
    if (adopted.duration.isNullOrBlank() && extractYoutubeVideoId(adopted.url) != null) {
        batch.insertedVideoItems.add(adopted)
    }
    if (!shouldBeDismissed && adopted.contentType.equals("article", ignoreCase = true)) {
        batch.insertedArticleItems.add(adopted)
    }
    batch.extraLinks.add(PolledFeedExtraLink(existingEntry.id, canonicalUrlKey, arxivId))
    batch.lookup.put(canonicalUrlKey, matchKey, adopted)
    return !shouldBeDismissed
}

@Suppress("LongParameterList")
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

@Suppress("LongParameterList")
private fun buildNewPolledItemEntity(
    detId: String,
    feed: FeedRow,
    candidate: ParsedFeedCandidateItem,
    cleanUrl: String,
    nowIso: String,
    dismissedOnBoard: Boolean = false,
): InboxItemRow =
    InboxItemRow(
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
        contentType =
            if (
                feed.feedType.equals(FEED_TYPE_PODCAST, ignoreCase = true) &&
                    !candidate.audioUrl.isNullOrBlank()
            ) {
                CONTENT_TYPE_AUDIO
            } else {
                candidate.contentType
            },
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
    )

private fun mergePolledCandidate(
    existing: InboxItemRow,
    feed: FeedRow,
    candidate: ParsedFeedCandidateItem,
    isUserEdited: Boolean = false,
): InboxItemRow {
    val richerSummary =
        if (isUserEdited) {
            existing.summary
        } else {
            pickRicherString(existing.summary, candidate.summary)?.take(MAX_SQLITE_SUMMARY_CHARS)
        }
    val richerText =
        existing.contentText
            ?.takeIf { it.isNotBlank() && it != existing.summary }
            ?.take(MAX_SQLITE_TEXT_CHARS)
    val richerHtml =
        pickRicherString(existing.contentHtml, candidate.contentHtml)?.take(MAX_SQLITE_HTML_CHARS)
    val mergedAudioUrl = existing.audioUrl?.takeIf { it.isNotBlank() } ?: candidate.audioUrl
    val isPodcastFeed = feed.feedType.equals(FEED_TYPE_PODCAST, ignoreCase = true)
    val mergedContentType =
        if (isPodcastFeed && !mergedAudioUrl.isNullOrBlank()) {
            CONTENT_TYPE_AUDIO
        } else {
            existing.contentType
        }
    return existing.copy(
        feedId = existing.feedId ?: feed.id,
        feedUrl = existing.feedUrl ?: feed.url,
        feedTitle = resolveMergedFeedTitle(existing.feedTitle, feed),
        title = if (isUserEdited) existing.title else existing.title.ifBlank { candidate.title },
        author =
            if (isUserEdited) {
                existing.author
            } else {
                existing.author?.takeIf { it.isNotBlank() } ?: candidate.author
            },
        publishedAt =
            if (isUserEdited) {
                existing.publishedAt
            } else {
                existing.publishedAt?.takeIf { it.isNotBlank() } ?: candidate.publishedAt
            },
        summary = richerSummary,
        contentText = richerText,
        contentHtml = richerHtml,
        thumbnailUrl = existing.thumbnailUrl?.takeIf { it.isNotBlank() } ?: candidate.thumbnailUrl,
        audioUrl = mergedAudioUrl,
        duration = resolveMergedDuration(existing.duration, candidate.duration),
        contentType = mergedContentType,
    )
}

private fun resolveMergedFeedTitle(existingTitle: String, feed: FeedRow): String =
    existingTitle.takeIf {
        it.isNotBlank() && it != DEFAULT_SAVED_HOST && !isPlaceholderFeedTitle(it, feed.url)
    } ?: feed.title

private fun resolveMergedDuration(existingDuration: String?, candidateDuration: String?): String? =
    when {
        parseDurationToSecondsLong(existingDuration) != null -> existingDuration
        parseDurationToSecondsLong(candidateDuration) != null -> candidateDuration
        else -> existingDuration?.takeIf { it.isNotBlank() } ?: candidateDuration
    }
