package com.grayvines.roche.data

import com.grayvines.roche.data.boards.BoardAdapterRegistry
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.catalog.CatalogSearchEntryMatch
import com.grayvines.roche.data.catalog.CatalogSeeder
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.attachEntryIdentifiers
import com.grayvines.roche.data.catalog.hasYoutubeAlbumBrowseId
import com.grayvines.roche.data.enrichment.AlbumStreamingResolver
import com.grayvines.roche.data.enrichment.withResolvedStreamingIds
import com.grayvines.roche.data.local.BoardItemStateEntity
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PeerNodeDto
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.sync.NetworkTierProvider
import com.grayvines.roche.data.sync.ServerConnectivityState
import com.grayvines.roche.media.DEFAULT_MAX_OFFLINE_CACHE_BYTES
import com.grayvines.roche.media.OfflineCacheManager
import com.grayvines.roche.media.ThumbnailDiskCache
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.TagItem
import java.io.File
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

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
    val summary: String? = null,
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
) {
    val visibleInboxUnreadCount: Int by
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            var count = 0
            for (entry in entries) {
                if (entry.visibleInFeedInbox && entry.isNew) {
                    count++
                }
            }
            count
        }
}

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
    val snapshot: Flow<RepositorySnapshot>
        get() = snapshotStream.snapshot

    internal val latestSnapshot: RepositorySnapshot?
        get() = snapshotStream.latestSnapshot

    private val prewarmedAlbumKeys: MutableSet<String> = Collections.synchronizedSet(HashSet())

    suspend fun prewarm(): RepositorySnapshot = snapshotStream.prewarm()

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

    private class GraphInputs(
        val database: RocheDatabase,
        val serverApi: RocheServerApi,
        val settings: SettingsRepository,
        val cacheDir: File?,
        val networkTierProvider: NetworkTierProvider,
        val backgroundScope: CoroutineScope?,
        val albumStreamingResolver: AlbumStreamingResolver?,
        val thumbnailDiskCache: ThumbnailDiskCache,
        val catalogStore: CatalogStore?,
        val publicWebFetcher: PublicWebFetcher,
        val maxOfflineCacheBytes: Long,
        val clockMs: () -> Long,
        val serverConnectivity: ServerConnectivityState,
        val localPeerIdProvider: suspend () -> String,
        val beforeSnapshotLoad: (suspend () -> Unit)? = null,
    )

    private class CoreGraph(
        val offlineCache: OfflineCacheManager,
        val boardRegistry: BoardAdapterRegistry,
        val sync: SyncManager,
        val catalog: CatalogStore,
    )

    companion object {
        /**
         * Single acyclic repository graph factory shared by [com.grayvines.roche.AppGraph] and
         * tests. When a custom [catalogStore] is supplied, it must share [database]'s `writeLock`
         * and retains its own `mutationNotifier`.
         */
        internal fun create(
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
            serverConnectivity: ServerConnectivityState =
                ServerConnectivityState(
                    isVpnActive = networkTierProvider::isVpnTransportActive,
                    clockMs = clockMs,
                ),
            beforeSnapshotLoad: (suspend () -> Unit)? = null,
        ): RocheRepository {
            require(catalogStore == null || catalogStore.writeLock === database.writeLock) {
                "CatalogStore must share database.writeLock"
            }
            val inputs =
                GraphInputs(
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
                    serverConnectivity = serverConnectivity,
                    localPeerIdProvider = settings::currentLocalPeerId,
                    beforeSnapshotLoad = beforeSnapshotLoad,
                )
            return assembleRepositories(inputs, createCoreGraph(inputs))
        }

        private fun createCoreGraph(inputs: GraphInputs): CoreGraph {
            val db = inputs.database
            val seeder = CatalogSeeder(db.dao(), db.writeLock, inputs.localPeerIdProvider)
            val offlineCache =
                OfflineCacheManager(
                    dao = db.dao(),
                    serverApi = inputs.serverApi,
                    publicWebFetcher = inputs.publicWebFetcher,
                    settings = inputs.settings,
                    cacheDir = inputs.cacheDir,
                    thumbnailDiskCache = inputs.thumbnailDiskCache,
                    maxOfflineCacheBytes = inputs.maxOfflineCacheBytes,
                    writeLock = db.writeLock,
                    isServerReachable = inputs.serverConnectivity::isServerEndpointReachable,
                    onServerTransportFailure = inputs.serverConnectivity::recordTransportFailure,
                    networkTierProvider = inputs.networkTierProvider,
                )
            val boardRegistry = BoardAdapterRegistry.default(inputs.publicWebFetcher)
            val sync =
                SyncManager(
                    database = db,
                    serverApi = inputs.serverApi,
                    settings = inputs.settings,
                    networkTierProvider = inputs.networkTierProvider,
                    publicWebFetcher = inputs.publicWebFetcher,
                    boardAdapterRegistry = boardRegistry,
                    offlineCacheManager = offlineCache,
                    catalogSync = inputs.catalogStore ?: seeder,
                    backgroundScope = inputs.backgroundScope,
                    clockMs = inputs.clockMs,
                    serverConnectivity = inputs.serverConnectivity,
                )
            val catalog =
                inputs.catalogStore
                    ?: CatalogStore(
                        dao = db.dao(),
                        writeLock = db.writeLock,
                        seeder = seeder,
                        mutationNotifier = sync,
                        localPeerIdProvider = inputs.localPeerIdProvider,
                    )
            return CoreGraph(offlineCache, boardRegistry, sync, catalog)
        }

        private fun assembleRepositories(inputs: GraphInputs, core: CoreGraph): RocheRepository {
            val snapshotStream =
                WorkspaceSnapshotStream(
                    database = inputs.database,
                    catalog = core.catalog,
                    syncManager = core.sync,
                    beforeSnapshotLoad = inputs.beforeSnapshotLoad,
                )
            val inbox =
                InboxRepository(
                    database = inputs.database,
                    catalog = core.catalog,
                    offlineCacheManager = core.offlineCache,
                    localPeerIdProvider = inputs.localPeerIdProvider,
                    mutationNotifier = core.sync,
                    latestSnapshotProvider = { snapshotStream.latestSnapshot },
                    cacheDir = inputs.cacheDir,
                )
            val feeds =
                FeedRepository(
                    database = inputs.database,
                    serverApi = inputs.serverApi,
                    publicWebFetcher = inputs.publicWebFetcher,
                    settings = inputs.settings,
                    catalog = core.catalog,
                    offlineCacheManager = core.offlineCache,
                    syncManager = core.sync,
                    mutationNotifier = core.sync,
                    cacheDir = inputs.cacheDir,
                    backgroundScope = inputs.backgroundScope,
                )
            val boards =
                BoardRepository(
                    database = inputs.database,
                    publicWebFetcher = inputs.publicWebFetcher,
                    settings = inputs.settings,
                    catalog = core.catalog,
                    boardAdapterRegistry = core.boardRegistry,
                    syncManager = core.sync,
                    feedRepository = feeds,
                )
            val audioQueue =
                AudioQueueStore(
                    database = inputs.database,
                    catalog = core.catalog,
                    localPeerIdProvider = inputs.localPeerIdProvider,
                    mutationNotifier = core.sync,
                )
            return RocheRepository(
                sync = core.sync,
                catalog = core.catalog,
                snapshotStream = snapshotStream,
                inbox = inbox,
                feeds = feeds,
                boards = boards,
                audioQueue = audioQueue,
                albumStreamingResolver = inputs.albumStreamingResolver,
            )
        }
    }
}
