package com.grayvines.roche.data

import com.grayvines.roche.core.SORT_TITLE_COMPARATOR
import com.grayvines.roche.core.deterministicItemId
import com.grayvines.roche.core.extractDiscussionsForEntry
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.ItemTagRow
import com.grayvines.roche.data.local.TagRow
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus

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
