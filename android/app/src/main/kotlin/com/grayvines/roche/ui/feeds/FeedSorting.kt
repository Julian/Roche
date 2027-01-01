package com.grayvines.roche.ui.feeds

import com.grayvines.roche.core.SORT_TITLE_COMPARATOR
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.data.matchesFeedSearch
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedSortOrder
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.ui.components.formatIntegerCount

private const val SUBTITLE_SEPARATOR = " · "

internal fun filterAndSortFeeds(
    activeFeeds: List<FeedItem>,
    archivedFeeds: List<FeedItem>,
    statusFilter: FeedStatusFilter,
    typeFilter: FeedTypeFilter,
    searchQuery: String = "",
    sortOrder: FeedSortOrder = FeedSortOrder.MOST_CONSUMED,
    showArchived: Boolean = false,
    showFinished: Boolean = false,
): List<FeedItem> {
    val normalizedQuery = searchQuery.trim()
    val (finishedActive, ongoingActive) = activeFeeds.partition { it.isFinishedPodcast }
    val filteredOngoing =
        sortFeeds(
            ongoingActive.filter {
                it.matchesComposableFilters(statusFilter, typeFilter, normalizedQuery)
            },
            sortOrder,
        )
    val includeFinished = showFinished || statusFilter == FeedStatusFilter.ERRORS
    val filteredFinished =
        if (includeFinished) {
            sortFeeds(
                finishedActive.filter {
                    it.matchesComposableFilters(statusFilter, typeFilter, normalizedQuery)
                },
                sortOrder,
            )
        } else {
            emptyList()
        }
    val filteredArchived =
        if (showArchived) {
            sortFeeds(
                archivedFeeds.filter {
                    it.matchesComposableFilters(statusFilter, typeFilter, normalizedQuery)
                },
                sortOrder,
            )
        } else {
            emptyList()
        }
    return filteredOngoing + filteredFinished + filteredArchived
}

internal data class FeedSections(
    val ongoing: List<FeedItem>,
    val finished: List<FeedItem>,
    val archived: List<FeedItem>,
)

internal fun partitionFeedSections(feeds: List<FeedItem>): FeedSections {
    val ongoing = mutableListOf<FeedItem>()
    val finished = mutableListOf<FeedItem>()
    val archived = mutableListOf<FeedItem>()
    for (feed in feeds) {
        when {
            feed.isArchived -> archived.add(feed)
            feed.isFinishedPodcast -> finished.add(feed)
            else -> ongoing.add(feed)
        }
    }
    return FeedSections(ongoing = ongoing, finished = finished, archived = archived)
}

internal fun countHiddenFinishedPodcastMatches(
    activeFeeds: List<FeedItem>,
    statusFilter: FeedStatusFilter,
    typeFilter: FeedTypeFilter,
    searchQuery: String,
    showFinished: Boolean,
): Int {
    if (showFinished || statusFilter == FeedStatusFilter.ERRORS) return 0
    val normalizedQuery = searchQuery.trim()
    return activeFeeds.count { feed ->
        feed.isFinishedPodcast &&
            feed.matchesComposableFilters(statusFilter, typeFilter, normalizedQuery)
    }
}

internal fun sortFeeds(feeds: List<FeedItem>, sortOrder: FeedSortOrder): List<FeedItem> =
    feeds.sortedWith(feedSortComparator(sortOrder))

internal fun formatFeedRowSubtitle(feed: FeedItem, includeUnread: Boolean = false): String =
    buildList {
        if (feed.displayDomain.isNotBlank()) {
            add(feed.displayDomain)
        }
        if (includeUnread && feed.unreadCount > 0) {
            add("${formatIntegerCount(feed.unreadCount)} new")
        }
        if (feed.consumedCount > 0) {
            add("${formatIntegerCount(feed.consumedCount)} consumed")
        }
        if (feed.entryCount > 0) {
            val noun = if (feed.entryCount == 1) "entry" else "entries"
            add("${formatIntegerCount(feed.entryCount)} $noun")
        }
    }
    .joinToString(SUBTITLE_SEPARATOR)

private fun feedSortComparator(sortOrder: FeedSortOrder): Comparator<FeedItem> {
    val alpha =
        compareBy<FeedItem, String>(SORT_TITLE_COMPARATOR) { it.title }
            .thenBy { it.title }
            .thenBy { it.id }
    return when (sortOrder) {
        FeedSortOrder.MOST_CONSUMED ->
            compareByDescending<FeedItem> { it.consumedCount }
                .thenByDescending { it.entryCount }
                .then(alpha)
        FeedSortOrder.MOST_ENTRIES ->
            compareByDescending<FeedItem> { it.entryCount }
                .thenByDescending { it.consumedCount }
                .then(alpha)
        FeedSortOrder.RECENTLY_UPDATED ->
            Comparator<FeedItem> { a, b ->
                    compareOptionalIsoDescending(a.latestEntryAt, b.latestEntryAt)
                }
                .thenComparator { a, b ->
                    compareOptionalIsoDescending(a.lastPolled, b.lastPolled)
                }
                .then(alpha)
        FeedSortOrder.RECENTLY_SUBSCRIBED ->
            Comparator<FeedItem> { a, b ->
                    compareOptionalIsoDescending(a.createdAt, b.createdAt)
                }
                .then(alpha)
        FeedSortOrder.ALPHABETICAL -> alpha
        FeedSortOrder.UNREAD_FIRST ->
            compareByDescending<FeedItem> { it.unreadCount }
                .thenByDescending { it.consumedCount }
                .then(alpha)
    }
}

private fun compareOptionalIsoDescending(a: String?, b: String?): Int {
    val instA = parseIsoInstant(a)
    val instB = parseIsoInstant(b)
    return when {
        instA == null && instB == null -> 0
        instA == null -> 1
        instB == null -> -1
        else -> instB.compareTo(instA)
    }
}

private fun FeedItem.matchesComposableFilters(
    statusFilter: FeedStatusFilter,
    typeFilter: FeedTypeFilter,
    normalizedQuery: String,
): Boolean =
    matchesFeedStatus(statusFilter) &&
        matchesFeedType(typeFilter) &&
        matchesFeedSearch(this, normalizedQuery)

private fun FeedItem.matchesFeedStatus(statusFilter: FeedStatusFilter): Boolean =
    when (statusFilter) {
        FeedStatusFilter.ALL -> true
        FeedStatusFilter.UNREAD -> unreadCount > 0
        FeedStatusFilter.ERRORS -> isActive && hasPollError
    }

private fun FeedItem.matchesFeedType(typeFilter: FeedTypeFilter): Boolean =
    when (typeFilter) {
        FeedTypeFilter.ALL -> true
        FeedTypeFilter.RSS -> feedType == FeedType.RSS
        FeedTypeFilter.PODCAST -> feedType == FeedType.PODCAST
        FeedTypeFilter.YOUTUBE -> feedType == FeedType.YOUTUBE
        FeedTypeFilter.ARXIV -> feedType == FeedType.ARXIV
    }
