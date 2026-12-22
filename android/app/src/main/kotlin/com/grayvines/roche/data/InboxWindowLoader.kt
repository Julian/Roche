package com.grayvines.roche.data

import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.getAudioQueueEntryIds
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.model.TagItem

internal const val DEFAULT_INBOX_PAGE_SIZE = 150
private const val MAX_DISMISS_BATCH_IDS = 100_000
private const val SQL_IN_CLAUSE_CHUNK_SIZE = 450

internal data class InboxWindowQuery(
    val filter: InboxFilter = InboxFilter.UNREAD,
    val formatFilter: InboxFormatFilter = InboxFormatFilter.ALL,
    val selectedFeedId: String? = null,
    val selectedTag: String? = null,
    val limit: Int = DEFAULT_INBOX_PAGE_SIZE,
)

internal data class InboxWindowData(
    val visibleEntries: List<InboxEntry> = emptyList(),
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val hasMore: Boolean = false,
    val hasAnyInScope: Boolean = false,
    val feeds: List<FeedItem> = emptyList(),
    val tags: List<TagItem> = emptyList(),
    val audioQueueEntryIds: List<String> = emptyList(),
)

/**
 * Loads a narrow, SQL-filtered window of Inbox entries for the active scope/status/format without
 * pulling unrelated historical dismissed entries into memory.
 */
internal suspend fun loadInboxWindowData(
    dao: RocheDao,
    query: InboxWindowQuery,
    recentCache: RecentEntryCache,
): InboxWindowData = dao.executeInReadTransaction {
    val safeLimit = query.limit.coerceAtLeast(1)
    val rawIds = queryInboxIdsForScope(dao, query, limit = safeLimit + 1)
    val hasMore = rawIds.size > safeLimit
    val pageIds = if (hasMore) rawIds.subList(0, safeLimit) else rawIds
    val hasAnyInScope =
        pageIds.isNotEmpty() || hasAnyInInboxScope(dao, query.selectedFeedId, query.selectedTag)
    val feedsAndTags = loadFeedsAndTagsDomainData(dao)
    val audioQueueIds = dao.getAudioQueueEntryIds()
    val feedsById = dao.getAllFeeds().associateBy { it.id }
    val allIdsToHydrate = (pageIds + audioQueueIds).distinct()
    val hydrated =
        hydratePreviewEntriesByIds(
            dao = dao,
            entryIds = allIdsToHydrate,
            knownFeedsById = feedsById,
            preserveOrder = true,
            recentCache = recentCache,
        )
    val byId = hydrated.associateBy { it.id }
    val visibleEntries = pageIds.mapNotNull { byId[it] }
    InboxWindowData(
        visibleEntries = visibleEntries,
        entryById = byId,
        hasMore = hasMore,
        hasAnyInScope = hasAnyInScope,
        feeds = feedsAndTags.feeds,
        tags = feedsAndTags.tags,
        audioQueueEntryIds = audioQueueIds,
    )
}

internal suspend fun findMatchingUnreadIdsInDao(
    dao: RocheDao,
    filter: InboxFilter,
    formatFilter: InboxFormatFilter,
    selectedFeedId: String?,
    selectedTag: String?,
    searchQuery: String,
    optimisticFavorites: Map<String, Boolean>,
): List<String> {
    if (filter == InboxFilter.ARCHIVED || filter == InboxFilter.FINISHED) return emptyList()
    val afterStarFilter =
        if (filter == InboxFilter.STARRED && selectedFeedId == null && selectedTag == null) {
            findGlobalStarredUnreadIdsInDao(dao, formatFilter, optimisticFavorites)
        } else {
            val unreadIds =
                queryInboxIdsForScope(
                    dao = dao,
                    query =
                        InboxWindowQuery(
                            filter = InboxFilter.UNREAD,
                            formatFilter = formatFilter,
                            selectedFeedId = selectedFeedId,
                            selectedTag = selectedTag,
                        ),
                    limit = MAX_DISMISS_BATCH_IDS,
                )
            if (unreadIds.isEmpty()) {
                emptyList()
            } else if (filter == InboxFilter.STARRED) {
                filterIdsByEffectiveStar(dao, unreadIds, optimisticFavorites)
            } else {
                unreadIds
            }
        }
    val cleanQuery = searchQuery.trim().lowercase()
    if (cleanQuery.isEmpty() || afterStarFilter.isEmpty()) return afterStarFilter
    return hydratePreviewEntriesByIds(dao, afterStarFilter)
        .filter { matchesSearchQuery(it, cleanQuery) }
        .map { it.id }
}

private suspend fun findGlobalStarredUnreadIdsInDao(
    dao: RocheDao,
    formatFilter: InboxFormatFilter,
    optimisticFavorites: Map<String, Boolean>,
): List<String> {
    val persistedStarredUnread =
        dao.getVisibleStarredUnreadInboxIds(
                formatMode = formatFilter.toSqlFormatMode(),
                limit = MAX_DISMISS_BATCH_IDS,
            )
            .filterTo(LinkedHashSet()) { id -> optimisticFavorites[id] != false }
    if (optimisticFavorites.values.none { it }) return persistedStarredUnread.toList()
    val unreadIds =
        dao.getVisibleUnreadInboxIds(
            formatMode = formatFilter.toSqlFormatMode(),
            limit = MAX_DISMISS_BATCH_IDS,
        )
    for (id in unreadIds) {
        if (optimisticFavorites[id] == true) {
            persistedStarredUnread.add(id)
        }
    }
    return persistedStarredUnread.toList()
}

private suspend fun filterIdsByEffectiveStar(
    dao: RocheDao,
    ids: List<String>,
    optimisticFavorites: Map<String, Boolean>,
): List<String> {
    val persistedStarred = HashSet<String>()
    for (chunk in ids.chunked(SQL_IN_CLAUSE_CHUNK_SIZE)) {
        persistedStarred.addAll(dao.getStarredEntryIdsIn(chunk))
    }
    return ids.filter { id -> optimisticFavorites[id] ?: (id in persistedStarred) }
}

private suspend fun queryInboxIdsForScope(
    dao: RocheDao,
    query: InboxWindowQuery,
    limit: Int,
): List<String> {
    val statusMode = query.filter.toSqlStatusMode()
    val formatMode = query.formatFilter.toSqlFormatMode()
    return when {
        query.selectedTag != null ->
            dao.getTagScopedInboxIds(
                tagName = query.selectedTag,
                statusMode = statusMode,
                formatMode = formatMode,
                limit = limit,
            )
        query.selectedFeedId != null ->
            dao.getFeedScopedInboxIds(
                feedId = query.selectedFeedId,
                statusMode = statusMode,
                formatMode = formatMode,
                limit = limit,
            )
        else -> queryUnscopedInboxIds(dao, query.filter, statusMode, formatMode, limit)
    }
}

private suspend fun queryUnscopedInboxIds(
    dao: RocheDao,
    filter: InboxFilter,
    statusMode: String,
    formatMode: String,
    limit: Int,
): List<String> =
    when (filter) {
        InboxFilter.UNREAD -> dao.getVisibleUnreadInboxIds(formatMode = formatMode, limit = limit)
        InboxFilter.STARRED -> dao.getVisibleStarredInboxIds(formatMode = formatMode, limit = limit)
        InboxFilter.FINISHED ->
            dao.getVisibleFinishedInboxIds(formatMode = formatMode, limit = limit)
        InboxFilter.ARCHIVED,
        InboxFilter.ALL ->
            dao.getVisibleRecentInboxIds(
                statusMode = statusMode,
                formatMode = formatMode,
                limit = limit,
            )
    }

private suspend fun hasAnyInInboxScope(
    dao: RocheDao,
    selectedFeedId: String?,
    selectedTag: String?,
): Boolean =
    when {
        selectedTag != null -> dao.hasAnyTagScopedInboxItem(selectedTag)
        selectedFeedId != null -> dao.hasAnyFeedScopedInboxItem(selectedFeedId)
        else -> dao.hasAnyVisibleInboxItem()
    }

internal fun InboxFilter.toSqlStatusMode(): String =
    when (this) {
        InboxFilter.UNREAD -> "unread"
        InboxFilter.FINISHED -> "finished"
        InboxFilter.ARCHIVED -> "archived"
        InboxFilter.STARRED -> "starred"
        InboxFilter.ALL -> "all"
    }

internal fun InboxFormatFilter.toSqlFormatMode(): String =
    when (this) {
        InboxFormatFilter.ALL -> "all"
        InboxFormatFilter.ARTICLES -> "articles"
        InboxFormatFilter.PAPERS -> "papers"
        InboxFormatFilter.VIDEOS -> "videos"
        InboxFormatFilter.PODCASTS -> "podcasts"
        InboxFormatFilter.AUDIO -> "audio"
    }
