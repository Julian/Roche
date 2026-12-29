package com.grayvines.roche.data

import com.grayvines.roche.core.formatUtcMillisIso
import com.grayvines.roche.core.rocheAsyncTrace
import com.grayvines.roche.data.local.BatchDismissSummaryRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.getAudioQueueEntryIds
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.model.TagItem
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Locale

internal const val DEFAULT_INBOX_PAGE_SIZE = 150
internal const val BATCH_DISMISS_OLDER_THAN_7_DAYS = 7
internal const val BATCH_DISMISS_OLDER_THAN_30_DAYS = 30
internal const val MAX_DISMISS_BATCH_IDS = 100_000
private const val SQL_IN_CLAUSE_CHUNK_SIZE = 450

data class InboxBatchDismissSummary(
    val dismissibleCount: Int = 0,
    val olderThan7DaysCount: Int = 0,
    val olderThan30DaysCount: Int = 0,
    val protectedCount: Int = 0,
    val protectedOlderThan7DaysCount: Int = 0,
    val protectedOlderThan30DaysCount: Int = 0,
    val cutoff7dIso: String? = null,
    val cutoff30dIso: String? = null,
    val isDismissibleCapped: Boolean = false,
) {
    fun dismissibleCountFor(olderThanDays: Int?): Int =
        when (olderThanDays) {
            BATCH_DISMISS_OLDER_THAN_7_DAYS -> olderThan7DaysCount
            BATCH_DISMISS_OLDER_THAN_30_DAYS -> olderThan30DaysCount
            else -> dismissibleCount
        }

    fun protectedCountFor(olderThanDays: Int?): Int =
        when (olderThanDays) {
            BATCH_DISMISS_OLDER_THAN_7_DAYS -> protectedOlderThan7DaysCount
            BATCH_DISMISS_OLDER_THAN_30_DAYS -> protectedOlderThan30DaysCount
            else -> protectedCount
        }

    fun cutoffIsoFor(olderThanDays: Int?): String? =
        when (olderThanDays) {
            BATCH_DISMISS_OLDER_THAN_7_DAYS -> cutoff7dIso
            BATCH_DISMISS_OLDER_THAN_30_DAYS -> cutoff30dIso
            else -> null
        }
}

internal class InboxBatchDismissScopeKey
private constructor(
    val filter: InboxFilter,
    val formatFilter: InboxFormatFilter,
    val selectedFeedId: String?,
    val selectedTag: String?,
) {
    val supportsSummary: Boolean
        get() =
            selectedFeedId == null &&
                filter != InboxFilter.ARCHIVED &&
                filter != InboxFilter.FINISHED

    override fun equals(other: Any?): Boolean =
        this === other ||
            other is InboxBatchDismissScopeKey &&
                filter == other.filter &&
                formatFilter == other.formatFilter &&
                selectedFeedId == other.selectedFeedId &&
                selectedTag == other.selectedTag

    override fun hashCode(): Int {
        var result = filter.hashCode()
        result = HASH_MULTIPLIER * result + formatFilter.hashCode()
        result = HASH_MULTIPLIER * result + (selectedFeedId?.hashCode() ?: 0)
        result = HASH_MULTIPLIER * result + (selectedTag?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "InboxBatchDismissScopeKey(filter=$filter, formatFilter=$formatFilter, " +
            "selectedFeedId=$selectedFeedId, selectedTag=$selectedTag)"

    companion object {
        private const val HASH_MULTIPLIER = 31

        operator fun invoke(
            filter: InboxFilter = InboxFilter.UNREAD,
            formatFilter: InboxFormatFilter = InboxFormatFilter.ALL,
            selectedFeedId: String? = null,
            selectedTag: String? = null,
        ): InboxBatchDismissScopeKey =
            InboxBatchDismissScopeKey(
                filter = filter,
                formatFilter = formatFilter,
                selectedFeedId = selectedFeedId,
                selectedTag = selectedTag?.trim()?.lowercase(Locale.US)?.ifEmpty { null },
            )
    }
}

internal data class InboxWindowQuery(
    val filter: InboxFilter = InboxFilter.UNREAD,
    val formatFilter: InboxFormatFilter = InboxFormatFilter.ALL,
    val selectedFeedId: String? = null,
    val selectedTag: String? = null,
    val limit: Int = DEFAULT_INBOX_PAGE_SIZE,
)

internal fun InboxWindowQuery.toBatchDismissScopeKey(): InboxBatchDismissScopeKey =
    InboxBatchDismissScopeKey(
        filter = filter,
        formatFilter = formatFilter,
        selectedFeedId = selectedFeedId,
        selectedTag = selectedTag,
    )

internal data class InboxWindowData(
    val visibleEntries: List<InboxEntry> = emptyList(),
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val hasMore: Boolean = false,
    val hasAnyInScope: Boolean = false,
    val feeds: List<FeedItem> = emptyList(),
    val tags: List<TagItem> = emptyList(),
    val audioQueueEntryIds: List<String> = emptyList(),
    val batchDismissSummary: InboxBatchDismissSummary = InboxBatchDismissSummary(),
    val isBatchDismissSummaryLoaded: Boolean = true,
)

/**
 * Loads a narrow, SQL-filtered window of Inbox entries for the active scope/status/format without
 * pulling unrelated historical dismissed entries into memory.
 */
internal suspend fun loadInboxWindowData(
    dao: RocheDao,
    query: InboxWindowQuery,
    recentCache: RecentEntryCache,
    nowInstant: Instant = Instant.now(),
    includeBatchDismissSummary: Boolean = true,
    metadataCache: LightweightInboxMetadataCache? = null,
): InboxWindowData = dao.executeInReadTransaction {
    loadInboxWindowDataInTx(
        dao = dao,
        query = query,
        recentCache = recentCache,
        nowInstant = nowInstant,
        includeBatchDismissSummary = includeBatchDismissSummary,
        liveStamp = null,
        metadataCache = metadataCache,
    )
}

internal suspend fun loadInboxWindowDataWithStamp(
    dao: RocheDao,
    query: InboxWindowQuery,
    recentCache: RecentEntryCache?,
    nowInstant: Instant = Instant.now(),
    includeBatchDismissSummary: Boolean = true,
    metadataCache: LightweightInboxMetadataCache? = null,
): Pair<InboxWindowData, InboxInputStamp> = dao.executeInReadTransaction {
    val liveStamp = dao.getRepositoryStamp().toInboxInputStamp()
    val data =
        loadInboxWindowDataInTx(
            dao = dao,
            query = query,
            recentCache = recentCache,
            nowInstant = nowInstant,
            includeBatchDismissSummary = includeBatchDismissSummary,
            liveStamp = liveStamp,
            metadataCache = metadataCache,
        )
    data to liveStamp
}

private suspend fun loadInboxWindowDataInTx(
    dao: RocheDao,
    query: InboxWindowQuery,
    recentCache: RecentEntryCache?,
    nowInstant: Instant,
    includeBatchDismissSummary: Boolean,
    liveStamp: InboxInputStamp?,
    metadataCache: LightweightInboxMetadataCache?,
): InboxWindowData =
    rocheAsyncTrace("roche.inbox.loadWindow") {
        val safeLimit = query.limit.coerceAtLeast(1)
        val rawIds =
            rocheAsyncTrace("roche.inbox.queryIds") {
                queryInboxIdsForScope(dao, query, limit = safeLimit + 1)
            }
        val hasMore = rawIds.size > safeLimit
        val pageIds = if (hasMore) rawIds.subList(0, safeLimit) else rawIds
        val hasAnyInScope =
            pageIds.isNotEmpty() || hasAnyInInboxScope(dao, query.selectedFeedId, query.selectedTag)
        val batchDismissSummary =
            if (includeBatchDismissSummary) {
                queryBatchDismissSummaryForScope(dao, query.toBatchDismissScopeKey(), nowInstant)
            } else {
                InboxBatchDismissSummary()
            }
        val feedsAndTags =
            rocheAsyncTrace("roche.inbox.feedsAndTags") {
                loadLightweightFeedsAndTags(
                    dao = dao,
                    includeTagUnreadCounts = true,
                    liveStamp = liveStamp,
                    metadataCache = metadataCache,
                )
            }
        val audioQueueIds = dao.getAudioQueueEntryIds()
        val feedsById =
            feedsAndTags.feedsById.ifEmpty { feedsAndTags.feedRows.associateBy { it.id } }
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
            batchDismissSummary = batchDismissSummary,
            isBatchDismissSummaryLoaded = includeBatchDismissSummary,
        )
    }

internal suspend fun loadInboxBatchDismissSummary(
    dao: RocheDao,
    scope: InboxBatchDismissScopeKey,
    nowInstant: Instant = Instant.now(),
): InboxBatchDismissSummary = queryBatchDismissSummaryForScope(dao, scope, nowInstant)

internal suspend fun queryFeedBatchDismissSummary(
    dao: RocheDao,
    feedId: String,
    nowInstant: Instant = Instant.now(),
): InboxBatchDismissSummary {
    val cutoff7dIso = formatBatchDismissCutoffIso(nowInstant, BATCH_DISMISS_OLDER_THAN_7_DAYS)
    val cutoff30dIso = formatBatchDismissCutoffIso(nowInstant, BATCH_DISMISS_OLDER_THAN_30_DAYS)
    return dao.getFeedScopedBatchDismissSummary(
            feedId = feedId,
            starredOnly = false,
            formatMode = InboxFormatFilter.ALL.toSqlFormatMode(),
            cutoff7dIso = cutoff7dIso,
            cutoff30dIso = cutoff30dIso,
        )
        .toDomainSummary(cutoff7dIso = cutoff7dIso, cutoff30dIso = cutoff30dIso)
}

private suspend fun queryBatchDismissSummaryForScope(
    dao: RocheDao,
    scope: InboxBatchDismissScopeKey,
    nowInstant: Instant,
): InboxBatchDismissSummary {
    if (!scope.supportsSummary) {
        return InboxBatchDismissSummary()
    }
    return rocheAsyncTrace("roche.inbox.batchDismissSummary") {
        val cutoff7dIso = formatBatchDismissCutoffIso(nowInstant, BATCH_DISMISS_OLDER_THAN_7_DAYS)
        val cutoff30dIso = formatBatchDismissCutoffIso(nowInstant, BATCH_DISMISS_OLDER_THAN_30_DAYS)
        val formatMode = scope.formatFilter.toSqlFormatMode()
        val starredOnly = scope.filter == InboxFilter.STARRED
        val row =
            when {
                scope.selectedTag != null ->
                    dao.getTagScopedBatchDismissSummary(
                        tagName = scope.selectedTag,
                        starredOnly = starredOnly,
                        formatMode = formatMode,
                        cutoff7dIso = cutoff7dIso,
                        cutoff30dIso = cutoff30dIso,
                    )
                starredOnly ->
                    dao.getVisibleStarredBatchDismissSummary(
                        formatMode = formatMode,
                        cutoff7dIso = cutoff7dIso,
                        cutoff30dIso = cutoff30dIso,
                    )
                else ->
                    dao.getVisibleUnreadBatchDismissSummary(
                        formatMode = formatMode,
                        cutoff7dIso = cutoff7dIso,
                        cutoff30dIso = cutoff30dIso,
                    )
            }
        row.toDomainSummary(cutoff7dIso = cutoff7dIso, cutoff30dIso = cutoff30dIso)
    }
}

internal fun resolveBatchDismissCutoffIso(
    olderThanDays: Int?,
    cutoffIso: String? = null,
    nowInstant: Instant = Instant.now(),
): String? =
    cutoffIso?.trim()?.takeIf { it.isNotEmpty() }
        ?: olderThanDays?.takeIf { it > 0 }?.let { formatBatchDismissCutoffIso(nowInstant, it) }

private fun formatBatchDismissCutoffIso(nowInstant: Instant, days: Int): String =
    formatUtcMillisIso(nowInstant.minus(days.toLong(), ChronoUnit.DAYS))

private fun BatchDismissSummaryRow.toDomainSummary(
    cutoff7dIso: String,
    cutoff30dIso: String,
): InboxBatchDismissSummary =
    InboxBatchDismissSummary(
        dismissibleCount = dismissibleCount.coerceAtMost(MAX_DISMISS_BATCH_IDS),
        olderThan7DaysCount = olderThan7DaysCount.coerceAtMost(MAX_DISMISS_BATCH_IDS),
        olderThan30DaysCount = olderThan30DaysCount.coerceAtMost(MAX_DISMISS_BATCH_IDS),
        protectedCount = protectedCount,
        protectedOlderThan7DaysCount = protectedOlderThan7DaysCount,
        protectedOlderThan30DaysCount = protectedOlderThan30DaysCount,
        cutoff7dIso = cutoff7dIso,
        cutoff30dIso = cutoff30dIso,
        isDismissibleCapped = dismissibleCount > MAX_DISMISS_BATCH_IDS,
    )

internal suspend fun findMatchingUnreadIdsInDao(
    dao: RocheDao,
    filter: InboxFilter,
    formatFilter: InboxFormatFilter,
    selectedFeedId: String?,
    selectedTag: String?,
    searchQuery: String,
    optimisticFavorites: Map<String, Boolean>,
    olderThanDays: Int? = null,
    cutoffIso: String? = null,
    nowInstant: Instant = Instant.now(),
): List<String> {
    if (filter == InboxFilter.ARCHIVED || filter == InboxFilter.FINISHED) return emptyList()
    val effectiveCutoffIso = resolveBatchDismissCutoffIso(olderThanDays, cutoffIso, nowInstant)
    val afterStarFilter =
        if (filter == InboxFilter.STARRED && selectedFeedId == null && selectedTag == null) {
            findGlobalStarredBatchDismissibleIdsInDao(
                dao = dao,
                formatFilter = formatFilter,
                cutoffIso = effectiveCutoffIso,
                optimisticFavorites = optimisticFavorites,
            )
        } else {
            val unreadIds =
                queryBatchDismissibleIdsForScope(
                    dao = dao,
                    formatFilter = formatFilter,
                    selectedFeedId = selectedFeedId,
                    selectedTag = selectedTag,
                    cutoffIso = effectiveCutoffIso,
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

private suspend fun queryBatchDismissibleIdsForScope(
    dao: RocheDao,
    formatFilter: InboxFormatFilter,
    selectedFeedId: String?,
    selectedTag: String?,
    cutoffIso: String?,
    limit: Int,
): List<String> {
    val formatMode = formatFilter.toSqlFormatMode()
    return when {
        selectedTag != null ->
            dao.getTagScopedBatchDismissibleIds(
                tagName = selectedTag,
                formatMode = formatMode,
                cutoffIso = cutoffIso,
                limit = limit,
            )
        selectedFeedId != null ->
            dao.getFeedScopedBatchDismissibleIds(
                feedId = selectedFeedId,
                formatMode = formatMode,
                cutoffIso = cutoffIso,
                limit = limit,
            )
        else ->
            dao.getBatchDismissibleUnreadInboxIds(
                formatMode = formatMode,
                cutoffIso = cutoffIso,
                limit = limit,
            )
    }
}

private suspend fun findGlobalStarredBatchDismissibleIdsInDao(
    dao: RocheDao,
    formatFilter: InboxFormatFilter,
    cutoffIso: String?,
    optimisticFavorites: Map<String, Boolean>,
): List<String> {
    val formatMode = formatFilter.toSqlFormatMode()
    val persistedStarredUnread =
        dao.getBatchDismissibleStarredInboxIds(
                formatMode = formatMode,
                cutoffIso = cutoffIso,
                limit = MAX_DISMISS_BATCH_IDS,
            )
            .filterTo(LinkedHashSet()) { id -> optimisticFavorites[id] != false }
    if (optimisticFavorites.values.none { it }) return persistedStarredUnread.toList()
    val unreadIds =
        dao.getBatchDismissibleUnreadInboxIds(
            formatMode = formatMode,
            cutoffIso = cutoffIso,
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
