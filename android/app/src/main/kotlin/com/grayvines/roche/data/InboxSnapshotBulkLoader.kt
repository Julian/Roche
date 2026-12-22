package com.grayvines.roche.data

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.data.local.EntrySimulcastProjectionRow
import com.grayvines.roche.data.local.FeedEntryLinkRow
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RawInboxPreviewRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

private const val DEFAULT_SAVED_LINK_TITLE = "Saved Link"
private const val EMPTY_METADATA_JSON = "{}"
private const val STATUS_ARCHIVED = "archived"
private const val STATUS_UNREAD = "unread"
private const val INBOX_STATE_DISMISSED = "dismissed"
private const val INBOX_STATE_NONE = "none"
private const val INBOX_STATE_DELETED = "deleted"
private const val SINGLE_QUOTED_ARRAY_MIN_LEN = 4
private const val SINGLE_ITEM_START_INDEX = 2
private const val SINGLE_ITEM_END_OFFSET = 2
private const val HASH_LOAD_FACTOR_NUMERATOR = 4
private const val HASH_LOAD_FACTOR_DENOMINATOR = 3
private const val MAX_AUTHOR_INTERN_POOL_SIZE = 4_096

private val SYSTEM_EXCLUDED_FEED_IDS: Set<String> =
    setOf(STARRED_COLLECTION_ID, UP_NEXT_COLLECTION_ID, WANT_TO_READ_COLLECTION_ID)

private val CANONICAL_CONTENT_TYPES: Map<String, String> =
    (ContentType.entries.map { it.wireValue } + listOf("paper", "podcast")).associateWith { it }

private val CANONICAL_INBOX_STATES: Map<String, String> =
    listOf(STATUS_UNREAD, INBOX_STATE_DISMISSED, INBOX_STATE_NONE, INBOX_STATE_DELETED)
        .associateWith { it }

private val CANONICAL_ENTRY_KINDS: Map<String, String> =
    EntryKind.entries.associate { it.wireValue to it.wireValue }

internal class FeedSourceIndex(
    val bestSource: Map<String, FeedEntryLinkRow>,
    val bestFeedIdSource: Map<String, FeedEntryLinkRow>,
    val feedShowsInInboxIds: Set<String>,
)

internal class FeedMembershipIndex(
    val primaryFeedByEntryId: Map<String, FeedRow>,
    val feedIdOverridesByEntryId: Map<String, String?>,
    val feedShowsInInboxIds: Set<String>,
)

internal class BulkPreviewLookups(
    val feedIndex: FeedMembershipIndex,
    val starredIds: Set<String>,
    val wantIds: Set<String>,
    val consumedIds: Set<String>,
    val hackerNewsByEntryId: Map<String, String>,
    val simulcastByEntryId: Map<String, EntrySimulcastProjectionRow> = emptyMap(),
)

/**
 * Loads all live inbox preview items using zero correlated SQLite subqueries, assembling feed
 * metadata, membership flags, and author labels in memory from bulk covering-index reads.
 */
internal suspend fun loadBulkPreviewItems(
    dao: RocheDao,
    feeds: List<FeedRow>,
): List<InboxItemRow> {
    // Load compact membership/flag indexes FIRST so intermediate link lists become GC-eligible
    // before the bulk raw preview rows are materialized from SQLite.
    val lookups = loadBulkPreviewLookups(dao, feeds)
    val rawRows = dao.getAllLiveRawPreviewRows()
    if (rawRows.isEmpty()) return emptyList()
    return convertRawRowsToPreviewItems(rawRows, lookups)
}

private suspend fun loadBulkPreviewLookups(
    dao: RocheDao,
    feeds: List<FeedRow>,
): BulkPreviewLookups {
    val feedsById = HashMap<String, FeedRow>(hashCollectionCapacity(feeds.size))
    for (feed in feeds) {
        feedsById[feed.id] = feed
    }
    return BulkPreviewLookups(
        feedIndex = buildFeedMembershipIndex(dao, feedsById),
        starredIds = dao.getAllStarredEntryIds().toHashSet(),
        wantIds = dao.getAllWantEntryIds().toHashSet(),
        consumedIds = dao.getAllConsumedEntryIds().toHashSet(),
        hackerNewsByEntryId = loadHackerNewsMap(dao),
        simulcastByEntryId = loadSimulcastProjectionMap(dao),
    )
}

private suspend fun loadSimulcastProjectionMap(
    dao: RocheDao
): Map<String, EntrySimulcastProjectionRow> {
    val rows = dao.getAllEntrySimulcastProjections()
    if (rows.isEmpty()) return emptyMap()
    val map = HashMap<String, EntrySimulcastProjectionRow>(hashCollectionCapacity(rows.size))
    for (row in rows) {
        map[row.entryId] = row
    }
    return map
}

private fun convertRawRowsToPreviewItems(
    rawRows: List<RawInboxPreviewRow>,
    lookups: BulkPreviewLookups,
): ArrayList<InboxItemRow> {
    val authorPool = HashMap<String, String>()
    val result = ArrayList<InboxItemRow>(rawRows.size)
    val typedRows = rawRows
    if (rawRows is ArrayList<*>) {
        // Drain from the tail in O(1) so processed RawInboxPreviewRow wrappers become GC-eligible
        // while InboxItemRow instances are allocated.
        for (i in typedRows.lastIndex downTo 0) {
            val raw = typedRows[i]
            rawRows.removeAt(i)
            result.add(assemblePreviewRow(raw, lookups, authorPool))
        }
    } else {
        for (raw in rawRows) {
            result.add(assemblePreviewRow(raw, lookups, authorPool))
        }
    }
    result.sortWith(
        compareByDescending<InboxItemRow> { it.publishedAt ?: it.createdAt }
            .thenByDescending { it.id }
    )
    return result
}

private suspend fun loadHackerNewsMap(dao: RocheDao): Map<String, String> {
    val rows = dao.getAllHackerNewsIds()
    if (rows.isEmpty()) return emptyMap()
    val map = HashMap<String, String>(hashCollectionCapacity(rows.size))
    for (row in rows) {
        map[row.entryId] = row.hackerNewsId
    }
    return map
}

private suspend fun buildFeedMembershipIndex(
    dao: RocheDao,
    feedsById: Map<String, FeedRow>,
): FeedMembershipIndex =
    buildFeedMembershipIndexFromLinks(
        feedSourceLinks = dao.getAllFeedSourceMemberships(),
        legacyFeedLinks = dao.getAllNonFeedSourceFeedLinks(),
        feedsById = feedsById,
    )

internal fun buildFeedMembershipIndexFromLinks(
    feedSourceLinks: List<FeedEntryLinkRow>,
    legacyFeedLinks: List<FeedEntryLinkRow>,
    feedsById: Map<String, FeedRow>,
): FeedMembershipIndex {
    val sourceIndex = buildFeedSourceIndex(feedSourceLinks, feedsById)
    val bestLegacy = indexEarliestFeedLinks(legacyFeedLinks)
    val primaryFeedByEntryId =
        HashMap<String, FeedRow>(hashCollectionCapacity(sourceIndex.bestSource.size))
    var feedIdOverrides: HashMap<String, String?>? = null
    for ((entryId, sourceLink) in sourceIndex.bestSource) {
        val feed = feedsById[sourceLink.collectionId]
        if (feed != null) {
            primaryFeedByEntryId[entryId] = feed
        }
        val resolvedFeedId =
            resolveCanonicalFeedId(
                sourceLink = sourceIndex.bestFeedIdSource[entryId],
                legacyLink = bestLegacy[entryId],
                feedsById = feedsById,
            )
        if (resolvedFeedId != feed?.id) {
            val overrides =
                feedIdOverrides ?: HashMap<String, String?>().also { feedIdOverrides = it }
            overrides[entryId] = resolvedFeedId
        }
    }
    for ((entryId, legacyLink) in bestLegacy) {
        if (entryId !in sourceIndex.bestSource) {
            val overrides =
                feedIdOverrides ?: HashMap<String, String?>().also { feedIdOverrides = it }
            overrides[entryId] = feedsById[legacyLink.collectionId]?.id ?: legacyLink.collectionId
        }
    }
    return FeedMembershipIndex(
        primaryFeedByEntryId = primaryFeedByEntryId,
        feedIdOverridesByEntryId = feedIdOverrides ?: emptyMap(),
        feedShowsInInboxIds = sourceIndex.feedShowsInInboxIds,
    )
}

private fun buildFeedSourceIndex(
    feedSourceLinks: List<FeedEntryLinkRow>,
    feedsById: Map<String, FeedRow>,
): FeedSourceIndex {
    if (feedSourceLinks.isEmpty()) {
        return FeedSourceIndex(emptyMap(), emptyMap(), emptySet())
    }
    val bestSource = indexEarliestFeedLinks(feedSourceLinks)
    val hasShownFeeds = feedsById.values.any { it.showInInbox }
    val showsInInbox =
        if (hasShownFeeds) {
            HashSet<String>(hashCollectionCapacity(bestSource.size))
        } else {
            null
        }
    var sawExcludedSystemFeed = false
    for (link in feedSourceLinks) {
        if (link.collectionId in SYSTEM_EXCLUDED_FEED_IDS) {
            sawExcludedSystemFeed = true
        }
        if (showsInInbox != null && feedsById[link.collectionId]?.showInInbox == true) {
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
    return FeedSourceIndex(
        bestSource = bestSource,
        bestFeedIdSource = bestFeedIdSource,
        feedShowsInInboxIds = showsInInbox ?: emptySet(),
    )
}

private fun indexEarliestFeedLinks(
    links: List<FeedEntryLinkRow>,
    excludedCollectionIds: Set<String> = emptySet(),
): Map<String, FeedEntryLinkRow> {
    if (links.isEmpty()) return emptyMap()
    val earliest = HashMap<String, FeedEntryLinkRow>(hashCollectionCapacity(links.size))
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

private fun resolveCanonicalFeedId(
    sourceLink: FeedEntryLinkRow?,
    legacyLink: FeedEntryLinkRow?,
    feedsById: Map<String, FeedRow>,
): String? {
    val rawId =
        when {
            sourceLink == null -> legacyLink?.collectionId
            legacyLink == null -> sourceLink.collectionId
            isEarlierFeedLink(legacyLink, sourceLink) -> legacyLink.collectionId
            else -> sourceLink.collectionId
        } ?: return null
    return feedsById[rawId]?.id ?: rawId
}

private data class ResolvedPreviewFeedMeta(
    val feed: FeedRow?,
    val feedId: String?,
    val feedTitle: String,
    val showsInInbox: Boolean,
)

private fun resolvePreviewFeedMeta(
    raw: RawInboxPreviewRow,
    feedIndex: FeedMembershipIndex,
): ResolvedPreviewFeedMeta {
    val feed = feedIndex.primaryFeedByEntryId[raw.id]
    val overrides = feedIndex.feedIdOverridesByEntryId
    val feedId = if (overrides.isNotEmpty() && raw.id in overrides) overrides[raw.id] else feed?.id
    val feedTitle =
        feed?.title ?: raw.fallbackFeedTitle?.takeIf { it.isNotEmpty() } ?: DEFAULT_SAVED_LINK_TITLE
    return ResolvedPreviewFeedMeta(
        feed = feed,
        feedId = feedId,
        feedTitle = feedTitle,
        showsInInbox = raw.id in feedIndex.feedShowsInInboxIds,
    )
}

internal fun assemblePreviewRow(
    raw: RawInboxPreviewRow,
    lookups: BulkPreviewLookups,
    authorPool: HashMap<String, String>,
): InboxItemRow {
    val feedMeta = resolvePreviewFeedMeta(raw, lookups.feedIndex)
    val simulcast = lookups.simulcastByEntryId[raw.id]
    val status = resolvePreviewStatus(raw, lookups.wantIds, simulcast?.hasLinkedDismissed == true)
    return InboxItemRow(
        id = raw.id,
        feedId = feedMeta.feedId,
        feedTitle = feedMeta.feedTitle,
        title = raw.title,
        url = raw.url,
        author = internAuthor(formatCreatorsAuthorFast(raw.creatorsJson), authorPool),
        summary = raw.summary,
        contentText = raw.contentText,
        contentHtml = raw.contentHtml,
        contentType = CANONICAL_CONTENT_TYPES[raw.contentType] ?: raw.contentType,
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
        feedUrl = feedMeta.feed?.url,
        interactionUpdatedAt = raw.interactionUpdatedAt,
        audioUrl = raw.audioUrl,
        videoUrl = raw.videoUrl,
        inboxState = CANONICAL_INBOX_STATES[raw.inboxState] ?: raw.inboxState,
        entryKind = CANONICAL_ENTRY_KINDS[raw.entryKind] ?: raw.entryKind,
        isFinished = raw.id in lookups.consumedIds || simulcast?.hasLinkedConsumed == true,
        metadataJson =
            if (raw.metadataJson == EMPTY_METADATA_JSON) EMPTY_METADATA_JSON else raw.metadataJson,
        hackerNewsId = lookups.hackerNewsByEntryId[raw.id],
        releaseYear = raw.releaseYear,
        feedThumbnailUrl = feedMeta.feed?.thumbnailUrl?.takeIf { it.isNotEmpty() },
        feedSiteUrl = feedMeta.feed?.siteUrl?.takeIf { it.isNotEmpty() },
        feedShowsInInbox = feedMeta.showsInInbox,
        linkedCount = simulcast?.linkedCount ?: 0,
        hasLinkedAudio = simulcast?.hasLinkedAudio == true,
        hasLinkedVideo = simulcast?.hasLinkedVideo == true,
        hasLinkedPodcast = simulcast?.hasLinkedPodcast == true,
        hasLinkedArticle = simulcast?.hasLinkedArticle == true,
        hasLinkedPaper = simulcast?.hasLinkedPaper == true,
        isShadowedInGlobalInbox = simulcast?.isShadowedInGlobalInbox == true,
    )
}

private fun internAuthor(raw: String?, pool: HashMap<String, String>): String? {
    if (raw == null) return null
    return pool[raw]
        ?: raw.also {
            if (pool.size < MAX_AUTHOR_INTERN_POOL_SIZE) {
                pool[it] = it
            }
        }
}

internal fun hashCollectionCapacity(expectedSize: Int): Int =
    if (expectedSize <= 0) {
        0
    } else {
        (expectedSize.toLong() * HASH_LOAD_FACTOR_NUMERATOR / HASH_LOAD_FACTOR_DENOMINATOR + 1L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
    }

private fun resolvePreviewStatus(
    raw: RawInboxPreviewRow,
    wantIds: Set<String>,
    hasLinkedDismissed: Boolean = false,
): String {
    val isReadOutsideWant =
        raw.inboxState == INBOX_STATE_NONE && raw.readAt != null && raw.id !in wantIds
    return if (raw.inboxState == INBOX_STATE_DISMISSED || hasLinkedDismissed || isReadOutsideWant) {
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
