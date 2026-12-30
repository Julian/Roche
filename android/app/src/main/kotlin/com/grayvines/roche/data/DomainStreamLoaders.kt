package com.grayvines.roche.data

import com.grayvines.roche.core.SORT_TITLE_COMPARATOR
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.mergeDiscussionLinkLists
import com.grayvines.roche.data.boards.findLiveBoardDiscussions
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.getAudioQueueEntryIds
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.ReaderRebroadcastBundle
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
    targetSpec: ReaderTargetSpec,
    selectedFeedId: String?,
): ReaderDomainData = dao.executeInReadTransaction {
    val audioQueueIds = dao.getAudioQueueEntryIds()
    val allIds = (targetSpec.targetIds + audioQueueIds).distinct()
    val hydrated =
        hydratePreviewEntriesByIds(
            dao = dao,
            entryIds = allIds,
            preserveOrder = true,
            recentCache = recentEntries,
        )
    val byId = hydrated.associateByTo(HashMap(hydrated.size)) { it.id }
    val simulcastBundles = HashMap<String, ReaderSimulcastBundle>()
    val rebroadcastBundles = HashMap<String, ReaderRebroadcastBundle>()
    val resolvedReaderId =
        targetSpec.readerEntryId?.let { readerId ->
            hydrateActiveReaderTarget(
                dao = dao,
                readerId = readerId,
                requestedId = targetSpec.readerRequestedEntryId ?: readerId,
                exactEdition = targetSpec.exactEdition,
                byId = byId,
                simulcastBundles = simulcastBundles,
                rebroadcastBundles = rebroadcastBundles,
            )
        }
    val playerId = targetSpec.playerEntryId
    if (playerId != null && playerId != targetSpec.readerEntryId && playerId != resolvedReaderId) {
        hydrateBackgroundPlayerTarget(
            dao = dao,
            playerId = playerId,
            byId = byId,
            simulcastBundles = simulcastBundles,
            rebroadcastBundles = rebroadcastBundles,
        )
    }
    val feeds = loadReferencedFeedsInDao(dao, byId, selectedFeedId)
    val queueEntries = audioQueueIds.mapNotNull { id ->
        byId[id]?.takeIf { !it.isArchived && !it.isFinished && it.isPlayableAudio }
    }
    ReaderDomainData(
        entryById = byId,
        feeds = feeds,
        audioQueueEntryIds = audioQueueIds,
        queueEntries = queueEntries,
        selectedFeedTitle = selectedFeedId?.let { id -> feeds.firstOrNull { it.id == id }?.title },
        previousReaderTitle = resolvePreviousReaderTitleInDao(dao, targetSpec, byId),
        previousBoardTitle = targetSpec.previousBoardId?.let { dao.getBoardById(it)?.title },
        simulcastBundlesByEntryId = simulcastBundles,
        rebroadcastBundlesByEntryId = rebroadcastBundles,
        foundInLinksByEntryId =
            resolveReaderGroupFoundInLinksInDao(
                dao = dao,
                targetSpec = targetSpec,
                resolvedReaderId = resolvedReaderId,
                simulcastBundles = simulcastBundles,
                rebroadcastBundles = rebroadcastBundles,
                byId = byId,
            ),
    )
}

private suspend fun loadReferencedFeedsInDao(
    dao: RocheDao,
    byId: Map<String, com.grayvines.roche.model.InboxEntry>,
    selectedFeedId: String?,
): List<com.grayvines.roche.model.FeedItem> {
    val referencedFeedIds =
        (byId.values.mapNotNull { it.feedId } + listOfNotNull(selectedFeedId)).distinct()
    return if (referencedFeedIds.isEmpty()) {
        emptyList()
    } else {
        dao.getFeedsByIds(referencedFeedIds).map { it.toDomainFeedItem(unreadCount = 0) }
    }
}

private suspend fun resolvePreviousReaderTitleInDao(
    dao: RocheDao,
    targetSpec: ReaderTargetSpec,
    byId: Map<String, com.grayvines.roche.model.InboxEntry>,
): String? {
    val prevId = targetSpec.previousReaderEntryId ?: return null
    return byId[prevId]?.title ?: dao.getEntryTitlesByIds(listOf(prevId)).firstOrNull()?.title
}

@Suppress("LongParameterList")
private suspend fun hydrateActiveReaderTarget(
    dao: RocheDao,
    readerId: String,
    requestedId: String,
    exactEdition: Boolean,
    byId: HashMap<String, com.grayvines.roche.model.InboxEntry>,
    simulcastBundles: HashMap<String, ReaderSimulcastBundle>,
    rebroadcastBundles: HashMap<String, ReaderRebroadcastBundle>,
): String? {
    val base = byId[readerId] ?: return null
    val enriched = attachLiveBoardDiscussions(dao, base)
    byId[readerId] = enriched
    val rawProjectedReb =
        loadReaderRebroadcastBundleFromDao(
            dao = dao,
            requestedEntryId = requestedId,
            exactEdition = exactEdition,
            openedEntryOverride = enriched,
            openedEntryId = readerId,
            applyFallbackProse = false,
        )
    val preProseEntry =
        if (rawProjectedReb != null) {
            if (rawProjectedReb.resolvedEntry.id != readerId) {
                attachLiveBoardDiscussions(dao, rawProjectedReb.resolvedEntry)
            } else {
                rawProjectedReb.resolvedEntry
            }
        } else {
            enriched
        }
    val simulcastBundle = loadReaderSimulcastBundleFromDao(dao, preProseEntry.id, preProseEntry)
    val finalProjectedReb = rawProjectedReb?.let { proj ->
        val withDiscussions = proj.copy(resolvedEntry = preProseEntry)
        if (simulcastBundle?.richerProseHtml == null) {
            applyRebroadcastFallbackProse(withDiscussions)
        } else {
            withDiscussions
        }
    }
    val effectiveEntry = finalProjectedReb?.resolvedEntry ?: preProseEntry
    byId[effectiveEntry.id] = effectiveEntry
    if (finalProjectedReb != null) {
        rebroadcastBundles[readerId] = finalProjectedReb.bundle
        rebroadcastBundles[effectiveEntry.id] = finalProjectedReb.bundle
        if (requestedId != readerId && requestedId != effectiveEntry.id) {
            rebroadcastBundles[requestedId] = finalProjectedReb.bundle
        }
    }
    if (simulcastBundle != null) {
        simulcastBundles[effectiveEntry.id] = simulcastBundle
        if (effectiveEntry.id != readerId) {
            simulcastBundles[readerId] = simulcastBundle
        }
        simulcastBundle.audioEntry?.let { byId.putIfAbsent(it.id, it) }
        simulcastBundle.videoEntry?.let { byId.putIfAbsent(it.id, it) }
    }
    return effectiveEntry.id
}

private suspend fun hydrateBackgroundPlayerTarget(
    dao: RocheDao,
    playerId: String,
    byId: HashMap<String, com.grayvines.roche.model.InboxEntry>,
    simulcastBundles: HashMap<String, ReaderSimulcastBundle>,
    rebroadcastBundles: HashMap<String, ReaderRebroadcastBundle>,
) {
    val base = byId[playerId] ?: return
    val enriched = attachLiveBoardDiscussions(dao, base)
    byId[playerId] = enriched
    val rawProjectedReb =
        loadReaderRebroadcastBundleFromDao(
            dao = dao,
            requestedEntryId = playerId,
            exactEdition = true,
            openedEntryOverride = enriched,
            openedEntryId = playerId,
            applyFallbackProse = false,
        )
    val preProseEntry = rawProjectedReb?.resolvedEntry ?: enriched
    val simulcastBundle = loadReaderSimulcastBundleFromDao(dao, preProseEntry.id, preProseEntry)
    val finalProjectedReb = rawProjectedReb?.let { proj ->
        if (simulcastBundle?.richerProseHtml == null) {
            applyRebroadcastFallbackProse(proj)
        } else {
            proj
        }
    }
    val effectiveEntry = finalProjectedReb?.resolvedEntry ?: preProseEntry
    byId[playerId] = effectiveEntry
    if (finalProjectedReb != null) {
        rebroadcastBundles.putIfAbsent(playerId, finalProjectedReb.bundle)
    }
    if (simulcastBundle != null) {
        simulcastBundles.putIfAbsent(playerId, simulcastBundle)
        simulcastBundle.audioEntry?.let { byId.putIfAbsent(it.id, it) }
        simulcastBundle.videoEntry?.let { byId.putIfAbsent(it.id, it) }
    }
}

private suspend fun attachLiveBoardDiscussions(
    dao: RocheDao,
    entry: com.grayvines.roche.model.InboxEntry,
): com.grayvines.roche.model.InboxEntry {
    val liveDiscussions = findLiveBoardDiscussions(dao, entry.id, entry.url)
    return if (liveDiscussions.isNotEmpty()) {
        entry.copy(discussions = mergeDiscussionLinkLists(liveDiscussions, entry.discussions))
    } else {
        entry
    }
}

internal suspend fun loadSearchDomainDataFromDao(
    dao: RocheDao,
    catalog: CatalogStore,
    recentEntries: RecentEntryCache,
    feedStatsCache: FeedStatsCache? = null,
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
        val statsStamp = feedStatsCache?.let { dao.getRepositoryStamp().toFeedStatsStamp() }
        val cachedStats = statsStamp?.let { feedStatsCache.get(it) }
        val (feedsAndTags, computedStats) =
            loadFeedsAndTagsDomainDataWithStats(dao, preloadedFeedStatsById = cachedStats)
        if (statsStamp != null && cachedStats == null) {
            feedStatsCache.put(statsStamp, computedStats)
        }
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
    feedStatsCache: FeedStatsCache? = null,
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
    val feedsWithAffinity =
        overlayEntryContextFeedStats(dao, feedsAndTags.feeds, entry?.feedId, feedStatsCache)
    val audioQueueIds = dao.getAudioQueueEntryIds()
    val isInWant = dao.getWantEntryIdsIn(listOf(entryId)).isNotEmpty()
    val foundInLinks = entry?.let { resolveContextEntryFoundInLinksInDao(dao, it.id) }.orEmpty()
    EntryContextModalData(
        entry = entry,
        feeds = feedsWithAffinity,
        tags = feedsAndTags.tags,
        audioQueueEntryIds = audioQueueIds,
        isInWantQueue = isInWant,
        foundInLinks = foundInLinks,
    )
}

private suspend fun overlayEntryContextFeedStats(
    dao: RocheDao,
    feeds: List<FeedItem>,
    entryFeedId: String?,
    feedStatsCache: FeedStatsCache?,
): List<FeedItem> {
    if (feeds.isEmpty()) return feeds
    val cached = feedStatsCache?.getForAffinity(dao.getRepositoryStamp().toFeedAffinityStamp())
    if (cached != null) {
        return overlayFeedStats(feeds, cached)
    }
    if (entryFeedId.isNullOrBlank()) return feeds
    val singleFeedStats = dao.getFeedStatsByIds(listOf(entryFeedId)).associateBy { it.id }
    return overlayFeedStats(feeds, singleFeedStats)
}

internal suspend fun loadFeedContextModalDataFromDao(
    dao: RocheDao,
    feedId: String,
    feedStatsCache: FeedStatsCache? = null,
): FeedContextModalData = dao.executeInReadTransaction {
    val feedRow = dao.getFeedById(feedId)
    val unreadCount = if (feedRow != null) dao.getUnarchivedItemIdsForFeed(feedId).size else 0
    val dismissSummary =
        if (feedRow != null) {
            queryFeedBatchDismissSummary(dao, feedId)
        } else {
            InboxBatchDismissSummary()
        }
    val feedStats = feedRow?.let {
        val cached = feedStatsCache?.getAtLeast(dao.getRepositoryStamp().toFeedStatsStamp())
        if (cached != null) {
            cached[feedId]
        } else {
            dao.getFeedStatsByIds(listOf(feedId)).firstOrNull()
        }
    }
    val feed =
        feedRow?.toDomainFeedItem(
            unreadCount = unreadCount,
            consumedCount = feedStats?.consumedCount ?: 0,
            entryCount = feedStats?.entryCount ?: 0,
            latestEntryAt = feedStats?.latestEntryAt,
        )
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
