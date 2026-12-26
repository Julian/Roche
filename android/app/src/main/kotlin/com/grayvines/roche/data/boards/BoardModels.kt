package com.grayvines.roche.data.boards

import com.grayvines.roche.core.DiscussionLink
import com.grayvines.roche.core.HACKER_NEWS_ITEM_URL_PREFIX
import com.grayvines.roche.core.extractCleanDomain
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.resolveFaviconCandidates
import com.grayvines.roche.data.local.BoardItemFields
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.formatRelativeTimestamp
import uniffi.roche_core_ffi.boardHnItemApiUrl
import uniffi.roche_core_ffi.boardHnParseSectionFromConfig
import uniffi.roche_core_ffi.boardHnParseSectionOrUrl

const val BOARD_SNAPSHOT_BUFFER_LIMIT = 90
const val BOARD_DEFAULT_PAGE_SIZE = 30
const val BOARD_STATE_GRACE_HOURS = 48L
const val DEFAULT_BOARD_POLL_INTERVAL_MINUTES = 30

private const val HN_FIREBASE_BASE_URL = "https://hacker-news.firebaseio.com/v0"

enum class HackerNewsSection(
    val sourceKey: String,
    val sourceUrl: String,
    val apiStoriesUrl: String,
    val defaultTitle: String,
    val orderMode: BoardOrderMode,
) {
    TOP(
        sourceKey = "top",
        sourceUrl = "https://news.ycombinator.com/",
        apiStoriesUrl = "$HN_FIREBASE_BASE_URL/topstories.json",
        defaultTitle = "Hacker News",
        orderMode = BoardOrderMode.RANKED,
    ),
    BEST(
        sourceKey = "best",
        sourceUrl = "https://news.ycombinator.com/best",
        apiStoriesUrl = "$HN_FIREBASE_BASE_URL/beststories.json",
        defaultTitle = "Hacker News · Best",
        orderMode = BoardOrderMode.RANKED,
    ),
    ASK(
        sourceKey = "ask",
        sourceUrl = "https://news.ycombinator.com/ask",
        apiStoriesUrl = "$HN_FIREBASE_BASE_URL/askstories.json",
        defaultTitle = "Ask HN",
        orderMode = BoardOrderMode.RANKED,
    ),
    SHOW(
        sourceKey = "show",
        sourceUrl = "https://news.ycombinator.com/show",
        apiStoriesUrl = "$HN_FIREBASE_BASE_URL/showstories.json",
        defaultTitle = "Show HN",
        orderMode = BoardOrderMode.RANKED,
    ),
    NEW(
        sourceKey = "new",
        sourceUrl = "https://news.ycombinator.com/newest",
        apiStoriesUrl = "$HN_FIREBASE_BASE_URL/newstories.json",
        defaultTitle = "Hacker News · New",
        orderMode = BoardOrderMode.CHRONOLOGICAL,
    );

    val sourceConfigJson: String
        get() = """{"section":"$sourceKey"}"""

    companion object {
        fun fromSectionOrUrl(raw: String?): HackerNewsSection? =
            raw?.let(::boardHnParseSectionOrUrl)?.let(::fromCanonicalKey)

        fun fromSourceConfigJson(
            sourceConfigJson: String?,
            fallbackSourceKey: String? = null,
        ): HackerNewsSection? =
            boardHnParseSectionFromConfig(
                    sourceConfigJson = sourceConfigJson,
                    fallbackSourceKey = fallbackSourceKey,
                )
                ?.let(::fromCanonicalKey)

        private fun fromCanonicalKey(key: String): HackerNewsSection? = entries.firstOrNull {
            it.sourceKey == key
        }
    }
}

data class BoardPollCandidate(
    override val externalId: String,
    override val rank: Int,
    override val title: String,
    override val url: String,
    override val discussionUrl: String?,
    override val author: String?,
    override val domain: String?,
    override val publishedAt: String?,
    override val score: Int?,
    override val commentCount: Int?,
    override val summary: String?,
    override val selfTextHtml: String?,
    override val metadataJson: String = "{}",
) : BoardItemFields

data class BoardPollBatch(
    val items: List<BoardPollCandidate>,
    val totalAvailable: Int = items.size,
    val nextOffset: Int = items.size,
    val fetchedAtIso: String = nowUtcIso(),
)

data class BoardSummary(
    val id: String,
    val adapterType: BoardAdapterType,
    val sourceKey: String,
    val sourceUrl: String,
    val sourceConfigJson: String,
    val title: String,
    val orderMode: BoardOrderMode,
    val pollInterval: Int,
    val isActive: Boolean,
    val lastPolledAt: String? = null,
    val lastPolledBy: String? = null,
    val lastError: String? = null,
    val lastErrorBy: String? = null,
    val consecutiveFailures: Int = 0,
    val snapshotFetchedAt: String? = null,
    val createdAt: String = "",
    val updatedAt: String = "",
    val visibleItemCount: Int = 0,
    val dismissedItemCount: Int = 0,
    val bufferedItemCount: Int = 0,
) {
    val isPaused: Boolean
        get() = !isActive

    val hasPollError: Boolean
        get() = !lastError.isNullOrBlank()

    val hnSection: HackerNewsSection?
        get() =
            if (adapterType == BoardAdapterType.HACKER_NEWS) {
                HackerNewsSection.fromSourceConfigJson(sourceConfigJson, sourceKey)
            } else {
                null
            }
}

fun BoardSummary.isCrossPeerRescueError(localPeerId: String): Boolean =
    hasPollError &&
        consecutiveFailures <= 1 &&
        !lastErrorBy.isNullOrBlank() &&
        lastErrorBy != localPeerId

data class BoardItemView(
    val boardId: String,
    val externalId: String,
    val rank: Int,
    val title: String,
    val url: String,
    val discussionUrl: String?,
    val author: String?,
    val domain: String?,
    val publishedAt: String?,
    val score: Int?,
    val commentCount: Int?,
    val summary: String?,
    val selfTextHtml: String?,
    val thumbnailUrl: String? = null,
    val metadataJson: String = "{}",
    val fetchedAt: String = "",
    val seenAt: String? = null,
    val dismissedAt: String? = null,
    val linkedEntryId: String? = null,
    val isInQueue: Boolean = false,
    val isStarred: Boolean = false,
    val isFinished: Boolean = false,
    val linkedFeedId: String? = null,
    val linkedFeedTitle: String? = null,
    val linkedFeedThumbnailUrl: String? = null,
    val linkedFeedSiteUrl: String? = null,
    val linkedFeedUrl: String? = null,
    val linkedFeedType: FeedType? = null,
    val linkedInboxState: String? = null,
    val linkedReadProgress: Double = 0.0,
    val isDismissedInFeed: Boolean = false,
    val isEphemeralPageItem: Boolean = false,
) {
    val isInFeed: Boolean
        get() = !linkedFeedId.isNullOrBlank()

    val isSeen: Boolean
        get() = !seenAt.isNullOrBlank()

    val isDismissed: Boolean
        get() = !dismissedAt.isNullOrBlank() || isDismissedInFeed

    val isSelfPost: Boolean
        get() =
            !selfTextHtml.isNullOrBlank() ||
                !discussionUrl.isNullOrBlank() && url.equals(discussionUrl, ignoreCase = true)

    val displayDomain: String by
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            domain?.takeIf { it.isNotBlank() } ?: extractCleanDomain(url)
        }

    val linkedFeedFaviconCandidates: List<String> by
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            resolveFaviconCandidates(
                storedIconUrl = linkedFeedThumbnailUrl,
                siteUrl = linkedFeedSiteUrl,
                feedUrl = linkedFeedUrl,
                itemUrl = url,
                httpsOnly = true,
                allowSvg = false,
            )
        }

    val formattedPublishedLabel: String by
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            formatRelativeTimestamp(publishedAt ?: fetchedAt)
        }
}

data class BoardPageResult(
    val items: List<BoardItemView>,
    val offset: Int,
    val nextOffset: Int = offset + items.size,
    val totalAvailable: Int,
    val hasMore: Boolean,
)

data class BoardReaderContent(
    val boardId: String,
    val externalId: String,
    val item: BoardItemView,
    val contentHtml: String?,
    val contentText: String?,
    val extractedSummary: String? = null,
    val extractedThumbnailUrl: String? = null,
    val isSelfPost: Boolean = item.isSelfPost,
    val extractionFailed: Boolean = false,
    val fetchError: String? = null,
    val linkedEntryId: String? = item.linkedEntryId,
    val discussions: List<DiscussionLink> = emptyList(),
)

enum class BoardPromoteAction(val wireValue: String) {
    QUEUE("queue"),
    STAR("star"),
    FINISH("finish"),
    TAG("tag"),
    LIST("list"),
}

data class BoardPromoteResult(
    val entryId: String,
    val action: BoardPromoteAction,
    val title: String,
    val wasExistingEntry: Boolean,
    val queueTitle: String? = null,
)

internal fun buildHackerNewsItemApiUrl(itemId: String): String =
    boardHnItemApiUrl(itemId) ?: "$HN_FIREBASE_BASE_URL/item/${itemId.trim()}.json"

internal fun buildHackerNewsDiscussionUrl(itemId: String): String =
    "$HACKER_NEWS_ITEM_URL_PREFIX${itemId.trim()}"
