package com.grayvines.roche.ui.feeds

import com.grayvines.roche.model.FeedSortOrder
import com.grayvines.roche.model.FeedType
import kotlinx.serialization.Serializable

internal val FeedSortOrder.menuTag: String
    get() =
        when (this) {
            FeedSortOrder.MOST_CONSUMED -> "feeds_sort_consumed"
            FeedSortOrder.MOST_ENTRIES -> "feeds_sort_entries"
            FeedSortOrder.RECENTLY_UPDATED -> "feeds_sort_updated"
            FeedSortOrder.RECENTLY_SUBSCRIBED -> "feeds_sort_subscribed"
            FeedSortOrder.ALPHABETICAL -> "feeds_sort_alpha"
            FeedSortOrder.UNREAD_FIRST -> "feeds_sort_unread"
        }

@Serializable
enum class FeedStatusFilter(val label: String) {
    ALL("All"),
    UNREAD("New"),
    ERRORS("Errors"),
}

@Serializable
enum class FeedTypeFilter(val label: String, val emptyStateNoun: String = label) {
    ALL("All Types"),
    RSS("RSS"),
    PODCAST("Podcasts", emptyStateNoun = "Podcast"),
    YOUTUBE("YouTube"),
    ARXIV("arXiv");

    fun toFeedTypeOrNull(): FeedType? =
        when (this) {
            ALL -> null
            RSS -> FeedType.RSS
            PODCAST -> FeedType.PODCAST
            YOUTUBE -> FeedType.YOUTUBE
            ARXIV -> FeedType.ARXIV
        }
}

@Serializable
data class FeedsFilterState(
    val statusFilter: FeedStatusFilter = FeedStatusFilter.ALL,
    val typeFilter: FeedTypeFilter = FeedTypeFilter.ALL,
    val showArchived: Boolean = false,
    val showFinished: Boolean = false,
    val searchQuery: String = "",
)
