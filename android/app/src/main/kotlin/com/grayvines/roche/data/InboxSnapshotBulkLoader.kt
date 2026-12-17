package com.grayvines.roche.data

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.data.local.FeedEntryLinkRow
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RawInboxPreviewRow
import com.grayvines.roche.data.local.RocheDao
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

private const val DEFAULT_SAVED_LINK_TITLE = "Saved Link"
private const val STATUS_ARCHIVED = "archived"
private const val STATUS_UNREAD = "unread"
private const val INBOX_STATE_DISMISSED = "dismissed"
private const val INBOX_STATE_NONE = "none"
private const val SINGLE_QUOTED_ARRAY_MIN_LEN = 4
private const val SINGLE_ITEM_START_INDEX = 2
private const val SINGLE_ITEM_END_OFFSET = 2

private val SYSTEM_EXCLUDED_FEED_IDS: Set<String> =
    setOf(STARRED_COLLECTION_ID, UP_NEXT_COLLECTION_ID, WANT_TO_READ_COLLECTION_ID)

private class FeedMembershipIndex(
    val bestFeedSourceByEntryId: Map<String, FeedEntryLinkRow>,
    val bestFeedIdSourceByEntryId: Map<String, FeedEntryLinkRow>,
    val bestLegacyFeedByEntryId: Map<String, FeedEntryLinkRow>,
    val feedShowsInInboxIds: Set<String>,
)

private class BulkPreviewLookups(
    val feedsById: Map<String, FeedRow>,
    val feedIndex: FeedMembershipIndex,
    val starredIds: Set<String>,
    val wantIds: Set<String>,
    val consumedIds: Set<String>,
    val hackerNewsByEntryId: Map<String, String>,
)

/**
 * Loads all live inbox preview items using zero correlated SQLite subqueries, assembling feed
 * metadata, membership flags, and author labels in memory from bulk covering-index reads.
 */
internal suspend fun loadBulkPreviewItems(
    dao: RocheDao,
    feeds: List<FeedRow>,
): List<InboxItemRow> {
    val rawRows = dao.getAllLiveRawPreviewRows()
    if (rawRows.isEmpty()) return emptyList()

    val feedsById = HashMap<String, FeedRow>(feeds.size)
    for (feed in feeds) {
        feedsById[feed.id] = feed
    }
    val feedIndex =
        buildFeedMembershipIndex(
            feedSourceLinks = dao.getAllFeedSourceMemberships(),
            legacyLinks = dao.getAllNonFeedSourceFeedLinks(),
            feedsById = feedsById,
        )
    val lookups =
        BulkPreviewLookups(
            feedsById = feedsById,
            feedIndex = feedIndex,
            starredIds = dao.getAllStarredEntryIds().toHashSet(),
            wantIds = dao.getAllWantEntryIds().toHashSet(),
            consumedIds = dao.getAllConsumedEntryIds().toHashSet(),
            hackerNewsByEntryId = loadHackerNewsMap(dao),
        )

    val result = ArrayList<InboxItemRow>(rawRows.size)
    for (raw in rawRows) {
        result.add(assemblePreviewRow(raw, lookups))
    }
    result.sortWith(compareByDescending<InboxItemRow> { it.publishedAt ?: it.createdAt })
    return result
}

private suspend fun loadHackerNewsMap(dao: RocheDao): Map<String, String> {
    val rows = dao.getAllHackerNewsIds()
    if (rows.isEmpty()) return emptyMap()
    val map = HashMap<String, String>(rows.size)
    for (row in rows) {
        map[row.entryId] = row.hackerNewsId
    }
    return map
}

private fun buildFeedMembershipIndex(
    feedSourceLinks: List<FeedEntryLinkRow>,
    legacyLinks: List<FeedEntryLinkRow>,
    feedsById: Map<String, FeedRow>,
): FeedMembershipIndex {
    val bestSource = indexEarliestFeedLinks(feedSourceLinks)
    var sawExcludedSystemFeed = false
    val showsInInbox = HashSet<String>()
    for (link in feedSourceLinks) {
        if (link.collectionId in SYSTEM_EXCLUDED_FEED_IDS) {
            sawExcludedSystemFeed = true
        }
        if (feedsById[link.collectionId]?.showInInbox == true) {
            showsInInbox.add(link.entryId)
        }
    }
    val bestFeedIdSource =
        if (sawExcludedSystemFeed) {
            indexEarliestFeedLinks(
                feedSourceLinks,
                excludedCollectionIds = SYSTEM_EXCLUDED_FEED_IDS,
            )
        } else {
            bestSource
        }
    return FeedMembershipIndex(
        bestFeedSourceByEntryId = bestSource,
        bestFeedIdSourceByEntryId = bestFeedIdSource,
        bestLegacyFeedByEntryId = indexEarliestFeedLinks(legacyLinks),
        feedShowsInInboxIds = showsInInbox,
    )
}

private fun indexEarliestFeedLinks(
    links: List<FeedEntryLinkRow>,
    excludedCollectionIds: Set<String> = emptySet(),
): Map<String, FeedEntryLinkRow> {
    if (links.isEmpty()) return emptyMap()
    val earliest = HashMap<String, FeedEntryLinkRow>(links.size)
    for (link in links) {
        if (link.collectionId !in excludedCollectionIds) {
            val prev = earliest[link.entryId]
            if (prev == null || isEarlierFeedLink(link, prev)) {
                earliest[link.entryId] = link
            }
        }
    }
    return earliest
}

private fun isEarlierFeedLink(candidate: FeedEntryLinkRow, current: FeedEntryLinkRow): Boolean {
    val cmp = candidate.addedAt.compareTo(current.addedAt)
    return if (cmp != 0) cmp < 0 else candidate.collectionId < current.collectionId
}

private fun resolveFeedId(entryId: String, index: FeedMembershipIndex): String? {
    val sourceLink = index.bestFeedIdSourceByEntryId[entryId]
    val legacyLink = index.bestLegacyFeedByEntryId[entryId]
    return when {
        sourceLink == null -> legacyLink?.collectionId
        legacyLink == null -> sourceLink.collectionId
        isEarlierFeedLink(legacyLink, sourceLink) -> legacyLink.collectionId
        else -> sourceLink.collectionId
    }
}

private fun assemblePreviewRow(
    raw: RawInboxPreviewRow,
    lookups: BulkPreviewLookups,
): InboxItemRow {
    val sourceLink = lookups.feedIndex.bestFeedSourceByEntryId[raw.id]
    val feed = sourceLink?.let { lookups.feedsById[it.collectionId] }
    val feedId = resolveFeedId(raw.id, lookups.feedIndex)
    val feedTitle =
        feed?.title ?: raw.fallbackFeedTitle?.takeIf { it.isNotEmpty() } ?: DEFAULT_SAVED_LINK_TITLE
    val status = resolvePreviewStatus(raw, lookups.wantIds)
    return InboxItemRow(
        id = raw.id,
        feedId = feedId,
        feedTitle = feedTitle,
        title = raw.title,
        url = raw.url,
        author = formatCreatorsAuthorFast(raw.creatorsJson),
        summary = raw.summary,
        contentText = raw.contentText,
        contentHtml = raw.contentHtml,
        contentType = raw.contentType,
        status = status,
        isFavorite = raw.id in lookups.starredIds,
        isCachedOffline = raw.isCachedOffline,
        publishedAt = raw.publishedAt,
        createdAt = raw.createdAt,
        readProgress = raw.readProgress,
        thumbnailMediaId = raw.thumbnailMediaId,
        duration = raw.duration,
        readAt = raw.readAt,
        thumbnailUrl = raw.thumbnailUrl,
        feedUrl = feed?.url,
        interactionUpdatedAt = raw.interactionUpdatedAt,
        audioUrl = raw.audioUrl,
        videoUrl = raw.videoUrl,
        inboxState = raw.inboxState,
        entryKind = raw.entryKind,
        isFinished = raw.id in lookups.consumedIds,
        metadataJson = raw.metadataJson,
        hackerNewsId = lookups.hackerNewsByEntryId[raw.id],
        releaseYear = raw.releaseYear,
        feedThumbnailUrl = feed?.thumbnailUrl?.takeIf { it.isNotEmpty() },
        feedSiteUrl = feed?.siteUrl?.takeIf { it.isNotEmpty() },
        feedShowsInInbox = raw.id in lookups.feedIndex.feedShowsInInboxIds,
    )
}

private fun resolvePreviewStatus(raw: RawInboxPreviewRow, wantIds: Set<String>): String {
    val isReadOutsideWant =
        raw.inboxState == INBOX_STATE_NONE && raw.readAt != null && raw.id !in wantIds
    return if (raw.inboxState == INBOX_STATE_DISMISSED || isReadOutsideWant) {
        STATUS_ARCHIVED
    } else {
        STATUS_UNREAD
    }
}

internal fun formatCreatorsAuthorFast(rawJson: String): String? =
    if (rawJson.isEmpty() || rawJson == "[]") {
        null
    } else {
        extractUnescapedSingleJsonString(rawJson) ?: joinJsonArrayPrimitives(rawJson)
    }

private fun joinJsonArrayPrimitives(rawJson: String): String? {
    val arr =
        if (containsUnescapedControlCharInString(rawJson)) {
            null
        } else {
            runCatching { Json.parseToJsonElement(rawJson) as? JsonArray }.getOrNull()
        } ?: return null
    val joined = StringBuilder()
    var hasAny = false
    for (element in arr) {
        val text = (element as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
        if (text != null) {
            if (hasAny) joined.append(", ")
            joined.append(text)
            hasAny = true
        }
    }
    return if (hasAny) joined.toString() else null
}

private fun containsUnescapedControlCharInString(rawJson: String): Boolean {
    var inString = false
    var escaped = false
    for (ch in rawJson) {
        when {
            escaped -> escaped = false
            inString && ch == '\\' -> escaped = true
            inString && ch < ' ' -> return true
            ch == '"' -> inString = !inString
        }
    }
    return false
}

private fun extractUnescapedSingleJsonString(rawJson: String): String? {
    val len = rawJson.length
    if (len < SINGLE_QUOTED_ARRAY_MIN_LEN) return null
    val isSingleQuotedArray =
        rawJson[0] == '[' &&
            rawJson[1] == '"' &&
            rawJson[len - 1] == ']' &&
            rawJson[len - SINGLE_ITEM_END_OFFSET] == '"'
    if (!isSingleQuotedArray) return null
    val endIdx = len - SINGLE_ITEM_END_OFFSET
    for (i in SINGLE_ITEM_START_INDEX until endIdx) {
        val ch = rawJson[i]
        if (ch == '"' || ch == '\\' || ch < ' ') return null
    }
    return rawJson.substring(SINGLE_ITEM_START_INDEX, endIdx)
}
