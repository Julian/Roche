package com.grayvines.roche.data

import com.grayvines.roche.core.SORT_TITLE_COMPARATOR
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.normalizeConsecutiveFailures
import com.grayvines.roche.core.rocheAsyncTrace
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.catalog.ACTIVE_STARTED_OVERVIEW_LIMIT
import com.grayvines.roche.data.catalog.CachedEpScores
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.CollectionGeneratorState
import com.grayvines.roche.data.catalog.HOME_WANT_TO_READ_PREVIEW_LIMIT
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.catalog.WarmEpTxResolution
import com.grayvines.roche.data.catalog.hydrateDomainEntriesFromDao
import com.grayvines.roche.data.catalog.isGeneratorEligible
import com.grayvines.roche.data.catalog.loadActiveDrawSnapshot
import com.grayvines.roche.data.catalog.loadTitlesByIdsChunked
import com.grayvines.roche.data.catalog.rankEntriesByOrderings
import com.grayvines.roche.data.catalog.resolveSpecTitle
import com.grayvines.roche.data.catalog.sortWantSummaries
import com.grayvines.roche.data.catalog.toDiaryEntryItem
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.RepositoryStampRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.getAudioQueueEntryIds
import com.grayvines.roche.data.local.toCatalogStamp
import com.grayvines.roche.data.remote.PeerNodeDto
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.ranking.EpRankingEngine

internal const val HOME_UNREAD_PREVIEW_LIMIT = 20
internal const val HOME_IN_PROGRESS_LIMIT = 10
internal const val QUEUE_IN_PROGRESS_LIMIT = 50

internal data class HomeDomainData(
    val entries: List<InboxEntry> = emptyList(),
    val inboxUnreadCount: Int = 0,
    val offlineEntryCount: Int = 0,
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val subscribedFeedIds: Set<String> = emptySet(),
)

internal data class QueueDomainData(
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val audioQueueEntryIds: List<String> = emptyList(),
    val queueEntries: List<InboxEntry> = emptyList(),
    val inProgressReaderEntries: List<InboxEntry> = emptyList(),
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val subscribedFeedIds: Set<String> = emptySet(),
)

internal data class SettingsDomainData(
    val activePeers: List<PeerNodeDto> = emptyList(),
    val feeds: List<FeedItem> = emptyList(),
    val boards: List<BoardSummary> = emptyList(),
    val enabledGenerators: List<CollectionGeneratorState> = emptyList(),
    val consumedCount: Int = 0,
    val wantItemCount: Int = 0,
    val totalStarredCount: Int = 0,
    val inProgressCount: Int = 0,
    val offlineEntryCount: Int = 0,
)

/**
 * Narrow Home loader reading strictly Home's visible widgets (<50 rows total):
 * - unread count (`COUNT(*)`) + unread/recent inbox preview (`LIMIT 20`)
 * - in-progress reader entries (`LIMIT 10`) + active started catalog entries (`LIMIT 10`)
 * - enabled collection draws (`collection_generators WHERE enabled = 1`)
 * - Want-to-Read preview (`LIMIT 10`) + want queue counts
 * - offline entry count (`COUNT(*)`)
 *
 * Zero Boards projection, zero full `CatalogOverviewLoader`, zero full-history entry scan, and zero
 * cold EP solving on the critical path.
 */
internal data class HomeDomainLoadResult(
    val data: HomeDomainData,
    val needsOutOfTxEpRefresh: Boolean,
    val repositoryStamp: RepositoryStampRow,
)

internal data class QueueDomainLoadResult(
    val data: QueueDomainData,
    val needsOutOfTxEpRefresh: Boolean,
)

internal suspend fun loadHomeWithWarmEpAlignmentResult(
    dao: RocheDao,
    catalog: CatalogStore,
    recentCache: RecentEntryCache,
): HomeDomainLoadResult {
    var loaded = loadHomeDomainDataWithStatus(dao, catalog, recentCache)
    if (loaded.needsOutOfTxEpRefresh && catalog.hasWarmEpCache()) {
        catalog.refreshWarmEpIfStale(includeWtr = true)
        loaded = loadHomeDomainDataWithStatus(dao, catalog, recentCache)
    }
    return loaded
}

internal suspend fun loadHomeWithWarmEpAlignment(
    dao: RocheDao,
    catalog: CatalogStore,
    recentCache: RecentEntryCache,
): HomeDomainData = loadHomeWithWarmEpAlignmentResult(dao, catalog, recentCache).data

internal suspend fun loadHomeDomainDataWithStatus(
    dao: RocheDao,
    catalog: CatalogStore,
    recentCache: RecentEntryCache,
): HomeDomainLoadResult =
    rocheAsyncTrace("roche.home.load") {
        dao.executeInReadTransaction {
            val repositoryStamp = dao.getRepositoryStamp()
            val warmEp =
                catalog.resolveWarmEpInTx(dao, repositoryStamp.toCatalogStamp(), includeWtr = true)
            val unreadCount = dao.countVisibleUnreadInboxItems()
            val unreadPreviewIds = dao.getVisibleUnreadInboxIds(limit = HOME_UNREAD_PREVIEW_LIMIT)
            val recentFallbackIds =
                if (unreadPreviewIds.size < HOME_UNREAD_PREVIEW_LIMIT) {
                    dao.getVisibleRecentInboxIds(limit = HOME_UNREAD_PREVIEW_LIMIT)
                } else {
                    emptyList()
                }
            val inProgressIds = dao.getInProgressReaderEntryIds(limit = HOME_IN_PROGRESS_LIMIT)
            val catalogSnapshot = loadHomeCatalogSnapshot(dao, warmEp)
            val idsToHydrate =
                (inProgressIds +
                        unreadPreviewIds +
                        recentFallbackIds +
                        catalogSnapshot.wantToReadEntryIds)
                    .distinct()
            val hydratedEntries =
                hydratePreviewEntriesByIds(
                    dao,
                    idsToHydrate,
                    preserveOrder = false,
                    recentCache = recentCache,
                )
            HomeDomainLoadResult(
                data =
                    HomeDomainData(
                        entries = hydratedEntries,
                        inboxUnreadCount = unreadCount,
                        offlineEntryCount = dao.countOfflineCachedEntries(),
                        catalog = catalogSnapshot,
                        subscribedFeedIds = dao.getAllSubscribedFeedIds().toHashSet(),
                    ),
                needsOutOfTxEpRefresh = warmEp.needsOutOfTxRefresh,
                repositoryStamp = repositoryStamp,
            )
        }
    }

private suspend fun loadHomeCatalogSnapshot(
    dao: RocheDao,
    warmEp: WarmEpTxResolution,
): CatalogSnapshot {
    val activeStarted =
        dao.getActiveStartedEntries(limit = HOME_IN_PROGRESS_LIMIT).map {
            toDiaryEntryItem(it, warmEp.globalTiers)
        }
    val wantQueues = loadWantQueueSummaries(dao)
    val wantToReadPreview = loadWantToReadPreviewFast(dao, warmEp.wtrEp)
    val enabledGenerators = loadEnabledGeneratorStates(dao)
    val wantPreviewIds = wantToReadPreview.mapTo(HashSet()) { it.entry.id }
    val wantEntryIds =
        if (wantQueues.any { it.entryCount > 0 }) {
            dao.getAllWantEntryIds().toHashSet()
        } else {
            emptySet()
        }
    return CatalogSnapshot(
        wantQueues = wantQueues,
        activeStartedEntries = activeStarted,
        generators = enabledGenerators,
        wantToReadPreview = wantToReadPreview,
        wantToReadEntryIds = wantPreviewIds,
        wantEntryIds = wantEntryIds,
    )
}

internal suspend fun loadQueueWithWarmEpAlignment(
    dao: RocheDao,
    catalog: CatalogStore,
    recentCache: RecentEntryCache,
): QueueDomainData {
    var loaded = loadQueueDomainDataWithStatus(dao, catalog, recentCache)
    if (loaded.needsOutOfTxEpRefresh && catalog.hasWarmEpCache()) {
        catalog.refreshWarmEpIfStale(includeWtr = false)
        loaded = loadQueueDomainDataWithStatus(dao, catalog, recentCache)
    }
    return loaded.data
}

internal suspend fun loadQueueDomainDataWithStatus(
    dao: RocheDao,
    catalog: CatalogStore,
    recentCache: RecentEntryCache,
): QueueDomainLoadResult = dao.executeInReadTransaction {
    val catalogStamp = dao.getCatalogStamp()
    val warmEp = catalog.resolveWarmEpInTx(dao, catalogStamp, includeWtr = false)
    val cachedTiers = warmEp.globalTiers
    val audioQueueIds = dao.getAudioQueueEntryIds()
    val inProgressIds = dao.getInProgressReaderEntryIds(limit = QUEUE_IN_PROGRESS_LIMIT)
    val wantQueues = loadWantQueueSummaries(dao)
    val wantEntryIds =
        if (wantQueues.any { it.entryCount > 0 }) {
            dao.getAllWantEntryIds().toHashSet()
        } else {
            emptySet()
        }
    val wantToReadIds = dao.getActiveCollectionEntryIds(WANT_TO_READ_COLLECTION_ID).toHashSet()
    val activeStarted =
        dao.getActiveStartedEntries(limit = ACTIVE_STARTED_OVERVIEW_LIMIT).map {
            toDiaryEntryItem(it, cachedTiers)
        }
    val idsToHydrate = (audioQueueIds + inProgressIds + wantToReadIds).distinct()
    val hydrated =
        hydratePreviewEntriesByIds(
            dao = dao,
            entryIds = idsToHydrate,
            preserveOrder = false,
            recentCache = recentCache,
        )
    val byId = hydrated.associateBy { it.id }
    val queueEntries = audioQueueIds.mapNotNull { id ->
        byId[id]?.takeIf { !it.isArchived && !it.isFinished && it.isPlayableAudio }
    }
    val inProgressReaderEntries = inProgressIds.mapNotNull { byId[it] }
    val subscribedFeedIds = dao.getAllSubscribedFeedIds().toHashSet()
    QueueDomainLoadResult(
        data =
            QueueDomainData(
                entryById = byId,
                audioQueueEntryIds = audioQueueIds,
                queueEntries = queueEntries,
                inProgressReaderEntries = inProgressReaderEntries,
                catalog =
                    CatalogSnapshot(
                        wantQueues = wantQueues,
                        activeStartedEntries = activeStarted,
                        wantToReadEntryIds = wantToReadIds,
                        wantEntryIds = wantEntryIds,
                    ),
                subscribedFeedIds = subscribedFeedIds,
            ),
        needsOutOfTxEpRefresh = warmEp.needsOutOfTxRefresh,
    )
}

/**
 * Narrow Settings loader reading strictly aggregate counts, feeds, lightweight board summaries (no
 * `BoardSnapshotProjector`), enabled generators, and active peers.
 */
internal suspend fun loadSettingsDomainData(
    dao: RocheDao,
    activePeers: List<PeerNodeDto>,
): SettingsDomainData = dao.executeInReadTransaction {
    val feedsData = loadLightweightFeeds(dao)
    val boardSummaries = loadLightweightBoardSummaries(dao)
    val enabledGenerators = loadEnabledGeneratorStates(dao)
    val consumedCount =
        dao.getConsumedEntryCountsByKind().sumOf { row ->
            if (EntryKind.fromWireValue(row.kind).isDiaryVisibleKind) row.count else 0
        }
    val wantItemCount = dao.countAllWantEntries()
    val totalStarredCount = dao.countStarredEntries()
    val inProgressReaderIds = dao.getInProgressReaderEntryIds(limit = ACTIVE_STARTED_OVERVIEW_LIMIT)
    val activeStartedIds =
        dao.getActiveStartedEntries(limit = ACTIVE_STARTED_OVERVIEW_LIMIT).map { it.entryId }
    val inProgressCount = (inProgressReaderIds + activeStartedIds).distinct().size
    val offlineCount = dao.countOfflineCachedEntries()
    SettingsDomainData(
        activePeers = activePeers,
        feeds = feedsData.feeds,
        boards = boardSummaries,
        enabledGenerators = enabledGenerators,
        consumedCount = consumedCount,
        wantItemCount = wantItemCount,
        totalStarredCount = totalStarredCount,
        inProgressCount = inProgressCount,
        offlineEntryCount = offlineCount,
    )
}

internal suspend fun loadEnabledAlbumDraws(dao: RocheDao): List<CollectionDrawSnapshot> =
    dao.executeInReadTransaction {
        loadEnabledGeneratorStates(dao)
            .mapNotNull { it.currentDraw }
            .filter { it.kind == EntryKind.ALBUM }
    }

internal suspend fun loadWantQueueSummaries(dao: RocheDao): List<CatalogListSummary> {
    val wantSpecs = dao.getWantCollectionSpecs()
    if (wantSpecs.isEmpty()) return emptyList()
    val specIds = wantSpecs.map { it.collectionId }.distinct()
    val titlesById = loadTitlesByIdsChunked(dao, specIds)
    val aggById = dao.getCollectionAggregatesByIds(specIds).associateBy { it.collectionId }
    val summaries = wantSpecs.map { spec ->
        val agg = aggById[spec.collectionId]
        val total = agg?.totalCount ?: 0
        CatalogListSummary(
            collectionId = spec.collectionId,
            slug = spec.slug ?: spec.collectionId,
            title = resolveSpecTitle(spec, titlesById),
            isDynamic = false,
            role = CollectionRole.WANT,
            entryCount = total,
            isPriorityScoped = true,
            poolTotalCount = total,
        )
    }
    return sortWantSummaries(summaries)
}

internal suspend fun loadEnabledGeneratorStates(dao: RocheDao): List<CollectionGeneratorState> {
    val enabledGens = dao.getEnabledCollectionGenerators()
    if (enabledGens.isEmpty()) return emptyList()
    val colIds = enabledGens.map { it.collectionId }.distinct()
    val specsById = dao.getCollectionSpecsByIds(colIds).associateBy { it.collectionId }
    val eligiblePairs = enabledGens.mapNotNull { gen ->
        val spec = specsById[gen.collectionId]?.takeIf(::isGeneratorEligible)
        spec?.let { it to gen }
    }
    if (eligiblePairs.isEmpty()) return emptyList()
    val eligibleIds = eligiblePairs.map { it.first.collectionId }
    val titlesById = loadTitlesByIdsChunked(dao, eligibleIds)
    val aggById = dao.getCollectionAggregatesByIds(eligibleIds).associateBy { it.collectionId }
    val mergeRedirects = MergeRedirectIndex.load(dao)
    return eligiblePairs
        .sortedWith(
            compareBy(SORT_TITLE_COMPARATOR) { (spec, _) -> resolveSpecTitle(spec, titlesById) }
        )
        .map { (spec, gen) ->
            buildEnabledGeneratorState(dao, spec, gen, titlesById, aggById, mergeRedirects)
        }
}

private suspend fun buildEnabledGeneratorState(
    dao: RocheDao,
    spec: com.grayvines.roche.data.local.CollectionSpecEntity,
    gen: CollectionGeneratorEntity,
    titlesById: Map<String, String>,
    aggById: Map<String, com.grayvines.roche.data.local.CollectionAggregateRow>,
    mergeRedirects: MergeRedirectIndex,
): CollectionGeneratorState {
    val title = resolveSpecTitle(spec, titlesById)
    val agg = aggById[spec.collectionId]
    val totalCount = agg?.totalCount ?: 0
    val consumedCount = agg?.consumedCount ?: 0
    val abandonedCount = agg?.abandonedCount ?: 0
    val completedCount = consumedCount + abandonedCount
    val drawSnapshot =
        loadActiveDrawSnapshot(
            dao = dao,
            collectionId = spec.collectionId,
            specTitle = title,
            gen = gen,
            mergeRedirects = mergeRedirects,
            drawNumber = (completedCount + 1).coerceAtLeast(1),
            totalCount = totalCount,
        )
    return CollectionGeneratorState(
        collectionId = spec.collectionId,
        collectionTitle = title,
        enabled = gen.enabled,
        currentDraw = drawSnapshot,
        consumedCount = consumedCount,
        abandonedCount = abandonedCount,
        totalCount = totalCount,
    )
}

private suspend fun loadWantToReadPreviewFast(
    dao: RocheDao,
    cachedEp: CachedEpScores?,
): List<RankedCatalogEntry> {
    val recentRows =
        dao.getEntriesPageByAddedAt(
            collectionId = WANT_TO_READ_COLLECTION_ID,
            limit = HOME_WANT_TO_READ_PREVIEW_LIMIT,
            offset = 0,
        )
    if (recentRows.isEmpty()) return emptyList()
    val addedAtByEntryId = LinkedHashMap<String, String>(recentRows.size)
    val entitiesById = LinkedHashMap<String, EntryEntity>(recentRows.size)
    for (row in recentRows) {
        addedAtByEntryId[row.entry.id] = row.addedAt
        entitiesById[row.entry.id] = row.entry
    }
    val scores = cachedEp?.scores.orEmpty()
    if (scores.isNotEmpty()) {
        appendTopRankedWantEntries(dao, scores, entitiesById)
    }
    val domainEntries = hydrateDomainEntriesFromDao(dao, entitiesById.values.toList())
    return rankEntriesByOrderings(
            entries = domainEntries,
            isPriorityScoped = true,
            orderings = cachedEp?.orderings.orEmpty(),
            precomputedScores = scores,
            addedAtByEntryId = addedAtByEntryId,
        )
        .take(HOME_WANT_TO_READ_PREVIEW_LIMIT)
}

private suspend fun appendTopRankedWantEntries(
    dao: RocheDao,
    scores: Map<String, EpRankingEngine.Score>,
    entitiesById: LinkedHashMap<String, EntryEntity>,
) {
    val activeIds = dao.getActiveCollectionEntryIds(WANT_TO_READ_COLLECTION_ID).toHashSet()
    if (activeIds.isEmpty()) return
    val missingActive =
        scores.entries
            .asSequence()
            .filter { (id, _) -> id in activeIds && id !in entitiesById }
            .sortedWith(
                compareByDescending<Map.Entry<String, EpRankingEngine.Score>> { it.value.mean }
                    .thenBy { it.key }
            )
            .take(HOME_WANT_TO_READ_PREVIEW_LIMIT)
            .map { it.key }
            .toList()
    if (missingActive.isEmpty()) return
    for (entity in dao.getEntriesByIds(missingActive)) {
        if (entity.mergedIntoId == null) {
            entitiesById[entity.id] = entity
        }
    }
}

private suspend fun loadLightweightBoardSummaries(dao: RocheDao): List<BoardSummary> {
    val boards = dao.getAllBoards()
    if (boards.isEmpty()) return emptyList()
    val countById = dao.getBoardItemCounts().associate { it.id to it.unreadCount }
    return boards.map { board ->
        val total = countById[board.id] ?: 0
        BoardSummary(
            id = board.id,
            adapterType =
                BoardAdapterType.fromWireValue(board.adapterType) ?: BoardAdapterType.HACKER_NEWS,
            title = board.title,
            sourceKey = board.sourceKey,
            sourceUrl = board.sourceUrl,
            sourceConfigJson = board.sourceConfigJson,
            pollInterval = board.pollInterval,
            isActive = board.isActive,
            orderMode = BoardOrderMode.fromWireValue(board.orderMode),
            lastPolledAt = board.lastPolledAt,
            lastPolledBy = board.lastPolledBy,
            snapshotFetchedAt = board.snapshotFetchedAt,
            lastError = board.lastError,
            lastErrorBy = board.lastErrorBy,
            consecutiveFailures =
                normalizeConsecutiveFailures(board.lastError, board.consecutiveFailures),
            visibleItemCount = total,
            bufferedItemCount = total,
        )
    }
}
