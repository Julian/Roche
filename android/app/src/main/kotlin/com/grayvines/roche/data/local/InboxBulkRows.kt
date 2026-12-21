package com.grayvines.roche.data.local

data class RawInboxPreviewRow(
    val id: String,
    val title: String,
    val url: String,
    val creatorsJson: String,
    val summary: String?,
    val contentText: String?,
    val contentHtml: String?,
    val contentType: String,
    val isCachedOffline: Boolean,
    val publishedAt: String?,
    val createdAt: String,
    val readProgress: Double,
    val thumbnailMediaId: String?,
    val duration: String?,
    val readAt: String?,
    val thumbnailUrl: String?,
    val interactionUpdatedAt: String?,
    val audioUrl: String?,
    val videoUrl: String?,
    val inboxState: String,
    val entryKind: String,
    val metadataJson: String,
    val releaseYear: Int?,
    val fallbackFeedTitle: String?,
)

data class FeedEntryLinkRow(
    val entryId: String,
    val collectionId: String,
    val addedAt: String,
)

data class EntryHackerNewsIdRow(
    val entryId: String,
    val hackerNewsId: String,
)

data class IdUnreadCountRow(
    val id: String,
    val unreadCount: Int,
)

data class FeedStatsRow(
    val id: String,
    val unreadCount: Int,
    val consumedCount: Int,
    val entryCount: Int,
    val latestEntryAt: String?,
)
