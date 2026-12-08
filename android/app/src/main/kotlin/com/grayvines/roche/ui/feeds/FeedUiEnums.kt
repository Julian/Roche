package com.grayvines.roche.ui.feeds

enum class FeedSortOrder(val label: String) {
    ALPHABETICAL("Sort: A–Z"),
    UNREAD_FIRST("Sort: New First"),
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
    ARXIV("arXiv"),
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
