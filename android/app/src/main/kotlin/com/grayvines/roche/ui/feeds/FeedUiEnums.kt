package com.grayvines.roche.ui.feeds

import com.grayvines.roche.model.FeedType

enum class FeedSortOrder(val label: String, val menuTag: String) {
    MOST_CONSUMED("Most consumed", "feeds_sort_consumed"),
    MOST_ENTRIES("Most entries", "feeds_sort_entries"),
    RECENTLY_UPDATED("Recently updated", "feeds_sort_updated"),
    ALPHABETICAL("A–Z", "feeds_sort_alpha"),
    UNREAD_FIRST("New first", "feeds_sort_unread"),
}

enum class FeedStatusFilter(val label: String) {
    ALL("All"),
    UNREAD("New"),
    ERRORS("Errors"),
}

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

enum class FeedListFilter(val label: String) {
    ALL("All"),
    UNREAD("New"),
    ERRORS("Errors"),
    RSS("RSS"),
    PODCAST("Podcasts"),
    YOUTUBE("YouTube"),
    ARXIV("arXiv"),
}
