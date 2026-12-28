package com.grayvines.roche.data

import com.grayvines.roche.core.RocheDispatchers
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
import com.grayvines.roche.model.ReaderRebroadcastBundle
import com.grayvines.roche.model.ReaderSimulcastBundle
import com.grayvines.roche.model.TagItem
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val SLICE_KEY_SHELL = "shell"
internal const val SLICE_KEY_HOME = "home"
internal const val SLICE_KEY_INBOX = "inbox"
internal const val SLICE_KEY_QUEUE = "queue"
internal const val SLICE_KEY_STARRED = "starred"
internal const val SLICE_KEY_OFFLINE = "offline"
internal const val SLICE_KEY_SEARCH = "search"
internal const val SLICE_KEY_READER = "reader"
internal const val SLICE_KEY_BOARDS = "boards"
private const val SHELL_UNREAD_ID_CHUNK_SIZE = 450

private val ARCHIVE_TRACKED_SLICE_KEYS =
    listOf(
        SLICE_KEY_SHELL,
        SLICE_KEY_HOME,
        SLICE_KEY_INBOX,
        SLICE_KEY_QUEUE,
        SLICE_KEY_STARRED,
        SLICE_KEY_OFFLINE,
        SLICE_KEY_SEARCH,
        SLICE_KEY_READER,
    )

internal data class ShellUnreadSnapshot(
    val count: Int,
    val queriedIds: Set<String> = emptySet(),
    val countedVisibleUnreadIds: Set<String> = emptySet(),
    val archiveStamp: ArchiveRevisionStamp = ArchiveRevisionStamp.ZERO,
)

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

internal data class ReaderTargetSpec(
    val readerEntryId: String? = null,
    val readerRequestedEntryId: String? = readerEntryId,
    val exactEdition: Boolean = false,
    val playerEntryId: String? = null,
) {
    val targetIds: Set<String>
        get() = setOfNotNull(readerEntryId, readerRequestedEntryId, playerEntryId)
}

internal data class ReaderDomainData(
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val feeds: List<FeedItem> = emptyList(),
    val audioQueueEntryIds: List<String> = emptyList(),
    val queueEntries: List<InboxEntry> = emptyList(),
    val selectedFeedTitle: String? = null,
    val simulcastBundlesByEntryId: Map<String, ReaderSimulcastBundle> = emptyMap(),
    val rebroadcastBundlesByEntryId: Map<String, ReaderRebroadcastBundle> = emptyMap(),
)

internal data class SearchDomainData(
    val recentEntries: List<InboxEntry> = emptyList(),
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val feeds: List<FeedItem> = emptyList(),
    val feedsLoaded: Boolean = false,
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
    val batchDismissSummary: InboxBatchDismissSummary? = null,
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
    internal val beforeDomainLoad: (suspend () -> Unit)? = null,
    private val dispatchers: RocheDispatchers = RocheDispatchers.Default,
    internal val dao: RocheDao = catalog.database.dao(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    internal val recentEntries = RecentEntryCache()

    private val boardsLoadMutex = Mutex()
    private val prewarmCache = ColdStartPrewarmCache()
    private val batchDismissSummaryCache = InboxBatchDismissSummaryCache(nowMillis)
    private var cachedBoardTables: CachedBoardTablesState? = null
    private var cachedBoardsProjection: CachedBoardsBase? = null
    private val activeSliceCounts = ConcurrentHashMap<String, AtomicInteger>()
    private val sliceArchiveStamps = ConcurrentHashMap<String, ArchiveRevisionStamp>()
    private val latestBoardsStamp = AtomicReference<BoardRevisionStamp?>(null)
    private val latestInboxEmissionRef = AtomicReference<InboxWindowEmission?>(null)
    private val _hydrationRevision = MutableStateFlow(0L)
    internal val hydrationRevision: StateFlow<Long> = _hydrationRevision

    internal val latestShellUnreadSnapshot: ShellUnreadSnapshot?
        get() = prewarmCache.latestShellUnreadSnapshot

    internal val latestInboxEmission: InboxWindowEmission?
        get() = latestInboxEmissionRef.get()

    internal val latestInbox: Pair<InboxWindowQuery, InboxWindowData>?
        get() = latestInboxEmission?.let { it.query to it.data }

    internal val latestInboxBatchDismissSummary: CachedInboxBatchDismissSummary?
        get() = batchDismissSummaryCache.latest

    internal val latestHome: HomeDomainData?
        get() = prewarmCache.latestHome

    @Volatile
    internal var latestFeeds: FeedsDomainData? = null
        private set

    @Volatile
    internal var latestSubscribedFeedIds: Set<String> = emptySet()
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
    internal val shellUnreadLoadCount = AtomicInteger(0)
    internal val feedsLoadCount = AtomicInteger(0)
    internal val inboxLoadCount = AtomicInteger(0)
    internal val inboxBatchDismissSummaryLoadCount = AtomicInteger(0)
    internal val boardsProjectionLoadCount = AtomicInteger(0)
    internal val catalogOverviewLoadCount = AtomicInteger(0)

    private val throttledStampFlow: Flow<RepositoryStampRow> =
        buildThrottledStampFlow(dao, catalog, syncManager)

    internal val homeStamped: Flow<Pair<HomeDomainData, ArchiveRevisionStamp>> = flow {
        var prevCompStamp: Long? = null
        combine(
                throttledStampFlow.map { it.toHomeStamp() }.distinctUntilChanged(),
                catalog.epWarmupRevision,
            ) { stamp, epRev ->
                stamp to epRev
            }
            .distinctUntilChanged()
            .conflate()
            .collect { (stamp, epRev) ->
                beforeDomainLoad?.invoke()
                val comparisonChanged =
                    prevCompStamp != null && prevCompStamp != stamp.comparisonsStamp
                val emission =
                    resolveHomeEmission(
                        dao = dao,
                        catalog = catalog,
                        recentEntries = recentEntries,
                        prewarmCache = prewarmCache,
                        homeLoadCount = homeLoadCount,
                        stamp = stamp,
                        epRev = epRev,
                        comparisonChanged = comparisonChanged,
                    )
                prevCompStamp = stamp.comparisonsStamp
                emit(emission)
            }
    }
        .flowOn(dispatchers.default)

    internal val home: Flow<HomeDomainData> = homeStamped.map { it.first }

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
            .flowOn(dispatchers.default)

    internal val subscribedFeedIds: Flow<Set<String>> =
        throttledStampFlow
            .map { it.feedsStamp to it.entriesStamp }
            .distinctUntilChanged()
            .conflate()
            .map {
                dao.getAllSubscribedFeedIds().toHashSet().also { latestSubscribedFeedIds = it }
            }
            .flowOn(dispatchers.default)

    internal val boardsStamped: Flow<Pair<ProjectedBoardsSnapshot, BoardRevisionStamp>> =
        throttledStampFlow
            .map { it.toBoardsInputStamp() }
            .distinctUntilChanged()
            .conflate()
            .map { boardsStamp ->
                beforeDomainLoad?.invoke()
                val projected = loadBoardsProjected(boardsStamp).also { latestBoards = it }
                projected to boardsStamp.toBoardRevisionStamp()
            }
            .flowOn(dispatchers.default)

    internal val boards: Flow<ProjectedBoardsSnapshot> = boardsStamped.map { it.first }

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
            .flowOn(dispatchers.default)

    internal val queueStamped: Flow<Pair<QueueDomainData, ArchiveRevisionStamp>> = flow {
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
                emit(loaded to stamp.toArchiveRevisionStamp())
            }
    }
        .flowOn(dispatchers.default)

    internal val queue: Flow<QueueDomainData> = queueStamped.map { it.first }

    internal val starredStamped: Flow<Pair<StarredDomainData, ArchiveRevisionStamp>> =
        throttledStampFlow
            .map { it.toStarredStamp() }
            .distinctUntilChanged()
            .conflate()
            .map { stamp ->
                beforeDomainLoad?.invoke()
                val loaded =
                    loadStarredDomainDataFromDao(dao, recentEntries).also { latestStarred = it }
                loaded to stamp.toArchiveRevisionStamp()
            }
            .flowOn(dispatchers.default)

    internal val starred: Flow<StarredDomainData> = starredStamped.map { it.first }

    internal val searchStamped: Flow<Pair<SearchDomainData, ArchiveRevisionStamp>> =
        throttledStampFlow
            .map { it.toSearchStamp() }
            .distinctUntilChanged()
            .conflate()
            .map { stamp ->
                beforeDomainLoad?.invoke()
                val loaded =
                    loadSearchDomainDataFromDao(dao, catalog, recentEntries).also {
                        latestSearch = it
                    }
                loaded to stamp.toArchiveRevisionStamp()
            }
            .flowOn(dispatchers.default)

    internal val search: Flow<SearchDomainData> = searchStamped.map { it.first }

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
            .flowOn(dispatchers.default)

    internal val enabledAlbumDraws: Flow<List<CollectionDrawSnapshot>> =
        throttledStampFlow
            .map { it.toEnabledDrawsStamp() }
            .distinctUntilChanged()
            .conflate()
            .map { loadEnabledAlbumDraws(dao) }
            .flowOn(dispatchers.default)

    internal val diaryRevisionStamp: Flow<String> =
        throttledStampFlow
            .map { "${it.logsStamp}|${it.entriesStamp}|${it.comparisonsStamp}|${it.membersStamp}" }
            .distinctUntilChanged()

    internal val catalogRevisionStamp: Flow<String> =
        throttledStampFlow.map(::formatCatalogRevisionStamp).distinctUntilChanged()

    internal val modalTargetEntryStamp: Flow<ModalTargetEntryStamp> =
        throttledStampFlow.map { it.toModalTargetEntryStamp() }.distinctUntilChanged()

    internal val liveEntryExistenceStamp: Flow<Pair<Long, Long>> =
        throttledStampFlow.map { it.entriesStamp to it.statesStamp }.distinctUntilChanged()

    internal fun shellUnreadSnapshot(
        optimisticIdsProvider: () -> Set<String>
    ): Flow<ShellUnreadSnapshot> =
        throttledStampFlow
            .map { it.toShellStamp() }
            .distinctUntilChanged()
            .conflate()
            .map { stamp ->
                beforeDomainLoad?.invoke()
                resolveShellUnreadEmission(
                    dao = dao,
                    prewarmCache = prewarmCache,
                    shellUnreadLoadCount = shellUnreadLoadCount,
                    stamp = stamp,
                    optimisticIdsProvider = optimisticIdsProvider,
                )
            }
            .flowOn(dispatchers.default)

    internal fun inboxInputStampFlow(): Flow<InboxInputStamp> =
        throttledStampFlow.map { it.toInboxInputStamp() }.distinctUntilChanged()

    internal fun inboxStamped(
        queryFlow: Flow<InboxWindowQuery>,
        stampFlow: Flow<InboxInputStamp> = inboxInputStampFlow(),
    ): Flow<InboxWindowEmission> =
        combine(
                stampFlow.distinctUntilChanged(),
                queryFlow.distinctUntilChanged(),
            ) { stamp, query ->
                stamp to query
            }
            .distinctUntilChanged()
            .conflate()
            .map { (_, query) ->
                beforeDomainLoad?.invoke()
                inboxLoadCount.incrementAndGet()
                val (data, liveStamp) =
                    loadInboxWindowDataWithStamp(
                        dao = dao,
                        query = query,
                        recentCache = recentEntries,
                        nowInstant = Instant.ofEpochMilli(nowMillis()),
                        includeBatchDismissSummary = false,
                    )
                val emission = InboxWindowEmission(query, data, liveStamp)
                latestInboxEmissionRef.updateAndGet { prev ->
                    if (prev == null || emission.inputStamp.isAtLeast(prev.inputStamp)) {
                        emission
                    } else {
                        prev
                    }
                }
                emission
            }
            .flowOn(dispatchers.default)

    internal fun inboxBatchDismissSummary(
        scopeFlow: Flow<InboxBatchDismissScopeKey>,
        stampFlow: Flow<InboxInputStamp> = inboxInputStampFlow(),
    ): Flow<InboxBatchDismissSummaryEmission> =
        combine(
                stampFlow.distinctUntilChanged(),
                scopeFlow.distinctUntilChanged(),
            ) { stamp, scope ->
                stamp to scope
            }
            .distinctUntilChanged()
            .conflate()
            .map { (triggerStamp, scope) ->
                resolveInboxBatchDismissSummaryEmission(
                    dao = dao,
                    cache = batchDismissSummaryCache,
                    loadCount = inboxBatchDismissSummaryLoadCount,
                    beforeDomainLoad = beforeDomainLoad,
                    nowMillis = nowMillis,
                    triggerStamp = triggerStamp,
                    scope = scope,
                )
            }
            .flowOn(dispatchers.default)

    internal fun lookupCachedInboxBatchDismissSummary(
        scope: InboxBatchDismissScopeKey,
        expectedInputStamp: InboxInputStamp,
    ): CachedInboxBatchDismissSummary? =
        batchDismissSummaryCache.lookupLatestForScope(
            scope = scope,
            expectedInputStamp = expectedInputStamp,
            minArchiveStamp = latestInboxEmission?.archiveStamp ?: ArchiveRevisionStamp.ZERO,
        )

    internal fun inbox(
        queryFlow: Flow<InboxWindowQuery>
    ): Flow<Pair<InboxWindowQuery, InboxWindowData>> =
        inboxStamped(queryFlow).map { emission -> emission.query to emission.data }

    internal fun offlineStamped(
        inFlightIdsFlow: Flow<Set<String>>
    ): Flow<Pair<OfflineDomainData, ArchiveRevisionStamp>> =
        combine(
                throttledStampFlow.map { it.toOfflineStamp() }.distinctUntilChanged(),
                inFlightIdsFlow.distinctUntilChanged(),
            ) { stamp, inFlightIds ->
                stamp to inFlightIds
            }
            .distinctUntilChanged()
            .conflate()
            .map { (stamp, inFlightIds) ->
                beforeDomainLoad?.invoke()
                val loaded =
                    loadOfflineDomainDataFromDao(dao, recentEntries, inFlightIds).also {
                        latestOffline = it
                    }
                loaded to stamp.toArchiveRevisionStamp()
            }
            .flowOn(dispatchers.default)

    internal fun offline(inFlightIdsFlow: Flow<Set<String>>): Flow<OfflineDomainData> =
        offlineStamped(inFlightIdsFlow).map { it.first }

    internal fun readerStamped(
        targetSpecFlow: Flow<ReaderTargetSpec>,
        selectedFeedIdFlow: Flow<String?>,
    ): Flow<Pair<ReaderDomainData, ArchiveRevisionStamp>> =
        combine(
                throttledStampFlow.map { it.toReaderStamp() }.distinctUntilChanged(),
                targetSpecFlow.distinctUntilChanged(),
                selectedFeedIdFlow.distinctUntilChanged(),
            ) { stamp, targetSpec, selectedFeedId ->
                Triple(stamp, targetSpec, selectedFeedId)
            }
            .distinctUntilChanged()
            .conflate()
            .map { (stamp, targetSpec, selectedFeedId) ->
                beforeDomainLoad?.invoke()
                val loaded =
                    loadReaderDomainDataFromDao(
                        dao = dao,
                        recentEntries = recentEntries,
                        targetSpec = targetSpec,
                        selectedFeedId = selectedFeedId,
                    )
                loaded to stamp.toArchiveRevisionStamp()
            }
            .flowOn(dispatchers.default)

    internal fun reader(
        targetEntryIdsFlow: Flow<Set<String>>,
        selectedFeedIdFlow: Flow<String?>,
    ): Flow<ReaderDomainData> =
        readerStamped(
                targetSpecFlow =
                    targetEntryIdsFlow.map { ids ->
                        val first = ids.firstOrNull()
                        val second = ids.drop(1).firstOrNull()
                        ReaderTargetSpec(readerEntryId = first, playerEntryId = second)
                    },
                selectedFeedIdFlow = selectedFeedIdFlow,
            )
            .map { it.first }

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
            .flowOn(dispatchers.default)

    internal fun entryContextModal(entryId: String): Flow<EntryContextModalData> =
        throttledStampFlow
            .map { it.toEntryContextModalStamp() }
            .distinctUntilChanged()
            .conflate()
            .map { loadEntryContextModalDataFromDao(dao, recentEntries, entryId) }
            .flowOn(dispatchers.default)

    internal fun feedContextModal(feedId: String): Flow<FeedContextModalData> =
        throttledStampFlow
            .map { it.toFeedsStamp() }
            .distinctUntilChanged()
            .conflate()
            .map { loadFeedContextModalDataFromDao(dao, feedId) }
            .flowOn(dispatchers.default)

    internal fun areActiveArchiveSlicesHydratedAt(required: ArchiveRevisionStamp): Boolean {
        if (required.isZero) return true
        return ARCHIVE_TRACKED_SLICE_KEYS.all { sliceKey ->
            val activeCount = activeSliceCounts[sliceKey]?.get() ?: 0
            activeCount <= 0 || sliceArchiveStamps[sliceKey]?.isAtLeast(required) == true
        }
    }

    internal fun areActiveBoardSlicesHydratedAt(required: BoardRevisionStamp): Boolean {
        if (required.isZero) return true
        val activeCount = activeSliceCounts[SLICE_KEY_BOARDS]?.get() ?: 0
        return activeCount <= 0 || latestBoardsStamp.get()?.isAtLeast(required) == true
    }

    internal suspend fun prewarmColdStart() {
        syncManager.ensureSyncStatusLoaded()
        catalog.ensureSystemSeeded()
        val epRevBefore = catalog.epWarmupRevision.value
        val hadWarmEpBefore = catalog.hasWarmEpCache()
        val loaded = loadHomeWithWarmEpAlignmentResult(dao, catalog, recentEntries)
        val epRevAfter = catalog.epWarmupRevision.value
        val hadWarmEpAfter = catalog.hasWarmEpCache()
        prewarmCache.recordPrewarm(
            loaded = loaded,
            epRevBefore = epRevBefore,
            epRevAfter = epRevAfter,
            hadWarmEpCache = hadWarmEpBefore && hadWarmEpAfter,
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

    internal fun onTrackedSliceActiveChanged(sliceKey: String, active: Boolean) {
        val counter = activeSliceCounts.computeIfAbsent(sliceKey) { AtomicInteger(0) }
        if (active) {
            counter.incrementAndGet()
        } else {
            counter.updateAndGet { prev -> (prev - 1).coerceAtLeast(0) }
            notifySliceHydrated()
        }
    }

    internal fun recordArchiveSliceCommitted(sliceKey: String, stamp: ArchiveRevisionStamp) {
        if (!stamp.isZero) {
            sliceArchiveStamps.merge(sliceKey, stamp) { prev, next -> prev.maxWith(next) }
        }
        notifySliceHydrated()
    }

    internal fun recordBoardsCommitted(stamp: BoardRevisionStamp) {
        if (!stamp.isZero) {
            latestBoardsStamp.updateAndGet { prev -> prev?.maxWith(stamp) ?: stamp }
        }
        notifySliceHydrated()
    }

    private fun notifySliceHydrated() {
        _hydrationRevision.update { it + 1L }
    }
}

internal fun buildThrottledStampFlow(
    dao: RocheDao,
    catalog: CatalogStore,
    syncManager: SyncManager,
): Flow<RepositoryStampRow> {
    val normalStampEvents =
        combine(
            dao.observeRepositoryStamp().distinctUntilChanged(),
            syncManager.isMultiPagePullActive,
        ) { stamp, multiPagePullActive ->
            StampThrottleEvent(
                value = stamp,
                multiPagePullActive = multiPagePullActive,
                forceFlush = false,
            )
        }
    val localMutationFlushEvents =
        syncManager.localMutationRevision
            .drop(1)
            .filter { syncManager.isMultiPagePullActive.value }
            .conflate()
            .map {
                StampThrottleEvent(
                    value = dao.getRepositoryStamp(),
                    multiPagePullActive = syncManager.isMultiPagePullActive.value,
                    forceFlush = true,
                )
            }
    val multiPagePullStartFlushEvents =
        syncManager.isMultiPagePullActive
            .drop(1)
            .filter { active -> active }
            .conflate()
            .map {
                StampThrottleEvent(
                    value = dao.getRepositoryStamp(),
                    multiPagePullActive = syncManager.isMultiPagePullActive.value,
                    forceFlush = true,
                )
            }
    return flow {
        catalog.ensureSystemSeeded()
        emitAll(
            merge(normalStampEvents, localMutationFlushEvents, multiPagePullStartFlushEvents)
                .throttleDuringMultiPagePullEvents(::mergeRepositoryStampsMax)
                .enforceMonotonicRepositoryStamp()
                .distinctUntilChanged()
        )
    }
}

internal suspend fun resolveHomeEmission(
    dao: RocheDao,
    catalog: CatalogStore,
    recentEntries: RecentEntryCache,
    prewarmCache: ColdStartPrewarmCache,
    homeLoadCount: AtomicInteger,
    stamp: HomeStamp,
    epRev: Long,
    comparisonChanged: Boolean,
): Pair<HomeDomainData, ArchiveRevisionStamp> {
    val prewarmed =
        prewarmCache.consumeMatchingHome(
            stamp = stamp,
            epWarmupRevision = epRev,
            hasWarmEpCacheNow = catalog.hasWarmEpCache(),
            comparisonChanged = comparisonChanged,
        )
    if (prewarmed != null) return prewarmed
    if (comparisonChanged) {
        catalog.prewarmEpInBackgroundIfNeeded()
    } else if (catalog.hasWarmEpCache()) {
        catalog.refreshWarmEpIfStale(includeWtr = true)
    }
    homeLoadCount.incrementAndGet()
    val loaded = loadHomeWithWarmEpAlignment(dao, catalog, recentEntries)
    prewarmCache.commitLiveHome(loaded)
    val archiveStamp =
        ArchiveRevisionStamp(
            entriesStamp = stamp.entriesStamp,
            statesStamp = stamp.statesStamp,
            logsStamp = stamp.logsStamp,
            membersStamp = stamp.membersStamp,
        )
    return loaded to archiveStamp
}

internal suspend fun resolveInboxBatchDismissSummaryEmission(
    dao: RocheDao,
    cache: InboxBatchDismissSummaryCache,
    loadCount: AtomicInteger,
    beforeDomainLoad: (suspend () -> Unit)?,
    nowMillis: () -> Long,
    triggerStamp: InboxInputStamp,
    scope: InboxBatchDismissScopeKey,
): InboxBatchDismissSummaryEmission {
    if (!scope.supportsSummary) {
        val summary = if (scope.selectedFeedId == null) InboxBatchDismissSummary() else null
        return InboxBatchDismissSummaryEmission(scope, summary, triggerStamp)
    }
    if (cache.get(triggerStamp, scope) == null) {
        beforeDomainLoad?.invoke()
    }
    return dao.executeInReadTransaction {
        val liveStamp = dao.getRepositoryStamp().toInboxInputStamp()
        val cached = cache.get(liveStamp, scope)
        if (cached != null) {
            InboxBatchDismissSummaryEmission(scope, cached.summary, liveStamp)
        } else {
            loadCount.incrementAndGet()
            val summary =
                loadInboxBatchDismissSummary(
                    dao = dao,
                    scope = scope,
                    nowInstant = Instant.ofEpochMilli(nowMillis()),
                )
            cache.put(liveStamp, scope, summary, liveStamp.toArchiveRevisionStamp())
            InboxBatchDismissSummaryEmission(scope, summary, liveStamp)
        }
    }
}

internal suspend fun resolveShellUnreadEmission(
    dao: RocheDao,
    prewarmCache: ColdStartPrewarmCache,
    shellUnreadLoadCount: AtomicInteger,
    stamp: ShellStamp,
    optimisticIdsProvider: () -> Set<String>,
): ShellUnreadSnapshot {
    val prewarmed =
        prewarmCache.consumeMatchingShell(
            stamp = stamp,
            hasOptimisticIds = optimisticIdsProvider().isNotEmpty(),
        )
    if (prewarmed != null) return prewarmed
    val archiveStamp =
        ArchiveRevisionStamp(
            entriesStamp = stamp.entriesStamp,
            statesStamp = stamp.statesStamp,
            logsStamp = stamp.logsStamp,
            membersStamp = stamp.membersStamp,
        )
    shellUnreadLoadCount.incrementAndGet()
    return loadShellUnreadSnapshot(dao, optimisticIdsProvider, archiveStamp)
        .also(prewarmCache::commitLiveShell)
}

internal suspend fun loadRawBoardTablesIncremental(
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
        if (prev != null && currentStamp.boardItemStatesStamp == prevStamp?.boardItemStatesStamp) {
            prev.tables.boardItemStates
        } else {
            dao.getAllBoardItemStates()
        }
    return CachedBoardTablesState(currentStamp, RawBoardTables(boards, items, states))
}

internal suspend fun loadShellUnreadSnapshot(
    dao: RocheDao,
    optimisticIdsProvider: () -> Set<String>,
    archiveStamp: ArchiveRevisionStamp = ArchiveRevisionStamp.ZERO,
): ShellUnreadSnapshot = dao.executeInReadTransaction {
    val count = dao.countVisibleUnreadInboxItems()
    val liveIds = optimisticIdsProvider()
    if (liveIds.isEmpty()) {
        ShellUnreadSnapshot(count = count, archiveStamp = archiveStamp)
    } else {
        val unreadIds =
            liveIds.toList().chunked(SHELL_UNREAD_ID_CHUNK_SIZE).flatMapTo(HashSet()) { chunk ->
                dao.getVisibleUnreadInboxIdsIn(chunk)
            }
        ShellUnreadSnapshot(
            count = count,
            queriedIds = liveIds,
            countedVisibleUnreadIds = unreadIds,
            archiveStamp = archiveStamp,
        )
    }
}
