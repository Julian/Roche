package com.grayvines.roche.ui.feeds

import com.grayvines.roche.core.SORT_TITLE_COMPARATOR
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.ui.components.formatIntegerCount

private const val SUBTITLE_SEPARATOR = " · "

internal fun filterAndSortFeeds(
    activeFeeds: List<FeedItem>,
    archivedFeeds: List<FeedItem>,
    filter: FeedListFilter,
    sortOrder: FeedSortOrder,
    showArchived: Boolean,
): List<FeedItem> {
    val status =
        when (filter) {
            FeedListFilter.UNREAD -> FeedStatusFilter.UNREAD
            FeedListFilter.ERRORS -> FeedStatusFilter.ERRORS
            else -> FeedStatusFilter.ALL
        }
    val type =
        when (filter) {
            FeedListFilter.RSS -> FeedTypeFilter.RSS
            FeedListFilter.PODCAST -> FeedTypeFilter.PODCAST
            FeedListFilter.YOUTUBE -> FeedTypeFilter.YOUTUBE
            FeedListFilter.ARXIV -> FeedTypeFilter.ARXIV
            else -> FeedTypeFilter.ALL
        }
    return filterAndSortFeeds(
        activeFeeds = activeFeeds,
        archivedFeeds = archivedFeeds,
        statusFilter = status,
        typeFilter = type,
        searchQuery = "",
        sortOrder = sortOrder,
        showArchived = showArchived,
    )
}

internal fun filterAndSortFeeds(
    activeFeeds: List<FeedItem>,
    archivedFeeds: List<FeedItem>,
    statusFilter: FeedStatusFilter,
    typeFilter: FeedTypeFilter,
    searchQuery: String = "",
    sortOrder: FeedSortOrder = FeedSortOrder.MOST_CONSUMED,
    showArchived: Boolean = false,
): List<FeedItem> {
    val normalizedQuery = searchQuery.trim()
    val filteredActive =
        sortFeeds(
            activeFeeds.filter {
                it.matchesComposableFilters(statusFilter, typeFilter, normalizedQuery)
            },
            sortOrder,
        )
    if (!showArchived) return filteredActive
    val filteredArchived =
        sortFeeds(
            archivedFeeds.filter {
                it.matchesComposableFilters(statusFilter, typeFilter, normalizedQuery)
            },
            sortOrder,
        )
    return filteredActive + filteredArchived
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
        matchesFeedSearch(normalizedQuery)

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

private fun FeedItem.matchesFeedSearch(normalizedQuery: String): Boolean {
    if (normalizedQuery.isEmpty()) return true
    return title.contains(normalizedQuery, ignoreCase = true) ||
        url.contains(normalizedQuery, ignoreCase = true) ||
        siteUrl?.contains(normalizedQuery, ignoreCase = true) == true ||
        displayDomain.contains(normalizedQuery, ignoreCase = true)
}
