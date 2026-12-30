package com.grayvines.roche.data

import com.grayvines.roche.core.SORT_TITLE_COMPARATOR
import com.grayvines.roche.core.normalizeConsecutiveFailures
import com.grayvines.roche.core.rocheAsyncTrace
import com.grayvines.roche.data.local.EntryHackerNewsIdRow
import com.grayvines.roche.data.local.EntryRebroadcastProjectionRow
import com.grayvines.roche.data.local.EntrySimulcastProjectionRow
import com.grayvines.roche.data.local.FeedEntryLinkRow
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.FeedStatsRow
import com.grayvines.roche.data.local.RawInboxPreviewRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.NewEpisodesAction
import com.grayvines.roche.model.TagItem
import com.grayvines.roche.model.VolumeBoost

private const val HYDRATE_ID_CHUNK_SIZE = 450
private const val MAX_RECENT_ENTRY_CACHE_SIZE = 256
private const val RECENT_CACHE_LOAD_FACTOR = 0.75f

/**
 * Bounded thread-safe LRU cache of recently hydrated [InboxEntry] previews so Frame-1 reader
 * navigation, optimistic star toggles, and audio type checks resolve synchronously without holding
 * or scanning the full historical library.
 */
internal class RecentEntryCache(private val maxSize: Int = MAX_RECENT_ENTRY_CACHE_SIZE) {
    private val map =
        object : LinkedHashMap<String, InboxEntry>(maxSize, RECENT_CACHE_LOAD_FACTOR, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, InboxEntry>?
            ): Boolean = size > maxSize
        }

    @Synchronized
    fun record(entries: Collection<InboxEntry>) {
        for (entry in entries) {
            map[entry.id] = entry
        }
    }

    @Synchronized fun get(entryId: String): InboxEntry? = map[entryId]

    @Synchronized
    fun patchIfPresent(entryId: String, transform: (InboxEntry) -> InboxEntry) {
        val current = map[entryId] ?: return
        map[entryId] = transform(current)
    }

    @Synchronized
    fun removeAll(entryIds: Set<String>) {
        for (id in entryIds) {
            map.remove(id)
        }
    }

    @Synchronized
    fun clear() {
        map.clear()
    }
}

internal data class FeedsDomainData(
    val feeds: List<FeedItem> = emptyList(),
    val tags: List<TagItem> = emptyList(),
)

internal data class LightweightFeedsData(
    val feedRows: List<FeedRow> = emptyList(),
    val feeds: List<FeedItem> = emptyList(),
    val tags: List<TagItem> = emptyList(),
    val feedsById: Map<String, FeedRow> = emptyMap(),
)

/**
 * Loads all subscribed feeds (without full-history feed stats aggregation) and optionally tag
 * metadata/unread counts. Use this on hot paths like Inbox window reload, Entry Context sheets, and
 * Settings that do not render per-feed unread/consumed/total counters.
 */
internal suspend fun loadLightweightFeeds(dao: RocheDao): LightweightFeedsData {
    val feedRows = dao.getAllFeeds()
    val feedsById = HashMap<String, FeedRow>(hashCollectionCapacity(feedRows.size))
    for (row in feedRows) {
        feedsById[row.id] = row
    }
    val domainFeeds =
        feedRows
            .map { feed -> feed.toDomainFeedItem(unreadCount = 0) }
            .sortedWith(
                compareBy<FeedItem, String>(SORT_TITLE_COMPARATOR) { it.title }.thenBy { it.title }
            )
    return LightweightFeedsData(feedRows = feedRows, feeds = domainFeeds, feedsById = feedsById)
}

internal suspend fun loadLightweightFeedsAndTags(
    dao: RocheDao,
    includeTagUnreadCounts: Boolean,
    liveStamp: InboxInputStamp? = null,
    metadataCache: LightweightInboxMetadataCache? = null,
): LightweightFeedsData {
    val feedsStamp = liveStamp?.toLightweightFeedsStamp()
    val feedsOnly =
        if (feedsStamp != null && metadataCache != null) {
            metadataCache.getFeeds(feedsStamp)
                ?: loadLightweightFeeds(dao).also { metadataCache.putFeeds(feedsStamp, it) }
        } else {
            loadLightweightFeeds(dao)
        }
    val tagsStamp = if (includeTagUnreadCounts) liveStamp?.toTagUnreadStamp() else null
    val domainTags =
        if (tagsStamp != null && metadataCache != null) {
            metadataCache.getTags(tagsStamp)
                ?: loadDomainTags(dao, includeTagUnreadCounts = true).also {
                    metadataCache.putTags(tagsStamp, it)
                }
        } else {
            loadDomainTags(dao, includeTagUnreadCounts = includeTagUnreadCounts)
        }
    return feedsOnly.copy(tags = domainTags)
}

private suspend fun loadDomainTags(
    dao: RocheDao,
    includeTagUnreadCounts: Boolean,
): List<TagItem> {
    val tags = dao.getAllTags()
    val tagUnreadById =
        if (includeTagUnreadCounts && tags.isNotEmpty()) {
            dao.getTagUnreadCounts().associateTo(HashMap(tags.size)) { it.id to it.unreadCount }
        } else {
            emptyMap()
        }
    return tags
        .map { tag ->
            TagItem(id = tag.id, name = tag.name, unreadCount = tagUnreadById[tag.id] ?: 0)
        }
        .sortedWith(
            compareBy<TagItem, String>(SORT_TITLE_COMPARATOR) { it.name }.thenBy { it.name }
        )
}

/**
 * Loads all subscribed feeds and tags with exact feed stats and unread counts via indexed SQL
 * `GROUP BY` queries (~100 rows total), completely decoupled from entries, boards, catalog
 * overview, and EP scores.
 */
internal suspend fun loadFeedsAndTagsDomainData(
    dao: RocheDao,
    preloadedFeedStatsById: Map<String, FeedStatsRow>? = null,
): FeedsDomainData = loadFeedsAndTagsDomainDataWithStats(dao, preloadedFeedStatsById).first

internal suspend fun loadFeedsAndTagsDomainDataWithStats(
    dao: RocheDao,
    preloadedFeedStatsById: Map<String, FeedStatsRow>? = null,
): Pair<FeedsDomainData, Map<String, FeedStatsRow>> {
    val feeds = dao.getAllFeeds()
    val tags = dao.getAllTags()
    val feedStatsById =
        preloadedFeedStatsById ?: dao.getFeedStats().associateByTo(HashMap(feeds.size)) { it.id }
    val tagUnreadById =
        dao.getTagUnreadCounts().associateTo(HashMap(tags.size)) { it.id to it.unreadCount }
    val domainFeeds =
        feeds
            .map { feed ->
                val stats = feedStatsById[feed.id]
                feed.toDomainFeedItem(
                    unreadCount = stats?.unreadCount ?: 0,
                    consumedCount = stats?.consumedCount ?: 0,
                    entryCount = stats?.entryCount ?: 0,
                    latestEntryAt = stats?.latestEntryAt,
                )
            }
            .sortedWith(
                compareBy<FeedItem, String>(SORT_TITLE_COMPARATOR) { it.title }.thenBy { it.title }
            )
    val domainTags =
        tags
            .map { tag ->
                TagItem(id = tag.id, name = tag.name, unreadCount = tagUnreadById[tag.id] ?: 0)
            }
            .sortedWith(
                compareBy<TagItem, String>(SORT_TITLE_COMPARATOR) { it.name }.thenBy { it.name }
            )
    return FeedsDomainData(feeds = domainFeeds, tags = domainTags) to feedStatsById
}

internal fun overlayFeedStats(
    feeds: List<FeedItem>,
    statsById: Map<String, FeedStatsRow>,
): List<FeedItem> {
    if (feeds.isEmpty() || statsById.isEmpty()) return feeds
    return feeds.map { feed ->
        val stats = statsById[feed.id]
        if (stats == null || feed.hasMatchingStats(stats)) {
            feed
        } else {
            feed.copy(
                unreadCount = stats.unreadCount,
                consumedCount = stats.consumedCount,
                entryCount = stats.entryCount,
                latestEntryAt = stats.latestEntryAt,
            )
        }
    }
}

private fun FeedItem.hasMatchingStats(stats: FeedStatsRow): Boolean {
    val countsMatch =
        unreadCount == stats.unreadCount &&
            consumedCount == stats.consumedCount &&
            entryCount == stats.entryCount
    return countsMatch && latestEntryAt == stats.latestEntryAt
}

internal fun FeedRow.toDomainFeedItem(
    unreadCount: Int,
    consumedCount: Int = 0,
    entryCount: Int = 0,
    latestEntryAt: String? = null,
): FeedItem =
    FeedItem(
        id = id,
        title = title,
        url = url,
        siteUrl = siteUrl,
        feedType = FeedType.fromWireValue(feedType),
        unreadCount = unreadCount,
        lastPolled = lastPolled,
        lastPolledBy = lastPolledBy,
        lastError = lastError,
        lastErrorBy = lastErrorBy,
        consecutiveFailures = normalizeConsecutiveFailures(lastError, consecutiveFailures),
        isActive = isActive,
        autoDownloadEpisodes = autoDownloadEpisodes,
        customPlaybackSpeed = customPlaybackSpeed,
        skipIntroSecs = skipIntroSecs,
        skipEndingSecs = skipEndingSecs,
        skipSilence = skipSilence,
        volumeBoost = VolumeBoost.fromWireValueOrNull(volumeBoost),
        newEpisodesAction = NewEpisodesAction.fromWireValue(newEpisodesAction),
        includeFilter = includeFilter,
        excludeFilter = excludeFilter,
        minDurationSecs = minDurationSecs,
        includeShorts = includeShorts,
        fetchFullContent = fetchFullContent,
        showInInbox = showInInbox,
        thumbnailUrl = thumbnailUrl,
        consumedCount = consumedCount,
        entryCount = entryCount,
        latestEntryAt = latestEntryAt,
        description = description,
        createdAt = createdAt,
    )

/**
 * Hydrates a bounded list of live inbox entry IDs into [InboxEntry] previews using the exact slim
 * projection and indexed lookup tables (zero full-table scans).
 */
internal suspend fun hydratePreviewEntriesByIds(
    dao: RocheDao,
    entryIds: List<String>,
    knownFeedsById: Map<String, FeedRow>? = null,
    preserveOrder: Boolean = true,
    recentCache: RecentEntryCache? = null,
): List<InboxEntry> {
    val uniqueIds = entryIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    if (uniqueIds.isEmpty()) return emptyList()
    return rocheAsyncTrace("roche.inbox.hydratePreviews") {
        val rawRows = loadRawPreviewsChunked(dao, uniqueIds)
        if (rawRows.isEmpty()) {
            emptyList()
        } else {
            val foundIds = rawRows.map { it.id }
            val lookups = loadScopedPreviewLookups(dao, foundIds, knownFeedsById)
            val tagsByItemId = loadTagNamesChunked(dao, foundIds)
            val authorPool = HashMap<String, String>()
            val byId = HashMap<String, InboxEntry>(hashCollectionCapacity(rawRows.size))
            for (raw in rawRows) {
                val row = assemblePreviewRow(raw, lookups, authorPool)
                byId[row.id] = toInboxEntry(row, tagsByItemId[row.id].orEmpty())
            }
            val ordered =
                if (preserveOrder) {
                    uniqueIds.mapNotNull { byId[it] }
                } else {
                    byId.values.sortedWith(
                        compareByDescending<InboxEntry> { it.publishedAt ?: it.createdAt }
                            .thenByDescending { it.id }
                    )
                }
            recentCache?.record(ordered)
            ordered
        }
    }
}

private suspend fun loadRawPreviewsChunked(
    dao: RocheDao,
    ids: List<String>,
): List<RawInboxPreviewRow> =
    if (ids.size <= HYDRATE_ID_CHUNK_SIZE) {
        dao.getRawPreviewRowsByIds(ids)
    } else {
        ids.chunked(HYDRATE_ID_CHUNK_SIZE).flatMap { dao.getRawPreviewRowsByIds(it) }
    }

private suspend fun loadScopedPreviewLookups(
    dao: RocheDao,
    ids: List<String>,
    knownFeedsById: Map<String, FeedRow>?,
): BulkPreviewLookups {
    val sourceLinks = ArrayList<FeedEntryLinkRow>()
    val legacyLinks = ArrayList<FeedEntryLinkRow>()
    val starredIds = HashSet<String>()
    val wantIds = HashSet<String>()
    val consumedIds = HashSet<String>()
    val hnRows = ArrayList<EntryHackerNewsIdRow>()
    val simulcastRows = ArrayList<EntrySimulcastProjectionRow>()
    val rebroadcastRows = ArrayList<EntryRebroadcastProjectionRow>()
    for (chunk in ids.chunked(HYDRATE_ID_CHUNK_SIZE)) {
        sourceLinks.addAll(dao.getFeedSourceLinksForEntries(chunk))
        legacyLinks.addAll(dao.getLegacyFeedLinksForEntries(chunk))
        starredIds.addAll(dao.getStarredEntryIdsIn(chunk))
        wantIds.addAll(dao.getWantEntryIdsIn(chunk))
        consumedIds.addAll(dao.getConsumedEntryIdsIn(chunk))
        hnRows.addAll(dao.getHackerNewsIdsForEntries(chunk))
        simulcastRows.addAll(dao.getEntrySimulcastProjections(chunk))
        rebroadcastRows.addAll(dao.getEntryRebroadcastProjections(chunk))
    }
    val feedsById = resolveReferencedFeeds(dao, sourceLinks, legacyLinks, knownFeedsById)
    val hnMap = HashMap<String, String>(hashCollectionCapacity(hnRows.size))
    for (row in hnRows) {
        hnMap[row.entryId] = row.hackerNewsId
    }
    val simulcastMap =
        HashMap<String, EntrySimulcastProjectionRow>(hashCollectionCapacity(simulcastRows.size))
    for (row in simulcastRows) {
        simulcastMap[row.entryId] = row
    }
    val rebroadcastMap =
        HashMap<String, EntryRebroadcastProjectionRow>(hashCollectionCapacity(rebroadcastRows.size))
    for (row in rebroadcastRows) {
        rebroadcastMap[row.entryId] = row
    }
    return BulkPreviewLookups(
        feedIndex = buildFeedMembershipIndexFromLinks(sourceLinks, legacyLinks, feedsById),
        starredIds = starredIds,
        wantIds = wantIds,
        consumedIds = consumedIds,
        hackerNewsByEntryId = hnMap,
        simulcastByEntryId = simulcastMap,
        rebroadcastByEntryId = rebroadcastMap,
    )
}

private suspend fun resolveReferencedFeeds(
    dao: RocheDao,
    sourceLinks: List<FeedEntryLinkRow>,
    legacyLinks: List<FeedEntryLinkRow>,
    knownFeedsById: Map<String, FeedRow>?,
): Map<String, FeedRow> {
    if (knownFeedsById != null) return knownFeedsById
    val feedIds = HashSet<String>()
    for (link in sourceLinks) feedIds.add(link.collectionId)
    for (link in legacyLinks) feedIds.add(link.collectionId)
    if (feedIds.isEmpty()) return emptyMap()
    val result = HashMap<String, FeedRow>(hashCollectionCapacity(feedIds.size))
    for (chunk in feedIds.chunked(HYDRATE_ID_CHUNK_SIZE)) {
        for (feed in dao.getFeedsByIds(chunk)) {
            result[feed.id] = feed
        }
    }
    return result
}

private suspend fun loadTagNamesChunked(
    dao: RocheDao,
    ids: List<String>,
): Map<String, List<String>> {
    val byId = HashMap<String, MutableList<String>>()
    for (chunk in ids.chunked(HYDRATE_ID_CHUNK_SIZE)) {
        for (row in dao.getTagNamesForItems(chunk)) {
            byId.getOrPut(row.itemId) { ArrayList() }.add(row.name)
        }
    }
    return byId
}
