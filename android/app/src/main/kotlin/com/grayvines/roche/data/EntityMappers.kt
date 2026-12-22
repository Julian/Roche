package com.grayvines.roche.data

import com.grayvines.roche.core.SORT_TITLE_COMPARATOR
import com.grayvines.roche.core.deterministicItemId
import com.grayvines.roche.core.extractDiscussionsForEntry
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.ItemTagRow
import com.grayvines.roche.data.local.TagRow
import com.grayvines.roche.data.remote.PeerNodeDto
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.TagItem
import java.time.Instant

internal fun groupSortedTagNamesByItemId(
    tags: List<TagRow>,
    itemTags: List<ItemTagRow>,
): Map<String, List<String>> {
    val tagsById = tags.associateBy { it.id }
    return itemTags
        .groupBy(
            keySelector = { it.itemId },
            valueTransform = { tagsById[it.tagId]?.name },
        )
        .mapValues { (_, names) ->
            names
                .filterNotNull()
                .sortedWith(compareBy<String, String>(SORT_TITLE_COMPARATOR) { it }.thenBy { it })
        }
}

internal class InboxEntryCache {
    private var byId: HashMap<String, InboxEntry> = HashMap()

    @Synchronized
    fun mapEntries(
        items: List<InboxItemRow>,
        tagNamesByItemId: Map<String, List<String>>,
    ): List<InboxEntry> {
        val previous = byId
        byId = HashMap()
        return if (items.isEmpty()) {
            previous.clear()
            emptyList()
        } else {
            val next = HashMap<String, InboxEntry>(hashCollectionCapacity(items.size))
            val result = ArrayList<InboxEntry>(items.size)
            for (entity in items) {
                val tags = tagNamesByItemId[entity.id].orEmpty()
                val mapped = toInboxEntry(entity, tags)
                val cached = previous.remove(entity.id)
                val resolved = if (cached != null && cached == mapped) cached else mapped
                next[entity.id] = resolved
                result.add(resolved)
            }
            previous.clear()
            byId = next
            result
        }
    }
}

private class FeedStatsAccumulator {
    var unreadCount: Int = 0
        private set

    var consumedCount: Int = 0
        private set

    var entryCount: Int = 0
        private set

    var latestEntryAt: String? = null
        private set

    private var latestEntryInstant: Instant? = null

    fun record(entry: InboxEntry) {
        entryCount += 1
        if (entry.isNew) unreadCount += 1
        if (entry.isFinished) consumedCount += 1
        val (iso, instant) =
            resolveValidTimestamp(entry.publishedAt)
                ?: resolveValidTimestamp(entry.createdAt)
                ?: return
        val current = latestEntryInstant
        if (current == null || instant.isAfter(current)) {
            latestEntryInstant = instant
            latestEntryAt = iso
        }
    }
}

internal fun resolveValidTimestamp(raw: String?): Pair<String, Instant>? {
    val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val instant = parseIsoInstant(clean) ?: return null
    return clean to instant
}

private fun accumulateFeedStats(
    entries: List<InboxEntry>,
    feedCapacity: Int,
): Map<String, FeedStatsAccumulator> {
    val byFeedId = HashMap<String, FeedStatsAccumulator>(feedCapacity)
    for (entry in entries) {
        val fid = entry.feedId ?: continue
        byFeedId.getOrPut(fid) { FeedStatsAccumulator() }.record(entry)
    }
    return byFeedId
}

private fun accumulateUnreadByTag(
    entries: List<InboxEntry>,
    tagCapacity: Int,
): Map<String, Int> {
    val unreadByTagName = HashMap<String, Int>(tagCapacity)
    for (entry in entries) {
        if (!entry.isNew) continue
        for (tag in entry.tags) {
            unreadByTagName[tag] = (unreadByTagName[tag] ?: 0) + 1
        }
    }
    return unreadByTagName
}

internal fun buildSnapshot(
    items: List<InboxItemRow>,
    feeds: List<FeedRow>,
    tags: List<TagRow>,
    itemTags: List<ItemTagRow>,
    activePeers: List<PeerNodeDto> = emptyList(),
    entryCache: InboxEntryCache? = null,
    audioQueueEntryIds: List<String> = emptyList(),
): RepositorySnapshot {
    val tagNamesByItemId = groupSortedTagNamesByItemId(tags, itemTags)
    val domainEntries =
        if (entryCache != null) {
            entryCache.mapEntries(items = items, tagNamesByItemId = tagNamesByItemId)
        } else {
            items.map { entity -> toInboxEntry(entity, tagNamesByItemId[entity.id].orEmpty()) }
        }
    val feedStatsById = accumulateFeedStats(domainEntries, feeds.size)
    val unreadByTagName = accumulateUnreadByTag(domainEntries, tags.size)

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
                TagItem(id = tag.id, name = tag.name, unreadCount = unreadByTagName[tag.name] ?: 0)
            }
            .sortedWith(
                compareBy<TagItem, String>(SORT_TITLE_COMPARATOR) { it.name }.thenBy { it.name }
            )

    return RepositorySnapshot(
        entries = domainEntries,
        feeds = domainFeeds,
        tags = domainTags,
        activePeers = activePeers,
        audioQueueEntryIds = audioQueueEntryIds,
    )
}

internal fun toInboxEntry(entity: InboxItemRow, tags: List<String>): InboxEntry =
    InboxEntry(
        id = entity.id,
        feedId = entity.feedId,
        feedTitle = entity.feedTitle,
        title = entity.title,
        url = entity.url,
        author = entity.author,
        summary = entity.summary,
        contentText = entity.contentText,
        contentHtml = entity.contentHtml,
        contentType = ContentType.fromWireValue(entity.contentType),
        status = ItemStatus.fromWireValue(entity.status),
        isFavorite = entity.isFavorite,
        isCachedOffline = entity.isCachedOffline,
        publishedAt = entity.publishedAt,
        createdAt = entity.createdAt,
        readProgress = entity.readProgress,
        thumbnailMediaId = entity.thumbnailMediaId,
        duration = entity.duration,
        tags = tags,
        readAt = entity.readAt,
        thumbnailUrl = entity.thumbnailUrl,
        audioUrl = entity.audioUrl,
        videoUrl = entity.videoUrl,
        inFeedInbox = entity.feedId != null && !entity.inboxState.equals("none", ignoreCase = true),
        entryKind = EntryKind.fromWireValue(entity.entryKind),
        isFinished = entity.isFinished,
        metadataJson = entity.metadataJson,
        discussions = extractDiscussionsForEntry(entity.metadataJson, entity.hackerNewsId),
        releaseYear = entity.releaseYear,
        interactionUpdatedAt = entity.interactionUpdatedAt,
        feedThumbnailUrl = entity.feedThumbnailUrl,
        feedUrl = entity.feedUrl,
        feedSiteUrl = entity.feedSiteUrl,
        feedShowsInInbox = entity.feedShowsInInbox,
        linkedCount = entity.linkedCount,
        hasLinkedAudio = entity.hasLinkedAudio,
        hasLinkedVideo = entity.hasLinkedVideo,
        hasLinkedPodcast = entity.hasLinkedPodcast,
        hasLinkedArticle = entity.hasLinkedArticle,
        hasLinkedPaper = entity.hasLinkedPaper,
        isShadowedInGlobalInbox = entity.isShadowedInGlobalInbox,
    )

internal fun createSavedItemEntity(
    url: String,
    title: String,
    hostTitle: String,
    type: ContentType,
    inboxState: String = "unread",
    explicitId: String? = null,
): InboxItemRow {
    val id = explicitId ?: deterministicItemId(null, url)
    return InboxItemRow(
        id = id,
        feedId = null,
        feedTitle =
            when (type) {
                ContentType.PDF -> "arXiv / PDF"
                ContentType.VIDEO -> "YouTube"
                ContentType.AUDIO -> "Audio"
                ContentType.ARTICLE -> hostTitle
            },
        title = title,
        url = url,
        author = null,
        summary = null,
        contentText = null,
        contentHtml = null,
        contentType = type.wireValue,
        status = ItemStatus.UNREAD.wireValue,
        isFavorite = false,
        isCachedOffline = false,
        publishedAt = null,
        createdAt = nowUtcIso(),
        readProgress = 0.0,
        thumbnailMediaId = null,
        duration = null,
        audioUrl = if (type == ContentType.AUDIO) url else null,
        inboxState = inboxState,
    )
}
