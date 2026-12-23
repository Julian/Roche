package com.grayvines.roche.data

import com.grayvines.roche.data.boards.ProjectedBoardsSnapshot
import com.grayvines.roche.data.boards.RawBoardTables
import com.grayvines.roche.data.boards.projectBoardsSnapshot
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.local.RepositoryStampRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.toCatalogStamp
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ReaderSimulcastBundle
import com.grayvines.roche.model.TagItem
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val RECENT_CACHE_SEED_LIMIT = 256
private const val SLICE_KEY_HOME = "home"
private const val SLICE_KEY_INBOX = "inbox"
private const val SLICE_KEY_QUEUE = "queue"
private const val SLICE_KEY_STARRED = "starred"
private const val SLICE_KEY_OFFLINE = "offline"
private const val SLICE_KEY_SEARCH = "search"

internal data class StarredDomainData(
    val starredEntries: List<InboxEntry> = emptyList(),
    val allStarredEntryIds: Set<String> = emptySet(),
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val audioQueueEntryIds: List<String> = emptyList(),
    val subscribedFeedIds: Set<String> = emptySet(),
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
    val simulcastBundlesByEntryId: Map<String, ReaderSimulcastBundle> = emptyMap(),
)

internal data class SearchDomainData(
    val recentEntries: List<InboxEntry> = emptyList(),
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val tags: List<TagItem> = emptyList(),
    val audioQueueEntryIds: List<String> = emptyList(),
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val subscribedFeedIds: Set<String> = emptySet(),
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
    private val activeSliceCounts = ConcurrentHashMap<String, AtomicInteger>()
    private val _hydrationRevision = MutableStateFlow(0L)
    internal val hydrationRevision: StateFlow<Long> = _hydrationRevision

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
    internal var latestSubscribedFeedIds: Set<String> = emptySet()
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
    internal var latestSearch: SearchDomainData? = null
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

    internal val home: Flow<HomeDomainData> = flow {
        var prevCompStamp: Long? = null
        combine(
                throttledStampFlow.map { it.toHomeStamp() }.distinctUntilChanged(),
                catalog.epWarmupRevision,
            ) { stamp, epRev ->
                stamp to epRev
            }
            .distinctUntilChanged()
            .conflate()
            .collect { (stamp, _) ->
                beforeDomainLoad?.invoke()
                if (prevCompStamp != null && prevCompStamp != stamp.comparisonsStamp) {
                    catalog.prewarmEpInBackgroundIfNeeded()
                } else if (catalog.hasWarmEpCache()) {
                    catalog.refreshWarmEpIfStale(includeWtr = true)
                }
                prevCompStamp = stamp.comparisonsStamp
                homeLoadCount.incrementAndGet()
                val loaded = loadHomeWithWarmEpAlignment(dao, catalog, recentEntries)
                latestHome = loaded
                notifySliceHydrated()
                emit(loaded)
            }
    }
        .trackActiveSlice(SLICE_KEY_HOME)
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

    internal val subscribedFeedIds: Flow<Set<String>> =
        throttledStampFlow
            .map { it.feedsStamp to it.entriesStamp }
            .distinctUntilChanged()
            .conflate()
            .map {
                dao.getAllSubscribedFeedIds().toHashSet().also { latestSubscribedFeedIds = it }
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

    internal val queue: Flow<QueueDomainData> = flow {
        var prevCompStamp: Long? = null
        combine(
                throttledStampFlow.map { it.toQueueStamp() }.distinctUntilChanged(),
                catalog.epWarmupRevision,
            ) { stamp, epRev ->
                stamp to epRev
            }
            .distinctUntilChanged()
            .conflate()
            .collect { (stamp, _) ->
                beforeDomainLoad?.invoke()
                if (prevCompStamp != null && prevCompStamp != stamp.comparisonsStamp) {
                    catalog.prewarmEpInBackgroundIfNeeded()
                } else if (catalog.hasWarmEpCache()) {
                    catalog.refreshWarmEpIfStale(includeWtr = false)
                }
                prevCompStamp = stamp.comparisonsStamp
                val loaded = loadQueueWithWarmEpAlignment(dao, catalog, recentEntries)
                latestQueue = loaded
                notifySliceHydrated()
                emit(loaded)
            }
    }
        .trackActiveSlice(SLICE_KEY_QUEUE)
        .flowOn(Dispatchers.Default)

    internal val starred: Flow<StarredDomainData> =
        throttledStampFlow
            .map { it.toStarredStamp() }
            .distinctUntilChanged()
            .conflate()
            .map {
                beforeDomainLoad?.invoke()
                loadStarredDomainDataFromDao(dao, recentEntries).also {
                    latestStarred = it
                    notifySliceHydrated()
                }
            }
            .trackActiveSlice(SLICE_KEY_STARRED)
            .flowOn(Dispatchers.Default)

    internal val search: Flow<SearchDomainData> =
        throttledStampFlow
            .map { it.toSearchStamp() }
            .distinctUntilChanged()
            .conflate()
            .map {
                beforeDomainLoad?.invoke()
                loadSearchDomainDataFromDao(dao, catalog, recentEntries).also {
                    latestSearch = it
                    notifySliceHydrated()
                }
            }
            .trackActiveSlice(SLICE_KEY_SEARCH)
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
            .map { it.toEnabledDrawsStamp() }
            .distinctUntilChanged()
            .conflate()
            .map { loadEnabledAlbumDraws(dao) }
            .flowOn(Dispatchers.Default)

    internal val diaryRevisionStamp: Flow<String> =
        throttledStampFlow
            .map { "${it.logsStamp}|${it.entriesStamp}|${it.comparisonsStamp}|${it.membersStamp}" }
            .distinctUntilChanged()

    internal val catalogRevisionStamp: Flow<String> =
        throttledStampFlow.map(::formatCatalogRevisionStamp).distinctUntilChanged()

    internal val modalTargetEntryStamp: Flow<ModalTargetEntryStamp> =
        throttledStampFlow.map { it.toModalTargetEntryStamp() }.distinctUntilChanged()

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
                (query to data).also {
                    latestInbox = it
                    notifySliceHydrated()
                }
            }
            .trackActiveSlice(SLICE_KEY_INBOX)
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
                loadOfflineDomainDataFromDao(dao, recentEntries, inFlightIds).also {
                    latestOffline = it
                    notifySliceHydrated()
                }
            }
            .trackActiveSlice(SLICE_KEY_OFFLINE)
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
                loadReaderDomainDataFromDao(dao, recentEntries, targetIds, selectedFeedId)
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
                loadPlaybackAudioDataFromDao(dao, recentEntries, currentEntryId).also {
                    latestPlaybackAudio = it
                }
            }
            .flowOn(Dispatchers.Default)

    internal fun entryContextModal(entryId: String): Flow<EntryContextModalData> =
        throttledStampFlow
            .map { it.toEntryContextModalStamp() }
            .distinctUntilChanged()
            .conflate()
            .map { loadEntryContextModalDataFromDao(dao, recentEntries, entryId) }
            .flowOn(Dispatchers.Default)

    internal fun feedContextModal(feedId: String): Flow<FeedContextModalData> =
        throttledStampFlow
            .map { it.toFeedsStamp() }
            .distinctUntilChanged()
            .conflate()
            .map { loadFeedContextModalDataFromDao(dao, feedId) }
            .flowOn(Dispatchers.Default)

    internal fun isStarSettledInActiveSlices(entryId: String, persistedFavorite: Boolean): Boolean {
        val mismatches =
            hasActiveMismatch(
                SLICE_KEY_HOME,
                latestHome?.entries?.firstOrNull { it.id == entryId },
                persistedFavorite,
            ) ||
                hasActiveMismatch(
                    SLICE_KEY_INBOX,
                    latestInbox?.second?.entryById?.get(entryId),
                    persistedFavorite,
                ) ||
                hasActiveMismatch(
                    SLICE_KEY_QUEUE,
                    latestQueue?.entryById?.get(entryId),
                    persistedFavorite,
                ) ||
                hasActiveMismatch(
                    SLICE_KEY_STARRED,
                    latestStarred?.entryById?.get(entryId),
                    persistedFavorite,
                ) ||
                hasActiveMismatch(
                    SLICE_KEY_OFFLINE,
                    latestOffline?.entryById?.get(entryId),
                    persistedFavorite,
                ) ||
                hasActiveMismatch(
                    SLICE_KEY_SEARCH,
                    latestSearch?.entryById?.get(entryId),
                    persistedFavorite,
                )
        return !mismatches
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

    private fun <T> Flow<T>.trackActiveSlice(sliceKey: String): Flow<T> = onStart {
        activeSliceCounts.computeIfAbsent(sliceKey) { AtomicInteger(0) }.incrementAndGet()
    }
        .onCompletion { activeSliceCounts[sliceKey]?.decrementAndGet() }

    private fun hasActiveMismatch(
        sliceKey: String,
        entry: InboxEntry?,
        persistedFavorite: Boolean,
    ): Boolean {
        val activeCount = activeSliceCounts[sliceKey]?.get() ?: 0
        return activeCount > 0 && entry != null && entry.isFavorite != persistedFavorite
    }

    private fun notifySliceHydrated() {
        _hydrationRevision.update { it + 1L }
    }
}
