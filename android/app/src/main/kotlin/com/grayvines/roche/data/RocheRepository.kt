package com.grayvines.roche.data

import com.grayvines.roche.data.boards.BOARD_DEFAULT_PAGE_SIZE
import com.grayvines.roche.data.boards.BoardAdapterRegistry
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardPageResult
import com.grayvines.roche.data.boards.BoardPromoteAction
import com.grayvines.roche.data.boards.BoardPromoteResult
import com.grayvines.roche.data.boards.BoardReaderContent
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.boards.DEFAULT_BOARD_POLL_INTERVAL_MINUTES
import com.grayvines.roche.data.catalog.CatalogSearchEntryMatch
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.attachEntryIdentifiers
import com.grayvines.roche.data.catalog.hasYoutubeAlbumBrowseId
import com.grayvines.roche.data.enrichment.AlbumStreamingResolver
import com.grayvines.roche.data.enrichment.withResolvedStreamingIds
import com.grayvines.roche.data.feeds.DEFAULT_YT_BACKFILL_MAX_PAGES
import com.grayvines.roche.data.feeds.YoutubeBackfillCursor
import com.grayvines.roche.data.feeds.YoutubeBackfillResult
import com.grayvines.roche.data.local.BoardItemStateEntity
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PeerNodeDto
import com.grayvines.roche.data.remote.PublicUrlValidator
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.sync.NetworkTierProvider
import com.grayvines.roche.media.DEFAULT_MAX_OFFLINE_CACHE_BYTES
import com.grayvines.roche.media.OfflineCacheManager
import com.grayvines.roche.media.ThumbnailDiskCache
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.model.TagItem
import java.io.File
import java.io.InputStream
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

enum class SavedResourceKind {
    ITEM,
    FEED,
}

data class SaveUrlResult(
    val title: String,
    val kind: SavedResourceKind,
    val queueTitle: String? = null,
) {
    val isFeed: Boolean
        get() = kind == SavedResourceKind.FEED
}

data class ArchiveStateSnapshot(
    val itemId: String,
    val previousStatus: ItemStatus,
    val previousReadAt: String?,
    val wasFinished: Boolean = false,
    val previousProgress: Double = 0.0,
)

data class ReaderItemContent(
    val itemId: String,
    val contentHtml: String?,
    val contentText: String?,
)

data class SyncStatusState(
    val lastSyncedAtIso: String? = null,
    val lastError: String? = null,
    val isAuthError: Boolean = false,
)

data class WorkspaceSearchResult(
    val entries: List<InboxEntry> = emptyList(),
    val snippetsByEntryId: Map<String, String> = emptyMap(),
    val matchedCollectionIds: List<String> = emptyList(),
    val matchedDiaryLogs: List<DiaryEntryItem> = emptyList(),
    val matchedCatalogEntries: List<CatalogSearchEntryMatch> = emptyList(),
    val catalogTotalCount: Int = 0,
)

data class RepositorySnapshot(
    val entries: List<InboxEntry>,
    val feeds: List<FeedItem>,
    val tags: List<TagItem>,
    val activePeers: List<PeerNodeDto> = emptyList(),
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val boards: List<BoardSummary> = emptyList(),
    val boardItems: Map<String, List<BoardItemView>> = emptyMap(),
    val boardItemStates: Map<Pair<String, String>, BoardItemStateEntity> = emptyMap(),
    val diaryRevisionStamp: String = "",
    val catalogRevisionStamp: String = "",
    val audioQueueEntryIds: List<String> = emptyList(),
)

internal class RocheRepositoryComponents(
    val sync: SyncManager,
    val catalog: CatalogStore,
    val snapshotStream: WorkspaceSnapshotStream,
    val inbox: InboxRepository,
    val feeds: FeedRepository,
    val boards: BoardRepository,
    val audioQueue: AudioQueueStore,
    val albumStreamingResolver: AlbumStreamingResolver?,
)

@Suppress("TooManyFunctions", "LongParameterList")
class RocheRepository
internal constructor(
    val sync: SyncManager,
    val catalog: CatalogStore,
    val snapshotStream: WorkspaceSnapshotStream,
    val inbox: InboxRepository,
    val feeds: FeedRepository,
    val boards: BoardRepository,
    val audioQueue: AudioQueueStore,
    private val albumStreamingResolver: AlbumStreamingResolver? = null,
) {
    val isSyncActive: StateFlow<Boolean>
        get() = sync.isSyncActive

    val syncStatus: StateFlow<SyncStatusState>
        get() = sync.syncStatus

    val inFlightOfflineEntryIds: StateFlow<Set<String>>
        get() = inbox.inFlightOfflineEntryIds

    val snapshot: Flow<RepositorySnapshot>
        get() = snapshotStream.snapshot

    internal val latestSnapshot: RepositorySnapshot?
        get() = snapshotStream.latestSnapshot

    internal val unifiedSnapshotLoader: UnifiedSnapshotLoader
        get() = snapshotStream.unifiedSnapshotLoader

    internal val hasBackgroundScope: Boolean
        get() = feeds.hasBackgroundScope

    private val prewarmedAlbumKeys: MutableSet<String> = Collections.synchronizedSet(HashSet())

    private constructor(
        components: RocheRepositoryComponents
    ) : this(
        sync = components.sync,
        catalog = components.catalog,
        snapshotStream = components.snapshotStream,
        inbox = components.inbox,
        feeds = components.feeds,
        boards = components.boards,
        audioQueue = components.audioQueue,
        albumStreamingResolver = components.albumStreamingResolver,
    )

    /**
     * Convenience constructor that wires default focused repositories. When a custom [catalogStore]
     * is supplied, it must share [database]'s `writeLock` and retains its own `mutationNotifier`.
     */
    constructor(
        database: RocheDatabase,
        serverApi: RocheServerApi,
        settings: SettingsRepository,
        cacheDir: File? = null,
        networkTierProvider: NetworkTierProvider = NetworkTierProvider { NetworkTier.WIFI },
        backgroundScope: CoroutineScope? = null,
        albumStreamingResolver: AlbumStreamingResolver? = null,
        thumbnailDiskCache: ThumbnailDiskCache = ThumbnailDiskCache(cacheDir),
        catalogStore: CatalogStore? = null,
        publicWebFetcher: PublicWebFetcher = PublicWebFetcher(),
        maxOfflineCacheBytes: Long = DEFAULT_MAX_OFFLINE_CACHE_BYTES,
        clockMs: () -> Long = System::currentTimeMillis,
    ) : this(
        buildRepositoryComponents(
            database = database,
            serverApi = serverApi,
            settings = settings,
            cacheDir = cacheDir,
            networkTierProvider = networkTierProvider,
            backgroundScope = backgroundScope,
            albumStreamingResolver = albumStreamingResolver,
            thumbnailDiskCache = thumbnailDiskCache,
            catalogStore = catalogStore,
            publicWebFetcher = publicWebFetcher,
            maxOfflineCacheBytes = maxOfflineCacheBytes,
            clockMs = clockMs,
        )
    )

    suspend fun prewarm(): RepositorySnapshot = snapshotStream.prewarm()

    internal suspend fun loadPersistedSyncStatus(): SyncStatusState = sync.loadPersistedSyncStatus()

    suspend fun resolveCollectionDrawStreaming(
        draw: CollectionDrawSnapshot,
        includeWikipedia: Boolean = false,
    ): CollectionDrawSnapshot {
        val resolver = albumStreamingResolver ?: return draw
        if (!draw.isMusicKind) return draw
        val resolved = resolver.resolveStreamingIds(draw, includeWikipedia = includeWikipedia)
        if (resolved.isNotEmpty() && draw.entryId.isNotBlank()) {
            catalog.attachEntryIdentifiers(draw.entryId, resolved)
        }
        return draw.withResolvedStreamingIds(resolved)
    }

    suspend fun prewarmCollectionDraw(draw: CollectionDrawSnapshot) {
        if (albumStreamingResolver == null || draw.kind != EntryKind.ALBUM) return
        if (draw.hasYoutubeAlbumBrowseId && !draw.wikipediaUrl.isNullOrBlank()) return
        val dedupKey = draw.entryId.ifBlank { "${draw.creator}|${draw.title}|${draw.spotifyId}" }
        if (!prewarmedAlbumKeys.add(dedupKey)) return
        resolveCollectionDrawStreaming(draw, includeWikipedia = draw.wikipediaUrl.isNullOrBlank())
    }

    internal suspend fun loadInboxEntry(entryId: String): InboxEntry? =
        inbox.loadInboxEntry(entryId)

    internal suspend fun loadInboxEntriesByIds(entryIds: List<String>): List<InboxEntry> =
        inbox.loadInboxEntriesByIds(entryIds)

    internal suspend fun loadFeedPlaybackTarget(feedId: String): FeedPlaybackTarget? =
        feeds.loadFeedPlaybackTarget(feedId)

    internal suspend fun searchDeepEntries(rawQuery: String): List<InboxEntry> =
        inbox.searchDeepEntries(rawQuery)

    internal suspend fun searchWorkspace(
        rawQuery: String,
        catalogLimit: Int = DEFAULT_CATALOG_WORKSPACE_SEARCH_LIMIT,
    ): WorkspaceSearchResult = inbox.searchWorkspace(rawQuery, catalogLimit)

    fun currentNetworkTier(): NetworkTier = sync.currentNetworkTier()

    suspend fun setArchiveState(itemId: String, archived: Boolean): ItemStatus? =
        inbox.setArchiveState(itemId = itemId, archived = archived)

    internal suspend fun setArchiveStateWithSnapshot(
        itemId: String,
        archived: Boolean,
    ): ArchiveStateSnapshot? =
        inbox.setArchiveStateWithSnapshot(itemId = itemId, archived = archived)

    internal suspend fun restoreStatus(
        itemId: String,
        status: ItemStatus,
        readAt: String? = null,
        wasFinished: Boolean = false,
        previousProgress: Double = 0.0,
    ) =
        inbox.restoreStatus(
            itemId = itemId,
            status = status,
            readAt = readAt,
            wasFinished = wasFinished,
            previousProgress = previousProgress,
        )

    internal suspend fun restoreArchiveSnapshots(snapshots: List<ArchiveStateSnapshot>) =
        inbox.restoreArchiveSnapshots(snapshots)

    suspend fun setReadState(itemId: String, isRead: Boolean) =
        inbox.setReadState(itemId = itemId, isRead = isRead)

    suspend fun toggleReadState(itemId: String): Boolean = inbox.toggleReadState(itemId)

    suspend fun toggleStar(itemId: String, targetFavorite: Boolean? = null): Boolean =
        inbox.toggleStar(itemId = itemId, targetFavorite = targetFavorite)

    suspend fun toggleOfflineCache(itemId: String): Boolean = inbox.toggleOfflineCache(itemId)

    suspend fun cacheEntryOffline(itemId: String): Boolean = inbox.cacheEntryOffline(itemId)

    suspend fun removeOfflineCache(itemId: String): Boolean = inbox.removeOfflineCache(itemId)

    internal suspend fun hydrateItemContentIfNeeded(
        itemId: String,
        onLocalLoaded: (ReaderItemContent) -> Unit = {},
    ): ReaderItemContent? =
        inbox.hydrateItemContentIfNeeded(itemId = itemId, onLocalLoaded = onLocalLoaded)

    internal suspend fun fetchFullArticleContent(
        itemId: String,
        shouldUndoAutoFinish: () -> Boolean = { false },
    ): Result<Pair<ReaderItemContent, Boolean>> =
        inbox.fetchFullArticleContent(
            itemId = itemId,
            shouldUndoAutoFinish = shouldUndoAutoFinish,
        )

    internal suspend fun archiveEntriesBatch(
        entryIds: List<String>,
        feedId: String? = null,
        allUnread: Boolean = false,
    ): Int = inbox.archiveEntriesBatch(entryIds = entryIds, feedId = feedId, allUnread = allUnread)

    internal suspend fun archiveBatchWithSnapshots(
        entryIds: List<String>,
        feedId: String? = null,
        allUnread: Boolean = false,
    ): List<ArchiveStateSnapshot> =
        inbox.archiveBatchWithSnapshots(entryIds = entryIds, feedId = feedId, allUnread = allUnread)

    suspend fun setFeedAutoDownload(feedId: String, enabled: Boolean) =
        feeds.setFeedAutoDownload(feedId = feedId, enabled = enabled)

    suspend fun setFeedPlaybackSpeed(feedId: String, speed: Float?) =
        feeds.setFeedPlaybackSpeed(feedId = feedId, speed = speed)

    suspend fun updatePodcastFeedSettings(
        feedId: String,
        settings: PodcastFeedSettings,
    ): Result<PodcastFeedSettings> =
        feeds.updatePodcastFeedSettings(feedId = feedId, settings = settings)

    fun resolveAudioPlaybackSource(entry: InboxEntry): String =
        inbox.resolveAudioPlaybackSource(entry)

    fun resolveRemoteAudioUrl(entry: InboxEntry): String? = inbox.resolveRemoteAudioUrl(entry)

    internal suspend fun importOpml(opmlXml: String): Result<Int> = feeds.importOpml(opmlXml)

    internal suspend fun exportOpml(): Result<String> = feeds.exportOpml()

    internal suspend fun updateReadProgress(
        itemId: String,
        progress: Double,
        recordPlayedTimestamp: Boolean = false,
        syncRemote: Boolean = true,
        fromAudioPlayback: Boolean? = null,
    ): Boolean =
        inbox.updateReadProgress(
            itemId = itemId,
            progress = progress,
            recordPlayedTimestamp = recordPlayedTimestamp,
            syncRemote = syncRemote,
            fromAudioPlayback = fromAudioPlayback,
        )

    internal suspend fun recordEpisodePlaybackStarted(itemId: String) =
        inbox.recordEpisodePlaybackStarted(itemId)

    internal suspend fun toggleTagOnItem(itemId: String, tagName: String) =
        inbox.toggleTagOnItem(itemId = itemId, tagName = tagName)

    internal suspend fun renameFeed(feedId: String, newTitle: String): String? =
        feeds.renameFeed(feedId = feedId, newTitle = newTitle)

    internal suspend fun updateFeedUrl(
        feedId: String,
        rawNewUrl: String,
    ): Result<Pair<String, Boolean>> = feeds.updateFeedUrl(feedId = feedId, rawNewUrl = rawNewUrl)

    internal suspend fun setFeedType(feedId: String, targetType: FeedType): Result<FeedType> =
        feeds.setFeedType(feedId = feedId, targetType = targetType)

    suspend fun setFeedIncludeShorts(feedId: String, includeShorts: Boolean): Result<Boolean> =
        feeds.setFeedIncludeShorts(feedId = feedId, includeShorts = includeShorts)

    suspend fun setFeedFetchFullContent(
        feedId: String,
        fetchFullContent: Boolean,
    ): Result<Boolean> =
        feeds.setFeedFetchFullContent(feedId = feedId, fetchFullContent = fetchFullContent)

    suspend fun toggleFeedArchive(feedId: String): Result<Pair<String, Boolean>> =
        feeds.toggleFeedArchive(feedId)

    internal suspend fun applyTagToFeedItems(feedId: String, tagName: String): Int =
        feeds.applyTagToFeedItems(feedId = feedId, tagName = tagName)

    suspend fun refreshFeed(feedId: String): Result<String> = feeds.refreshFeed(feedId)

    suspend fun backfillYoutubeFeed(
        feedId: String,
        cursor: YoutubeBackfillCursor? = null,
        maxPages: Int = DEFAULT_YT_BACKFILL_MAX_PAGES,
        skipKnownPages: Boolean = true,
    ): YoutubeBackfillResult =
        feeds.backfillYoutubeFeed(
            feedId = feedId,
            cursor = cursor,
            maxPages = maxPages,
            skipKnownPages = skipKnownPages,
        )

    suspend fun deleteFeed(feedId: String): Result<String> = feeds.deleteFeed(feedId)

    internal suspend fun cachedItemBytesByEntryId(): Map<String, Long> =
        inbox.cachedItemBytesByEntryId()

    internal suspend fun totalOfflineCacheBytes(): Long = inbox.totalOfflineCacheBytes()

    internal suspend fun enrichCatalogEntryOnline(entryId: String): Result<Boolean> =
        feeds.enrichCatalogEntryOnline(entryId)

    suspend fun deleteItem(itemId: String): Result<String> = inbox.deleteItem(itemId)

    suspend fun saveUrlOrFeed(
        inputUrl: String,
        titleOverride: String?,
        tagCsv: String,
        feedType: FeedType? = null,
    ): SaveUrlResult =
        feeds.saveUrlOrFeed(
            inputUrl = inputUrl,
            titleOverride = titleOverride,
            tagCsv = tagCsv,
            feedType = feedType,
        )

    suspend fun addUrlToWantToRead(
        inputUrl: String,
        titleOverride: String? = null,
        tagCsv: String = "",
        forcedContentType: ContentType? = null,
        pdfInputStream: InputStream? = null,
        awaitPdfCacheCopy: Boolean = false,
        allowOverwriteExistingPdf: Boolean = false,
    ): SaveUrlResult =
        feeds.addUrlToWantToRead(
            inputUrl = inputUrl,
            titleOverride = titleOverride,
            tagCsv = tagCsv,
            forcedContentType = forcedContentType,
            pdfInputStream = pdfInputStream,
            awaitPdfCacheCopy = awaitPdfCacheCopy,
            allowOverwriteExistingPdf = allowOverwriteExistingPdf,
        )

    suspend fun discoverAndSubscribeFeed(
        inputUrl: String,
        titleOverride: String? = null,
        feedType: FeedType? = null,
    ): Result<SaveUrlResult> =
        feeds.discoverAndSubscribeFeed(
            inputUrl = inputUrl,
            titleOverride = titleOverride,
            feedType = feedType,
        )

    fun subscribeFeedInBackground(
        inputUrl: String,
        titleOverride: String? = null,
        feedType: FeedType? = null,
        onComplete: (Result<SaveUrlResult>) -> Unit = {},
    ) =
        feeds.subscribeFeedInBackground(
            inputUrl = inputUrl,
            titleOverride = titleOverride,
            feedType = feedType,
            onComplete = onComplete,
        )

    internal suspend fun discoverServer(
        tailnetDomains: List<String> = emptyList()
    ): Result<String> = sync.discoverServer(tailnetDomains)

    suspend fun pairWithCode(
        serverUrl: String,
        pairingCode: String,
        deviceName: String,
    ): Result<String> =
        sync.pairWithCode(
            serverUrl = serverUrl,
            pairingCode = pairingCode,
            deviceName = deviceName,
        )

    suspend fun syncWithServer(): Result<Int> = sync.syncWithServer()

    suspend fun syncWithLocalFallback(
        requirePairedWhenServerConfigured: Boolean = false,
        forceServerAttempt: Boolean = true,
    ): Result<SyncFallbackOutcome> =
        sync.syncWithLocalFallback(
            requirePairedWhenServerConfigured = requirePairedWhenServerConfigured,
            forceServerAttempt = forceServerAttempt,
        )

    fun resetServerBackoff() = sync.resetServerBackoff()

    suspend fun pollDueFeedsOnDeviceNow(): Result<Int> = sync.pollDueFeedsOnDeviceNow()

    suspend fun runBackgroundPeerSyncAndPoll(): Result<Int> = sync.runBackgroundPeerSyncAndPoll()

    internal suspend fun markFeedItemFinished(itemId: String): String? =
        inbox.markFeedItemFinished(itemId)

    internal suspend fun unfinishFeedItem(itemId: String): Boolean = inbox.unfinishFeedItem(itemId)

    internal suspend fun prepareFeedItemForRank(itemId: String): Pair<String, EntryKind>? =
        inbox.prepareFeedItemForRank(itemId)

    suspend fun createBoard(
        adapterType: BoardAdapterType = BoardAdapterType.HACKER_NEWS,
        sectionOrUrl: String,
        title: String? = null,
        pollInterval: Int = DEFAULT_BOARD_POLL_INTERVAL_MINUTES,
    ): Result<BoardSummary> =
        boards.createBoard(
            adapterType = adapterType,
            sectionOrUrl = sectionOrUrl,
            title = title,
            pollInterval = pollInterval,
        )

    suspend fun updateBoard(
        boardId: String,
        title: String? = null,
        pollInterval: Int? = null,
        isActive: Boolean? = null,
        orderMode: BoardOrderMode? = null,
    ): Result<BoardSummary> =
        boards.updateBoard(
            boardId = boardId,
            title = title,
            pollInterval = pollInterval,
            isActive = isActive,
            orderMode = orderMode,
        )

    suspend fun deleteBoard(boardId: String): Result<String> = boards.deleteBoard(boardId)

    suspend fun refreshBoard(boardId: String): Result<Int> = boards.refreshBoard(boardId)

    suspend fun refreshAllBoards(): Result<Int> = boards.refreshAllBoards()

    suspend fun fetchLiveBoardPage(
        boardId: String,
        offset: Int,
        limit: Int = BOARD_DEFAULT_PAGE_SIZE,
    ): Result<BoardPageResult> =
        boards.fetchLiveBoardPage(boardId = boardId, offset = offset, limit = limit)

    suspend fun markBoardItemSeen(boardId: String, externalId: String): Boolean =
        boards.markBoardItemSeen(boardId = boardId, externalId = externalId)

    suspend fun dismissBoardItem(
        boardId: String,
        externalId: String,
        itemUrl: String? = null,
    ): Boolean =
        boards.dismissBoardItem(boardId = boardId, externalId = externalId, itemUrl = itemUrl)

    suspend fun undismissBoardItem(
        boardId: String,
        externalId: String,
        itemUrl: String? = null,
    ): Boolean =
        boards.undismissBoardItem(boardId = boardId, externalId = externalId, itemUrl = itemUrl)

    suspend fun loadBoardItemReader(
        boardId: String,
        externalId: String,
        fallbackItem: BoardItemView? = null,
        forceRefresh: Boolean = false,
    ): Result<BoardReaderContent> =
        boards.loadBoardItemReader(
            boardId = boardId,
            externalId = externalId,
            fallbackItem = fallbackItem,
            forceRefresh = forceRefresh,
        )

    suspend fun unfinishBoardItem(
        boardId: String,
        externalId: String,
        entryId: String,
    ): Result<Unit> =
        boards.unfinishBoardItem(boardId = boardId, externalId = externalId, entryId = entryId)

    suspend fun promoteBoardItem(
        boardId: String,
        externalId: String,
        action: BoardPromoteAction,
        fallbackItem: BoardItemView? = null,
        extractedHtml: String? = null,
        notes: String? = null,
        tagName: String? = null,
        listId: String? = null,
    ): Result<BoardPromoteResult> =
        boards.promoteBoardItem(
            boardId = boardId,
            externalId = externalId,
            action = action,
            fallbackItem = fallbackItem,
            extractedHtml = extractedHtml,
            notes = notes,
            tagName = tagName,
            listId = listId,
        )

    companion object {
        @Suppress("LongParameterList")
        fun filterEntries(
            entries: List<InboxEntry>,
            filter: InboxFilter,
            searchQuery: String = "",
            selectedTag: String? = null,
            selectedFeedId: String? = null,
            formatFilter: InboxFormatFilter = InboxFormatFilter.ALL,
        ): List<InboxEntry> =
            filterInboxEntries(
                entries = entries,
                filter = filter,
                searchQuery = searchQuery,
                selectedTag = selectedTag,
                selectedFeedId = selectedFeedId,
                formatFilter = formatFilter,
            )
    }
}

@Suppress("LongParameterList")
internal fun buildRepositoryComponents(
    database: RocheDatabase,
    serverApi: RocheServerApi,
    settings: SettingsRepository,
    cacheDir: File?,
    networkTierProvider: NetworkTierProvider,
    backgroundScope: CoroutineScope?,
    albumStreamingResolver: AlbumStreamingResolver?,
    thumbnailDiskCache: ThumbnailDiskCache,
    catalogStore: CatalogStore?,
    publicWebFetcher: PublicWebFetcher,
    maxOfflineCacheBytes: Long,
    clockMs: () -> Long = System::currentTimeMillis,
): RocheRepositoryComponents {
    require(catalogStore == null || catalogStore.writeLock === database.writeLock) {
        "CatalogStore must share database.writeLock"
    }
    val syncManagerRef = AtomicReference<SyncManager?>(null)
    val offlineCacheManager =
        OfflineCacheManager(
            dao = database.dao(),
            serverApi = serverApi,
            publicWebFetcher = publicWebFetcher,
            settings = settings,
            cacheDir = cacheDir,
            thumbnailDiskCache = thumbnailDiskCache,
            maxOfflineCacheBytes = maxOfflineCacheBytes,
            writeLock = database.writeLock,
            isServerReachable = { serverUrl ->
                PublicUrlValidator.isServerEndpointAllowed(
                    rawServerUrl = serverUrl,
                    isVpnActive = networkTierProvider::isVpnTransportActive,
                ) && !(syncManagerRef.get()?.isServerInBackoff() ?: false)
            },
            onServerTransportFailure = { syncManagerRef.get()?.recordServerTransportFailure() },
        )
    val boardAdapterRegistry = BoardAdapterRegistry.default(publicWebFetcher)
    val (syncManager, resolvedCatalog) =
        buildSyncAndCatalog(
            database = database,
            serverApi = serverApi,
            settings = settings,
            networkTierProvider = networkTierProvider,
            publicWebFetcher = publicWebFetcher,
            boardAdapterRegistry = boardAdapterRegistry,
            offlineCacheManager = offlineCacheManager,
            catalogStore = catalogStore,
            backgroundScope = backgroundScope,
            clockMs = clockMs,
        )
    syncManagerRef.set(syncManager)
    return buildDomainRepositories(
        database = database,
        serverApi = serverApi,
        settings = settings,
        cacheDir = cacheDir,
        backgroundScope = backgroundScope,
        albumStreamingResolver = albumStreamingResolver,
        publicWebFetcher = publicWebFetcher,
        offlineCacheManager = offlineCacheManager,
        boardAdapterRegistry = boardAdapterRegistry,
        syncManager = syncManager,
        resolvedCatalog = resolvedCatalog,
    )
}

@Suppress("LongParameterList")
private fun buildDomainRepositories(
    database: RocheDatabase,
    serverApi: RocheServerApi,
    settings: SettingsRepository,
    cacheDir: File?,
    backgroundScope: CoroutineScope?,
    albumStreamingResolver: AlbumStreamingResolver?,
    publicWebFetcher: PublicWebFetcher,
    offlineCacheManager: OfflineCacheManager,
    boardAdapterRegistry: BoardAdapterRegistry,
    syncManager: SyncManager,
    resolvedCatalog: CatalogStore,
): RocheRepositoryComponents {
    val snapshotStream =
        WorkspaceSnapshotStream(
            database = database,
            catalog = resolvedCatalog,
            syncManager = syncManager,
        )
    val inbox =
        InboxRepository(
            database = database,
            catalog = resolvedCatalog,
            offlineCacheManager = offlineCacheManager,
            localPeerIdProvider = syncManager::currentLocalPeerId,
            mutationNotifier = syncManager,
            latestSnapshotProvider = { snapshotStream.latestSnapshot },
            cacheDir = cacheDir,
        )
    val feeds =
        FeedRepository(
            database = database,
            serverApi = serverApi,
            publicWebFetcher = publicWebFetcher,
            settings = settings,
            catalog = resolvedCatalog,
            offlineCacheManager = offlineCacheManager,
            syncManager = syncManager,
            mutationNotifier = syncManager,
            cacheDir = cacheDir,
            backgroundScope = backgroundScope,
        )
    val boards =
        BoardRepository(
            database = database,
            publicWebFetcher = publicWebFetcher,
            settings = settings,
            catalog = resolvedCatalog,
            boardAdapterRegistry = boardAdapterRegistry,
            syncManager = syncManager,
            feedRepository = feeds,
        )
    val audioQueue =
        AudioQueueStore(
            database = database,
            catalog = resolvedCatalog,
            localPeerIdProvider = syncManager::currentLocalPeerId,
            mutationNotifier = syncManager,
        )
    return RocheRepositoryComponents(
        sync = syncManager,
        catalog = resolvedCatalog,
        snapshotStream = snapshotStream,
        inbox = inbox,
        feeds = feeds,
        boards = boards,
        audioQueue = audioQueue,
        albumStreamingResolver = albumStreamingResolver,
    )
}

@Suppress("LongParameterList")
private fun buildSyncAndCatalog(
    database: RocheDatabase,
    serverApi: RocheServerApi,
    settings: SettingsRepository,
    networkTierProvider: NetworkTierProvider,
    publicWebFetcher: PublicWebFetcher,
    boardAdapterRegistry: BoardAdapterRegistry,
    offlineCacheManager: OfflineCacheManager,
    catalogStore: CatalogStore?,
    backgroundScope: CoroutineScope?,
    clockMs: () -> Long = System::currentTimeMillis,
): Pair<SyncManager, CatalogStore> {
    val catalogRef = AtomicReference<CatalogStore?>(null)
    val syncManager =
        SyncManager(
            database = database,
            serverApi = serverApi,
            settings = settings,
            networkTierProvider = networkTierProvider,
            publicWebFetcher = publicWebFetcher,
            boardAdapterRegistry = boardAdapterRegistry,
            offlineCacheManager = offlineCacheManager,
            catalogProvider = { checkNotNull(catalogRef.get()) { "CatalogStore not initialized" } },
            backgroundScope = backgroundScope,
            clockMs = clockMs,
        )
    val resolvedCatalog =
        catalogStore
            ?: CatalogStore(
                dao = database.dao(),
                writeLock = database.writeLock,
                mutationNotifier = syncManager,
                localPeerIdProvider = syncManager::currentLocalPeerId,
            )
    catalogRef.set(resolvedCatalog)
    return syncManager to resolvedCatalog
}
