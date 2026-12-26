package com.grayvines.roche.data

import com.grayvines.roche.core.SORT_TITLE_COMPARATOR
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.mergeDiscussionLinkLists
import com.grayvines.roche.data.boards.findLiveBoardDiscussions
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.getAudioQueueEntryIds
import com.grayvines.roche.model.ReaderSimulcastBundle
import com.grayvines.roche.model.TagItem

internal const val SEARCH_BLANK_RECENT_PREVIEW_LIMIT = 100
internal const val SEARCH_RECENT_DIARY_LIMIT = 50

internal suspend fun loadStarredDomainDataFromDao(
    dao: RocheDao,
    recentEntries: RecentEntryCache,
): StarredDomainData = dao.executeInReadTransaction {
    val starredIds = dao.getStarredLiveEntryIds()
    val allStarredIds = dao.getActiveCollectionEntryIds(STARRED_COLLECTION_ID).toHashSet()
    val audioQueueIds = dao.getAudioQueueEntryIds()
    val subscribedFeedIds = dao.getAllSubscribedFeedIds().toHashSet()
    val idsToHydrate = (starredIds + audioQueueIds).distinct()
    val hydrated =
        hydratePreviewEntriesByIds(
            dao = dao,
            entryIds = idsToHydrate,
            preserveOrder = true,
            recentCache = recentEntries,
        )
    val byId = hydrated.associateBy { it.id }
    StarredDomainData(
        starredEntries = starredIds.mapNotNull { byId[it] },
        allStarredEntryIds = allStarredIds,
        entryById = byId,
        audioQueueEntryIds = audioQueueIds,
        subscribedFeedIds = subscribedFeedIds,
    )
}

internal suspend fun loadOfflineDomainDataFromDao(
    dao: RocheDao,
    recentEntries: RecentEntryCache,
    inFlightIds: Set<String>,
): OfflineDomainData = dao.executeInReadTransaction {
    val cachedIds = dao.getOfflineCachedEntryIds()
    val idsToHydrate = (cachedIds + inFlightIds).distinct()
    val hydrated =
        hydratePreviewEntriesByIds(
            dao = dao,
            entryIds = idsToHydrate,
            preserveOrder = true,
            recentCache = recentEntries,
        )
    val byId = hydrated.associateBy { it.id }
    OfflineDomainData(
        offlineEntries = cachedIds.mapNotNull { byId[it] },
        entryById = byId,
    )
}

internal suspend fun loadReaderDomainDataFromDao(
    dao: RocheDao,
    recentEntries: RecentEntryCache,
    targetEntryIds: Set<String>,
    selectedFeedId: String?,
): ReaderDomainData = dao.executeInReadTransaction {
    val audioQueueIds = dao.getAudioQueueEntryIds()
    val allIds = (targetEntryIds + audioQueueIds).distinct()
    val hydrated =
        hydratePreviewEntriesByIds(
            dao = dao,
            entryIds = allIds,
            preserveOrder = true,
            recentCache = recentEntries,
        )
    val byId = hydrated.associateByTo(HashMap(hydrated.size)) { it.id }
    val simulcastBundles = HashMap<String, ReaderSimulcastBundle>()
    for (targetId in targetEntryIds) {
        val base = byId[targetId] ?: continue
        val liveDiscussions = findLiveBoardDiscussions(dao, base.id, base.url)
        val enriched =
            if (liveDiscussions.isNotEmpty()) {
                base.copy(discussions = mergeDiscussionLinkLists(liveDiscussions, base.discussions))
            } else {
                base
            }
        byId[targetId] = enriched
        loadReaderSimulcastBundleFromDao(dao, targetId, enriched)?.let { bundle ->
            simulcastBundles[targetId] = bundle
            bundle.audioEntry?.let { byId.putIfAbsent(it.id, it) }
            bundle.videoEntry?.let { byId.putIfAbsent(it.id, it) }
        }
    }
    val referencedFeedIds =
        (byId.values.mapNotNull { it.feedId } + listOfNotNull(selectedFeedId)).distinct()
    val feeds =
        if (referencedFeedIds.isEmpty()) {
            emptyList()
        } else {
            dao.getFeedsByIds(referencedFeedIds).map { it.toDomainFeedItem(unreadCount = 0) }
        }
    val queueEntries = audioQueueIds.mapNotNull { id ->
        byId[id]?.takeIf { !it.isArchived && !it.isFinished && it.isPlayableAudio }
    }
    ReaderDomainData(
        entryById = byId,
        feeds = feeds,
        audioQueueEntryIds = audioQueueIds,
        queueEntries = queueEntries,
        selectedFeedTitle = selectedFeedId?.let { id -> feeds.firstOrNull { it.id == id }?.title },
        simulcastBundlesByEntryId = simulcastBundles,
    )
}

internal suspend fun loadSearchDomainDataFromDao(
    dao: RocheDao,
    catalog: CatalogStore,
    recentEntries: RecentEntryCache,
): SearchDomainData {
    val catalogSnap = catalog.getSnapshot()
    val recentDiary =
        catalog.loadDiaryPage(status = null, limit = SEARCH_RECENT_DIARY_LIMIT).entries
    return dao.executeInReadTransaction {
        val recentIds = dao.getRecentLiveInboxEntryIds(limit = SEARCH_BLANK_RECENT_PREVIEW_LIMIT)
        val audioQueueIds = dao.getAudioQueueEntryIds()
        val idsToHydrate = (recentIds + audioQueueIds).distinct()
        val hydrated =
            hydratePreviewEntriesByIds(
                dao = dao,
                entryIds = idsToHydrate,
                preserveOrder = true,
                recentCache = recentEntries,
            )
        val byId = hydrated.associateBy { it.id }
        val feedsAndTags = loadFeedsAndTagsDomainData(dao)
        val subscribedFeedIds = feedsAndTags.feeds.mapTo(HashSet()) { it.id }
        val totalLive = dao.countItems()
        SearchDomainData(
            recentEntries = recentIds.mapNotNull { byId[it] },
            entryById = byId,
            feeds = feedsAndTags.feeds,
            feedsLoaded = true,
            tags = feedsAndTags.tags,
            audioQueueEntryIds = audioQueueIds,
            catalog = catalogSnap.copy(recentDiaryEntries = recentDiary),
            subscribedFeedIds = subscribedFeedIds,
            totalLiveEntryCount = totalLive,
        )
    }
}

internal suspend fun loadPlaybackAudioDataFromDao(
    dao: RocheDao,
    recentEntries: RecentEntryCache,
    currentEntryId: String?,
): PlaybackAudioData = dao.executeInReadTransaction {
    val queueIds = dao.getAudioQueueEntryIds()
    val idsToHydrate = (queueIds + listOfNotNull(currentEntryId)).distinct()
    val hydrated =
        hydratePreviewEntriesByIds(
            dao = dao,
            entryIds = idsToHydrate,
            preserveOrder = true,
            recentCache = recentEntries,
        )
    val feedIds = hydrated.mapNotNull { it.feedId }.distinct()
    val feeds: List<FeedRow> = if (feedIds.isEmpty()) emptyList() else dao.getFeedsByIds(feedIds)
    PlaybackAudioData(
        audioQueueEntryIds = queueIds,
        entries = hydrated,
        feeds = feeds.map { it.toDomainFeedItem(unreadCount = 0) },
    )
}

internal suspend fun loadEntryContextModalDataFromDao(
    dao: RocheDao,
    recentEntries: RecentEntryCache,
    entryId: String,
): EntryContextModalData = dao.executeInReadTransaction {
    val rawEntry =
        hydratePreviewEntriesByIds(
                dao = dao,
                entryIds = listOf(entryId),
                preserveOrder = true,
                recentCache = recentEntries,
            )
            .firstOrNull()
    val entry = rawEntry?.let { base ->
        val liveDiscussions = findLiveBoardDiscussions(dao, base.id, base.url)
        if (liveDiscussions.isNotEmpty()) {
            base.copy(discussions = mergeDiscussionLinkLists(liveDiscussions, base.discussions))
        } else {
            base
        }
    }
    val feedsAndTags = loadLightweightFeedsAndTags(dao, includeTagUnreadCounts = false)
    val audioQueueIds = dao.getAudioQueueEntryIds()
    val isInWant = dao.getWantEntryIdsIn(listOf(entryId)).isNotEmpty()
    EntryContextModalData(
        entry = entry,
        feeds = feedsAndTags.feeds,
        tags = feedsAndTags.tags,
        audioQueueEntryIds = audioQueueIds,
        isInWantQueue = isInWant,
    )
}

internal suspend fun loadFeedContextModalDataFromDao(
    dao: RocheDao,
    feedId: String,
): FeedContextModalData = dao.executeInReadTransaction {
    val feedRow = dao.getFeedById(feedId)
    val unreadCount = if (feedRow != null) dao.getUnarchivedItemIdsForFeed(feedId).size else 0
    val dismissSummary =
        if (feedRow != null) {
            queryFeedBatchDismissSummary(dao, feedId)
        } else {
            InboxBatchDismissSummary()
        }
    val feed = feedRow?.toDomainFeedItem(unreadCount = unreadCount)
    val tags =
        dao.getAllTags()
            .map { TagItem(id = it.id, name = it.name, unreadCount = 0) }
            .sortedWith(
                compareBy<TagItem, String>(SORT_TITLE_COMPARATOR) { it.name }.thenBy { it.name }
            )
    FeedContextModalData(
        feed = feed,
        tags = tags,
        batchDismissSummary = dismissSummary,
    )
}
