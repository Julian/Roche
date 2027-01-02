package com.grayvines.roche.data

import com.grayvines.roche.core.RocheDispatchers
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.core.truncatePlainTextByCodePoints
import com.grayvines.roche.data.boards.BoardAdapterRegistry
import com.grayvines.roche.data.catalog.CatalogSearchEntryMatch
import com.grayvines.roche.data.catalog.CatalogSeeder
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.attachEntryIdentifiers
import com.grayvines.roche.data.catalog.hasYoutubeAlbumBrowseId
import com.grayvines.roche.data.enrichment.AlbumStreamingResolver
import com.grayvines.roche.data.enrichment.withResolvedStreamingIds
import com.grayvines.roche.data.feeds.SharedDocumentCacheStore
import com.grayvines.roche.data.feeds.SharedPdfCacheStore
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.sync.NetworkTierProvider
import com.grayvines.roche.data.sync.ServerConnectivityState
import com.grayvines.roche.media.DEFAULT_MAX_OFFLINE_CACHE_BYTES
import com.grayvines.roche.media.OfflineCacheManager
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import java.io.File
import java.util.Collections
import kotlinx.coroutines.CoroutineScope

enum class SavedResourceKind {
    ITEM,
    FEED,
}

enum class FeedSubscribeOutcome {
    SUBSCRIBED,
    ALREADY_SUBSCRIBED,
    RESUMED,
}

private const val DEFAULT_FEED_SUBSCRIBE_TITLE_MAX = 48

internal fun formatFeedSubscribeSuccessMessage(
    title: String,
    outcome: FeedSubscribeOutcome?,
    maxTitleLength: Int = DEFAULT_FEED_SUBSCRIBE_TITLE_MAX,
): String {
    val clipped =
        truncatePlainTextByCodePoints(stripInlineMathDelimiters(title).trim(), maxTitleLength)
    return when (outcome) {
        FeedSubscribeOutcome.RESUMED ->
            if (clipped.isEmpty()) "Resumed feed" else "Resumed \"$clipped\""
        FeedSubscribeOutcome.ALREADY_SUBSCRIBED ->
            if (clipped.isEmpty()) "Already subscribed" else "Already subscribed to \"$clipped\""
        FeedSubscribeOutcome.SUBSCRIBED,
        null -> if (clipped.isEmpty()) "Subscribed to feed" else "Subscribed to \"$clipped\""
    }
}

data class SaveUrlResult(
    val title: String,
    val kind: SavedResourceKind,
    val queueTitle: String? = null,
    val entryId: String? = null,
    val wasNewlyInserted: Boolean = false,
    val queueCollectionId: String? = null,
    val feedId: String? = null,
    val subscribeOutcome: FeedSubscribeOutcome? = null,
)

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
    val matchedFeeds: List<FeedItem> = emptyList(),
    val matchedCollectionIds: List<String> = emptyList(),
    val matchedDiaryLogs: List<DiaryEntryItem> = emptyList(),
    val matchedCatalogEntries: List<CatalogSearchEntryMatch> = emptyList(),
    val catalogTotalCount: Int = 0,
)

class RocheRepository
internal constructor(
    val sync: SyncManager,
    val catalog: CatalogStore,
    val domainStreams: DomainStreams,
    val inbox: InboxRepository,
    val feeds: FeedRepository,
    val boards: BoardRepository,
    val audioQueue: AudioQueueStore,
    val simulcast: SimulcastRepository,
    val rebroadcast: RebroadcastRepository,
    internal val dispatchers: RocheDispatchers = RocheDispatchers.Default,
    private val albumStreamingResolver: AlbumStreamingResolver? = null,
) {
    private val prewarmedAlbumKeys: MutableSet<String> = Collections.synchronizedSet(HashSet())

    internal val offlineCacheManager: OfflineCacheManager
        get() = feeds.offlineCacheManager

    suspend fun prewarmColdStart() {
        domainStreams.prewarmColdStart()
    }

    suspend fun prewarmDefaultInbox() {
        domainStreams.prewarmDefaultInbox()
    }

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
        val publicWebFetcher: PublicWebFetcher,
        val maxOfflineCacheBytes: Long,
        val clockMs: () -> Long,
        val serverConnectivity: ServerConnectivityState,
        val localPeerIdProvider: suspend () -> String,
        val mutationDebounceMs: Long = DEFAULT_MUTATION_DEBOUNCE_MS,
        val dispatchers: RocheDispatchers = RocheDispatchers.Default,
        val beforeDomainLoad: (suspend () -> Unit)? = null,
        val peekBoardPreviewThumbnail: (String) -> String? = { null },
        val onBoardExtractedThumbnail: (url: String, thumbnailUrl: String?) -> Unit = { _, _ -> },
        val activeAudioEntryIdProvider: () -> String? = { null },
        val sharedDocumentCacheStore: SharedDocumentCacheStore? = null,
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
         * tests. Every store and repository in the graph derives its `writeLock` from [database].
         */
        internal fun create(
            database: RocheDatabase,
            serverApi: RocheServerApi,
            settings: SettingsRepository,
            cacheDir: File? = null,
            networkTierProvider: NetworkTierProvider = NetworkTierProvider { NetworkTier.WIFI },
            backgroundScope: CoroutineScope? = null,
            albumStreamingResolver: AlbumStreamingResolver? = null,
            publicWebFetcher: PublicWebFetcher = PublicWebFetcher(),
            maxOfflineCacheBytes: Long = DEFAULT_MAX_OFFLINE_CACHE_BYTES,
            clockMs: () -> Long = System::currentTimeMillis,
            serverConnectivity: ServerConnectivityState =
                ServerConnectivityState(
                    isVpnActive = networkTierProvider::isVpnTransportActive,
                    clockMs = clockMs,
                ),
            mutationDebounceMs: Long = DEFAULT_MUTATION_DEBOUNCE_MS,
            dispatchers: RocheDispatchers = RocheDispatchers.Default,
            beforeDomainLoad: (suspend () -> Unit)? = null,
            peekBoardPreviewThumbnail: (String) -> String? = { null },
            onBoardExtractedThumbnail: (url: String, thumbnailUrl: String?) -> Unit = { _, _ -> },
            activeAudioEntryIdProvider: () -> String? = { null },
            sharedDocumentCacheStore: SharedDocumentCacheStore? = null,
        ): RocheRepository {
            val inputs =
                GraphInputs(
                    database = database,
                    serverApi = serverApi,
                    settings = settings,
                    cacheDir = cacheDir,
                    networkTierProvider = networkTierProvider,
                    backgroundScope = backgroundScope,
                    albumStreamingResolver = albumStreamingResolver,
                    publicWebFetcher = publicWebFetcher,
                    maxOfflineCacheBytes = maxOfflineCacheBytes,
                    clockMs = clockMs,
                    serverConnectivity = serverConnectivity,
                    localPeerIdProvider = settings::currentLocalPeerId,
                    mutationDebounceMs = mutationDebounceMs,
                    dispatchers = dispatchers,
                    beforeDomainLoad = beforeDomainLoad,
                    peekBoardPreviewThumbnail = peekBoardPreviewThumbnail,
                    onBoardExtractedThumbnail = onBoardExtractedThumbnail,
                    activeAudioEntryIdProvider = activeAudioEntryIdProvider,
                    sharedDocumentCacheStore = sharedDocumentCacheStore,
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
                    maxOfflineCacheBytes = inputs.maxOfflineCacheBytes,
                    writeLock = db.writeLock,
                    isServerReachable = inputs.serverConnectivity::isServerEndpointReachable,
                    onServerTransportFailure = inputs.serverConnectivity::recordTransportFailure,
                    networkTierProvider = inputs.networkTierProvider,
                    activeAudioEntryIdProvider = inputs.activeAudioEntryIdProvider,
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
                    catalogSync = seeder,
                    backgroundScope = inputs.backgroundScope,
                    clockMs = inputs.clockMs,
                    serverConnectivity = inputs.serverConnectivity,
                    mutationDebounceMs = inputs.mutationDebounceMs,
                    dispatchers = inputs.dispatchers,
                )
            val catalog =
                CatalogStore(
                    database = db,
                    seeder = seeder,
                    mutationNotifier = sync,
                    localPeerIdProvider = inputs.localPeerIdProvider,
                    dispatchers = inputs.dispatchers,
                )
            return CoreGraph(offlineCache, boardRegistry, sync, catalog)
        }

        private fun createFeedAndBoardRepositories(
            inputs: GraphInputs,
            core: CoreGraph,
        ): Pair<FeedRepository, BoardRepository> {
            val sharedPdfCacheStore =
                inputs.sharedDocumentCacheStore?.let { docStore ->
                    SharedPdfCacheStore(
                        cacheDir = inputs.cacheDir,
                        writeMutex = docStore.writeMutex,
                        documentStore = docStore,
                    )
                } ?: SharedPdfCacheStore(inputs.cacheDir)
            val feeds =
                FeedRepository(
                    serverApi = inputs.serverApi,
                    publicWebFetcher = inputs.publicWebFetcher,
                    settings = inputs.settings,
                    catalog = core.catalog,
                    offlineCacheManager = core.offlineCache,
                    syncManager = core.sync,
                    mutationNotifier = core.sync,
                    cacheDir = inputs.cacheDir,
                    backgroundScope = inputs.backgroundScope,
                    sharedPdfCacheStore = sharedPdfCacheStore,
                    dispatchers = inputs.dispatchers,
                )
            val boards =
                BoardRepository(
                    publicWebFetcher = inputs.publicWebFetcher,
                    settings = inputs.settings,
                    catalog = core.catalog,
                    boardAdapterRegistry = core.boardRegistry,
                    syncManager = core.sync,
                    feedRepository = feeds,
                    dispatchers = inputs.dispatchers,
                    peekPreviewThumbnail = inputs.peekBoardPreviewThumbnail,
                    onExtractedThumbnail = inputs.onBoardExtractedThumbnail,
                )
            return feeds to boards
        }

        private fun createLinkRepositories(
            inputs: GraphInputs,
            core: CoreGraph,
        ): Pair<SimulcastRepository, RebroadcastRepository> {
            val simulcast =
                SimulcastRepository(
                    database = inputs.database,
                    localPeerIdProvider = inputs.localPeerIdProvider,
                    mutationNotifier = core.sync,
                    serverApi = inputs.serverApi,
                    settings = inputs.settings,
                    syncManager = core.sync,
                    dispatchers = inputs.dispatchers,
                )
            val rebroadcast =
                RebroadcastRepository(
                    database = inputs.database,
                    localPeerIdProvider = inputs.localPeerIdProvider,
                    mutationNotifier = core.sync,
                    serverApi = inputs.serverApi,
                    settings = inputs.settings,
                    syncManager = core.sync,
                    dispatchers = inputs.dispatchers,
                )
            return simulcast to rebroadcast
        }

        private fun assembleRepositories(inputs: GraphInputs, core: CoreGraph): RocheRepository {
            val domainStreams =
                DomainStreams(
                    catalog = core.catalog,
                    syncManager = core.sync,
                    beforeDomainLoad = inputs.beforeDomainLoad,
                    dispatchers = inputs.dispatchers,
                )
            val inbox =
                InboxRepository(
                    catalog = core.catalog,
                    offlineCacheManager = core.offlineCache,
                    localPeerIdProvider = inputs.localPeerIdProvider,
                    mutationNotifier = core.sync,
                    cacheDir = inputs.cacheDir,
                    backgroundScope = inputs.backgroundScope,
                    dispatchers = inputs.dispatchers,
                )
            val (feeds, boards) = createFeedAndBoardRepositories(inputs, core)
            val audioQueue =
                AudioQueueStore(
                    catalog = core.catalog,
                    localPeerIdProvider = inputs.localPeerIdProvider,
                    mutationNotifier = core.sync,
                    dispatchers = inputs.dispatchers,
                )
            val (simulcast, rebroadcast) = createLinkRepositories(inputs, core)
            return RocheRepository(
                sync = core.sync,
                catalog = core.catalog,
                domainStreams = domainStreams,
                inbox = inbox,
                feeds = feeds,
                boards = boards,
                audioQueue = audioQueue,
                simulcast = simulcast,
                rebroadcast = rebroadcast,
                dispatchers = inputs.dispatchers,
                albumStreamingResolver = inputs.albumStreamingResolver,
            )
        }
    }
}
