package com.grayvines.roche.data

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.mergeDiscussionLinkLists
import com.grayvines.roche.data.boards.ProjectedBoardsSnapshot
import com.grayvines.roche.data.boards.RawBoardTables
import com.grayvines.roche.data.boards.findLiveBoardDiscussions
import com.grayvines.roche.data.boards.projectBoardsSnapshot
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.RepositoryStampRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.getAudioQueueEntryIds
import com.grayvines.roche.data.local.toCatalogStamp
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.TagItem
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val SEARCH_BLANK_RECENT_PREVIEW_LIMIT = 100
private const val RECENT_CACHE_SEED_LIMIT = 256

internal data class StarredDomainData(
    val starredEntries: List<InboxEntry> = emptyList(),
    val allStarredEntryIds: Set<String> = emptySet(),
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val audioQueueEntryIds: List<String> = emptyList(),
)

internal data class OfflineDomainData(
    val offlineEntries: List<InboxEntry> = emptyList(),
    val entryById: Map<String, InboxEntry> = emptyMap(),
)

internal data class ReaderDomainData(
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val feeds: List<FeedItem> = emptyList(),
    val audioQueueEntryIds: List<String> = emptyList(),
    val queueEntries: List<InboxEntry> = emptyList(),
    val selectedFeedTitle: String? = null,
)

internal data class SearchDomainData(
    val recentEntries: List<InboxEntry> = emptyList(),
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val tags: List<TagItem> = emptyList(),
    val audioQueueEntryIds: List<String> = emptyList(),
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val totalLiveEntryCount: Int = 0,
)

internal data class PlaybackAudioData(
    val audioQueueEntryIds: List<String> = emptyList(),
    val entries: List<InboxEntry> = emptyList(),
    val feeds: List<FeedItem> = emptyList(),
)

internal data class EntryContextModalData(
    val entry: InboxEntry? = null,
    val feeds: List<FeedItem> = emptyList(),
    val tags: List<TagItem> = emptyList(),
    val audioQueueEntryIds: List<String> = emptyList(),
    val isInWantQueue: Boolean = false,
)

internal data class FeedContextModalData(
    val feed: FeedItem? = null,
    val tags: List<TagItem> = emptyList(),
)

/**
 * Narrow, per-domain reactive SQL streams backed by `table_revisions`. Every stream observes ONLY
 * its own table-revision subset, runs conflated off-Main without cancelling in-flight cold initial
 * loads (`conflate().map`, never `mapLatest`), and executes ZERO SQLite queries until its
 * destination is actually subscribed.
 */
class DomainStreams
internal constructor(
    private val catalog: CatalogStore,
    private val syncManager: SyncManager,
    private val beforeDomainLoad: (suspend () -> Unit)? = null,
) {
    internal val dao: RocheDao = catalog.database.dao()
    internal val recentEntries = RecentEntryCache()

    private val boardsLoadMutex = Mutex()
    private var cachedBoardTables: CachedBoardTablesState? = null
    private var cachedBoardsProjection: CachedBoardsBase? = null

    @Volatile
    internal var latestShellUnreadCount: Int? = null
        private set

    @Volatile
    internal var latestHome: HomeDomainData? = null
        private set

    @Volatile
    internal var latestFeeds: FeedsDomainData? = null
        private set

    @Volatile
    internal var latestInbox: Pair<InboxWindowQuery, InboxWindowData>? = null
        private set

    @Volatile
    internal var latestBoards: ProjectedBoardsSnapshot? = null
        private set

    @Volatile
    internal var latestCatalogOverview: CatalogSnapshot? = null
        private set

    @Volatile
    internal var latestQueue: QueueDomainData? = null
        private set

    @Volatile
    internal var latestStarred: StarredDomainData? = null
        private set

    @Volatile
    internal var latestPlaybackAudio: PlaybackAudioData? = null
        private set

    @Volatile
    internal var latestOffline: OfflineDomainData? = null
        private set

    @Volatile
    internal var latestSettings: SettingsDomainData? = null
        private set

    internal val homeLoadCount = AtomicInteger(0)
    internal val feedsLoadCount = AtomicInteger(0)
    internal val inboxLoadCount = AtomicInteger(0)
    internal val boardsProjectionLoadCount = AtomicInteger(0)
    internal val catalogOverviewLoadCount = AtomicInteger(0)

    private val throttledStampFlow: Flow<RepositoryStampRow> =
        combine(
                dao.observeRepositoryStamp()
                    .onStart { catalog.ensureSystemSeeded() }
                    .distinctUntilChanged(),
                syncManager.isMultiPagePullActive,
            ) { stamp, multiPagePullActive ->
                stamp to multiPagePullActive
            }
            .throttleDuringMultiPagePull()
            .distinctUntilChanged()

    internal val shellUnreadCount: Flow<Int> =
        throttledStampFlow
            .map { it.toShellStamp() }
            .distinctUntilChanged()
            .conflate()
            .map {
                beforeDomainLoad?.invoke()
                dao.countVisibleUnreadInboxItems().also { latestShellUnreadCount = it }
            }
            .flowOn(Dispatchers.Default)

    internal val home: Flow<HomeDomainData> =
        combine(
                throttledStampFlow.map { it.toHomeStamp() }.distinctUntilChanged(),
                catalog.epWarmupRevision,
            ) { stamp, epRev ->
                stamp to epRev
            }
            .distinctUntilChanged()
            .conflate()
            .map {
                beforeDomainLoad?.invoke()
                homeLoadCount.incrementAndGet()
                loadHomeDomainData(dao, catalog, recentEntries).also { latestHome = it }
            }
            .flowOn(Dispatchers.Default)

    internal val feeds: Flow<FeedsDomainData> =
        throttledStampFlow
            .map { it.toFeedsStamp() }
            .distinctUntilChanged()
            .conflate()
            .map {
                beforeDomainLoad?.invoke()
                feedsLoadCount.incrementAndGet()
                dao.executeInReadTransaction { loadFeedsAndTagsDomainData(dao) }
                    .also { latestFeeds = it }
            }
            .flowOn(Dispatchers.Default)

    internal val boards: Flow<ProjectedBoardsSnapshot> =
        throttledStampFlow
            .map { it.toBoardsInputStamp() }
            .distinctUntilChanged()
            .conflate()
            .map { boardsStamp ->
                beforeDomainLoad?.invoke()
                loadBoardsProjected(boardsStamp).also { latestBoards = it }
            }
            .flowOn(Dispatchers.Default)

    internal val catalogOverview: Flow<CatalogSnapshot> =
        throttledStampFlow
            .map { it.toCatalogStamp() }
            .distinctUntilChanged()
            .conflate()
            .map {
                beforeDomainLoad?.invoke()
                catalogOverviewLoadCount.incrementAndGet()
                catalog.getSnapshot().also { latestCatalogOverview = it }
            }
            .flowOn(Dispatchers.Default)

    internal val queue: Flow<QueueDomainData> =
        combine(
                throttledStampFlow.map { it.toQueueStamp() }.distinctUntilChanged(),
                catalog.epWarmupRevision,
            ) { stamp, epRev ->
                stamp to epRev
            }
            .distinctUntilChanged()
            .conflate()
            .map {
                beforeDomainLoad?.invoke()
                loadQueueDomainData(dao, catalog, recentEntries).also { latestQueue = it }
            }
            .flowOn(Dispatchers.Default)

    internal val starred: Flow<StarredDomainData> =
        throttledStampFlow
            .map { it.toStarredStamp() }
            .distinctUntilChanged()
            .conflate()
            .map {
                beforeDomainLoad?.invoke()
                loadStarredDomainData().also { latestStarred = it }
            }
            .flowOn(Dispatchers.Default)

    internal val search: Flow<SearchDomainData> =
        throttledStampFlow
            .map { it.toSearchStamp() }
            .distinctUntilChanged()
            .conflate()
            .map {
                beforeDomainLoad?.invoke()
                loadSearchDomainData()
            }
            .flowOn(Dispatchers.Default)

    internal val settings: Flow<SettingsDomainData> =
        combine(
                throttledStampFlow.map { it.toSettingsStamp() }.distinctUntilChanged(),
                syncManager.activePeers,
            ) { stamp, activePeers ->
                stamp to activePeers
            }
            .distinctUntilChanged()
            .conflate()
            .map { (_, activePeers) ->
                beforeDomainLoad?.invoke()
                loadSettingsDomainData(dao, activePeers).also { latestSettings = it }
            }
            .flowOn(Dispatchers.Default)

    internal val enabledAlbumDraws: Flow<List<CollectionDrawSnapshot>> =
        throttledStampFlow
            .map { it.generatorsStamp to it.entriesStamp }
            .distinctUntilChanged()
            .conflate()
            .map { loadEnabledAlbumDraws(dao) }
            .flowOn(Dispatchers.Default)

    internal val diaryRevisionStamp: Flow<String> =
        throttledStampFlow.map { "${it.logsStamp}|${it.entriesStamp}" }.distinctUntilChanged()

    internal val catalogRevisionStamp: Flow<String> =
        throttledStampFlow.map(::formatCatalogRevisionStamp).distinctUntilChanged()

    internal val starSettlementStamp: Flow<Pair<Long, Long>> =
        throttledStampFlow.map { it.membersStamp to it.entriesStamp }.distinctUntilChanged()

    internal val liveEntryExistenceStamp: Flow<Pair<Long, Long>> =
        throttledStampFlow.map { it.entriesStamp to it.statesStamp }.distinctUntilChanged()

    internal fun inbox(
        queryFlow: Flow<InboxWindowQuery>
    ): Flow<Pair<InboxWindowQuery, InboxWindowData>> =
        combine(
                throttledStampFlow.map { it.toInboxStamp() }.distinctUntilChanged(),
                queryFlow.distinctUntilChanged(),
            ) { stamp, query ->
                stamp to query
            }
            .distinctUntilChanged()
            .conflate()
            .map { (_, query) ->
                beforeDomainLoad?.invoke()
                inboxLoadCount.incrementAndGet()
                val data = loadInboxWindowData(dao, query, recentEntries)
                (query to data).also { latestInbox = it }
            }
            .flowOn(Dispatchers.Default)

    internal fun offline(inFlightIdsFlow: Flow<Set<String>>): Flow<OfflineDomainData> =
        combine(
                throttledStampFlow.map { it.toOfflineStamp() }.distinctUntilChanged(),
                inFlightIdsFlow.distinctUntilChanged(),
            ) { stamp, inFlightIds ->
                stamp to inFlightIds
            }
            .distinctUntilChanged()
            .conflate()
            .map { (_, inFlightIds) ->
                beforeDomainLoad?.invoke()
                loadOfflineDomainData(inFlightIds).also { latestOffline = it }
            }
            .flowOn(Dispatchers.Default)

    internal fun reader(
        targetEntryIdsFlow: Flow<Set<String>>,
        selectedFeedIdFlow: Flow<String?>,
    ): Flow<ReaderDomainData> =
        combine(
                throttledStampFlow.map { it.toReaderStamp() }.distinctUntilChanged(),
                targetEntryIdsFlow.distinctUntilChanged(),
                selectedFeedIdFlow.distinctUntilChanged(),
            ) { stamp, targetIds, selectedFeedId ->
                Triple(stamp, targetIds, selectedFeedId)
            }
            .distinctUntilChanged()
            .conflate()
            .map { (_, targetIds, selectedFeedId) ->
                beforeDomainLoad?.invoke()
                loadReaderDomainData(targetIds, selectedFeedId)
            }
            .flowOn(Dispatchers.Default)

    internal fun playbackAudio(
        currentEntryIdFlow: Flow<String?> = flowOf(null)
    ): Flow<PlaybackAudioData> =
        combine(
                throttledStampFlow.map { it.toPlaybackStamp() }.distinctUntilChanged(),
                currentEntryIdFlow.distinctUntilChanged(),
            ) { stamp, currentEntryId ->
                stamp to currentEntryId
            }
            .distinctUntilChanged()
            .conflate()
            .map { (_, currentEntryId) ->
                loadPlaybackAudioData(currentEntryId).also { latestPlaybackAudio = it }
            }
            .flowOn(Dispatchers.Default)

    internal fun entryContextModal(entryId: String): Flow<EntryContextModalData> =
        throttledStampFlow
            .map { it.toInboxStamp() }
            .distinctUntilChanged()
            .conflate()
            .map { loadEntryContextModalData(entryId) }
            .flowOn(Dispatchers.Default)

    internal fun feedContextModal(feedId: String): Flow<FeedContextModalData> =
        throttledStampFlow
            .map { it.toFeedsStamp() }
            .distinctUntilChanged()
            .conflate()
            .map { loadFeedContextModalData(feedId) }
            .flowOn(Dispatchers.Default)

    private suspend fun loadEntryContextModalData(entryId: String): EntryContextModalData =
        dao.executeInReadTransaction {
            val entry =
                hydratePreviewEntriesByIds(
                        dao = dao,
                        entryIds = listOf(entryId),
                        preserveOrder = true,
                        recentCache = recentEntries,
                    )
                    .firstOrNull()
            val feedsAndTags = loadFeedsAndTagsDomainData(dao)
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

    private suspend fun loadFeedContextModalData(feedId: String): FeedContextModalData =
        dao.executeInReadTransaction {
            val feed = dao.getFeedById(feedId)?.toDomainFeedItem(unreadCount = 0)
            val tags =
                dao.getAllTags()
                    .map { TagItem(id = it.id, name = it.name, unreadCount = 0) }
                    .sortedWith(
                        compareBy<TagItem, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
                            .thenBy { it.name }
                    )
            FeedContextModalData(feed = feed, tags = tags)
        }

    internal suspend fun prewarmColdStart() {
        syncManager.loadPersistedSyncStatus()
        catalog.ensureSystemSeeded()
        val homeData = loadHomeDomainData(dao, catalog, recentEntries)
        latestHome = homeData
        latestShellUnreadCount = homeData.inboxUnreadCount
    }

    internal fun seedFromLegacySnapshot(snapshot: RepositorySnapshot) {
        recentEntries.record(snapshot.entries.take(RECENT_CACHE_SEED_LIMIT))
        latestShellUnreadCount = snapshot.visibleInboxUnreadCount
        latestFeeds = FeedsDomainData(feeds = snapshot.feeds, tags = snapshot.tags)
        latestBoards =
            ProjectedBoardsSnapshot(
                boards = snapshot.boards,
                boardItems = snapshot.boardItems,
                boardItemStates = snapshot.boardItemStates,
            )
        latestCatalogOverview = snapshot.catalog
        val defaultQuery = InboxWindowQuery()
        val unreadVisible = snapshot.entries.filter { it.visibleInFeedInbox && it.isNew }
        latestInbox =
            defaultQuery to
                InboxWindowData(
                    visibleEntries = unreadVisible,
                    entryById = snapshot.entries.associateBy { it.id },
                    hasMore = false,
                    hasAnyInScope = snapshot.entries.any { it.visibleInFeedInbox },
                    feeds = snapshot.feeds,
                    tags = snapshot.tags,
                    audioQueueEntryIds = snapshot.audioQueueEntryIds,
                )
        latestHome =
            HomeDomainData(
                entries = snapshot.entries.take(HOME_UNREAD_PREVIEW_LIMIT * 2),
                inboxUnreadCount = snapshot.visibleInboxUnreadCount,
                offlineEntryCount = snapshot.entries.count { it.isCachedOffline },
                catalog = snapshot.catalog,
            )
    }

    internal suspend fun loadBoardsProjected(
        boardsStamp: BoardsInputStamp
    ): ProjectedBoardsSnapshot = boardsLoadMutex.withLock {
        val existing = cachedBoardsProjection
        if (existing != null && existing.stamp == boardsStamp) {
            return existing.projected
        }
        boardsProjectionLoadCount.incrementAndGet()
        val (projected, nextTables) =
            dao.executeInReadTransaction {
                val nextState = loadRawBoardTablesIncremental(dao, cachedBoardTables)
                projectBoardsSnapshot(dao, nextState.tables) to nextState
            }
        cachedBoardTables = nextTables
        cachedBoardsProjection = CachedBoardsBase(boardsStamp, projected)
        projected
    }

    private suspend fun loadRawBoardTablesIncremental(
        dao: RocheDao,
        prev: CachedBoardTablesState?,
    ): CachedBoardTablesState {
        val currentStamp = dao.getRepositoryStamp()
        val prevStamp = prev?.stamp
        val boards =
            if (prev != null && currentStamp.boardsStamp == prevStamp?.boardsStamp) {
                prev.tables.boards
            } else {
                dao.getAllBoards()
            }
        val items =
            if (prev != null && currentStamp.boardItemsStamp == prevStamp?.boardItemsStamp) {
                prev.tables.boardItems
            } else {
                dao.getAllBoardItems()
            }
        val states =
            if (
                prev != null && currentStamp.boardItemStatesStamp == prevStamp?.boardItemStatesStamp
            ) {
                prev.tables.boardItemStates
            } else {
                dao.getAllBoardItemStates()
            }
        return CachedBoardTablesState(currentStamp, RawBoardTables(boards, items, states))
    }

    private suspend fun loadStarredDomainData(): StarredDomainData = dao.executeInReadTransaction {
        val starredIds = dao.getStarredLiveEntryIds()
        val allStarredIds = dao.getActiveCollectionEntryIds(STARRED_COLLECTION_ID).toHashSet()
        val audioQueueIds = dao.getAudioQueueEntryIds()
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
        )
    }

    private suspend fun loadOfflineDomainData(inFlightIds: Set<String>): OfflineDomainData =
        dao.executeInReadTransaction {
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

    private suspend fun loadReaderDomainData(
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
        for (targetId in targetEntryIds) {
            val base = byId[targetId] ?: continue
            val liveDiscussions = findLiveBoardDiscussions(dao, base.id, base.url)
            if (liveDiscussions.isNotEmpty()) {
                byId[targetId] =
                    base.copy(
                        discussions = mergeDiscussionLinkLists(liveDiscussions, base.discussions)
                    )
            }
        }
        val referencedFeedIds =
            (hydrated.mapNotNull { it.feedId } + listOfNotNull(selectedFeedId)).distinct()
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
            selectedFeedTitle =
                selectedFeedId?.let { id -> feeds.firstOrNull { it.id == id }?.title },
        )
    }

    private suspend fun loadSearchDomainData(): SearchDomainData {
        val catalogSnap = catalog.getSnapshot()
        return dao.executeInReadTransaction {
            val recentIds =
                dao.getRecentLiveInboxEntryIds(limit = SEARCH_BLANK_RECENT_PREVIEW_LIMIT)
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
            val totalLive = dao.countItems()
            SearchDomainData(
                recentEntries = recentIds.mapNotNull { byId[it] },
                entryById = byId,
                tags = feedsAndTags.tags,
                audioQueueEntryIds = audioQueueIds,
                catalog = catalogSnap,
                totalLiveEntryCount = totalLive,
            )
        }
    }

    private suspend fun loadPlaybackAudioData(currentEntryId: String?): PlaybackAudioData =
        dao.executeInReadTransaction {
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
            val feeds: List<FeedRow> =
                if (feedIds.isEmpty()) emptyList() else dao.getFeedsByIds(feedIds)
            PlaybackAudioData(
                audioQueueEntryIds = queueIds,
                entries = hydrated,
                feeds = feeds.map { it.toDomainFeedItem(unreadCount = 0) },
            )
        }
}
