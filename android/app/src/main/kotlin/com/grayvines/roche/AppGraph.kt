package com.grayvines.roche

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.data.AudioQueueStore
import com.grayvines.roche.data.BoardRepository
import com.grayvines.roche.data.FeedRepository
import com.grayvines.roche.data.InboxRepository
import com.grayvines.roche.data.RocheRepository
import com.grayvines.roche.data.SyncManager
import com.grayvines.roche.data.WorkspaceSnapshotStream
import com.grayvines.roche.data.boards.BoardAdapterRegistry
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.enrichment.AlbumStreamingResolver
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.remote.HttpEngineTransport
import com.grayvines.roche.data.remote.PinnedPublicHttpTransport
import com.grayvines.roche.data.remote.PublicUrlValidator
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.remote.VpnTransportCheck
import com.grayvines.roche.data.remote.createPublicOkHttpClient
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.sync.AndroidNetworkTierProvider
import com.grayvines.roche.data.sync.NetworkTierProvider
import com.grayvines.roche.data.sync.PeerSyncScheduler
import com.grayvines.roche.media.MediaStorageLayout
import com.grayvines.roche.media.OfflineCacheManager
import com.grayvines.roche.media.PdfDocumentStore
import com.grayvines.roche.media.ThumbnailDiskCache
import com.grayvines.roche.media.ThumbnailLoader
import com.grayvines.roche.playback.Media3AudioBackend
import com.grayvines.roche.playback.PodcastPlaybackOrchestrator
import com.grayvines.roche.playback.PodcastPlayerController
import com.grayvines.roche.playback.cast.CastSessionManager
import com.grayvines.roche.playback.createAudioDataSourceFactory
import com.grayvines.roche.playback.createManagedPlayerController
import com.grayvines.roche.playback.smarttube.SmartTubeController
import com.grayvines.roche.playback.smarttube.SmartTubeDevicesStore
import com.grayvines.roche.playback.smarttube.SmartTubeLoungeClient
import com.grayvines.roche.reader.ArticleBlockCache
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

class AppGraph(context: Context) : AutoCloseable {
    internal val appContext = context.applicationContext

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val databaseDelegate = lazy { RocheDatabase.create(appContext) }

    val database: RocheDatabase by databaseDelegate

    val settings: SettingsRepository by lazy { SettingsRepository.create(appContext) }

    private val networkTierProviderDelegate = lazy { AndroidNetworkTierProvider(appContext) }

    val networkTierProvider: NetworkTierProvider by networkTierProviderDelegate

    internal val vpnCheck: VpnTransportCheck by lazy {
        VpnTransportCheck(networkTierProvider::isVpnTransportActive)
    }

    private val httpTransportDelegate = lazy { HttpEngineTransport(appContext, vpnCheck) }

    internal val httpTransport: HttpEngineTransport by httpTransportDelegate

    val serverApi: RocheServerApi by lazy {
        RocheServerApi(
            vpnCheck = vpnCheck,
            transport = httpTransport,
        )
    }

    private val publicHttpClientDelegate = lazy { createPublicOkHttpClient() }

    internal val publicHttpClient: OkHttpClient by publicHttpClientDelegate

    val publicWebFetcher: PublicWebFetcher by lazy {
        PublicWebFetcher(transport = PinnedPublicHttpTransport(client = publicHttpClient))
    }

    val offlineCacheDir: File by lazy { File(appContext.filesDir, "offline_media") }

    val mediaStorageLayout: MediaStorageLayout by lazy { MediaStorageLayout(offlineCacheDir) }

    val pdfDocumentStore: PdfDocumentStore by lazy { PdfDocumentStore(cacheRoot = offlineCacheDir) }

    val articleBlockCache: ArticleBlockCache by lazy { ArticleBlockCache() }

    val thumbnailDiskCache: ThumbnailDiskCache by lazy {
        ThumbnailDiskCache(cacheDir = offlineCacheDir)
    }

    internal val offlineCacheManager: OfflineCacheManager by lazy {
        OfflineCacheManager(
            dao = database.dao(),
            serverApi = serverApi,
            publicWebFetcher = publicWebFetcher,
            settings = settings,
            cacheDir = offlineCacheDir,
            thumbnailDiskCache = thumbnailDiskCache,
            writeLock = database.writeLock,
            isServerReachable = ::isServerEndpointReachable,
            onServerTransportFailure = {
                if (syncManagerDelegate.isInitialized()) {
                    syncManager.recordServerTransportFailure()
                }
            },
        )
    }

    internal val boardAdapterRegistry: BoardAdapterRegistry by lazy {
        BoardAdapterRegistry.default(publicWebFetcher)
    }

    private val syncManagerDelegate = lazy {
        SyncManager(
            database = database,
            serverApi = serverApi,
            settings = settings,
            networkTierProvider = networkTierProvider,
            publicWebFetcher = publicWebFetcher,
            boardAdapterRegistry = boardAdapterRegistry,
            offlineCacheManager = offlineCacheManager,
            catalogProvider = { catalogStore },
            backgroundScope = appScope,
        )
    }

    val syncManager: SyncManager by syncManagerDelegate

    val catalogStore: CatalogStore by lazy {
        CatalogStore(
            dao = database.dao(),
            writeLock = database.writeLock,
            mutationNotifier = syncManager,
            localPeerIdProvider = syncManager::currentLocalPeerId,
        )
    }

    val workspaceSnapshotStream: WorkspaceSnapshotStream by lazy {
        WorkspaceSnapshotStream(
            database = database,
            catalog = catalogStore,
            syncManager = syncManager,
        )
    }

    val inboxRepository: InboxRepository by lazy {
        InboxRepository(
            database = database,
            catalog = catalogStore,
            offlineCacheManager = offlineCacheManager,
            localPeerIdProvider = syncManager::currentLocalPeerId,
            mutationNotifier = syncManager,
            latestSnapshotProvider = { workspaceSnapshotStream.latestSnapshot },
            cacheDir = offlineCacheDir,
        )
    }

    val feedRepository: FeedRepository by lazy {
        FeedRepository(
            database = database,
            serverApi = serverApi,
            publicWebFetcher = publicWebFetcher,
            settings = settings,
            catalog = catalogStore,
            offlineCacheManager = offlineCacheManager,
            syncManager = syncManager,
            cacheDir = offlineCacheDir,
            backgroundScope = appScope,
        )
    }

    val boardRepository: BoardRepository by lazy {
        BoardRepository(
            database = database,
            publicWebFetcher = publicWebFetcher,
            settings = settings,
            catalog = catalogStore,
            boardAdapterRegistry = boardAdapterRegistry,
            syncManager = syncManager,
            feedRepository = feedRepository,
        )
    }

    val audioQueueStore: AudioQueueStore by lazy {
        AudioQueueStore(
            database = database,
            catalog = catalogStore,
            localPeerIdProvider = syncManager::currentLocalPeerId,
            mutationNotifier = syncManager,
        )
    }

    val repository: RocheRepository by lazy {
        RocheRepository(
            sync = syncManager,
            catalog = catalogStore,
            snapshotStream = workspaceSnapshotStream,
            inbox = inboxRepository,
            feeds = feedRepository,
            boards = boardRepository,
            audioQueue = audioQueueStore,
            albumStreamingResolver = AlbumStreamingResolver(transport = publicWebFetcher.transport),
        )
    }

    val thumbnailLoader: ThumbnailLoader by lazy {
        ThumbnailLoader(
            serverApi = serverApi,
            publicWebFetcher = publicWebFetcher,
            settings = settings,
            cacheDir = offlineCacheDir,
            diskCache = thumbnailDiskCache,
            isServerReachable = ::isServerEndpointReachable,
        )
    }

    val allowedLocalAudioDirs: List<File> by lazy { mediaStorageLayout.allowedAudioDirs() }

    private val audioPlayerBackendDelegate = lazy {
        Media3AudioBackend(
            context = appContext,
            allowedLocalDirs = allowedLocalAudioDirs,
            parentScope = appScope,
            artworkBitmapLoader = thumbnailLoader::loadBitmap,
        )
    }

    val audioPlayerBackend: Media3AudioBackend by audioPlayerBackendDelegate

    val playbackOrchestrator: PodcastPlaybackOrchestrator by lazy {
        PodcastPlaybackOrchestrator(
            repository = repository,
            settingsRepository = settings,
        )
    }

    val playerController: PodcastPlayerController by lazy {
        createManagedPlayerController(
            scope = appScope,
            repository = repository,
            settingsRepository = settings,
            orchestrator = playbackOrchestrator,
            playerBackend = audioPlayerBackend,
            observerScope = appScope,
        )
    }

    private val castSessionManagerDelegate = lazy { CastSessionManager(appContext) }

    val castSessionManager: CastSessionManager by castSessionManagerDelegate

    private val smartTubeDevicesStore: SmartTubeDevicesStore by lazy {
        SmartTubeDevicesStore.create(appContext)
    }

    val smartTubeController: SmartTubeController by lazy {
        SmartTubeController(
            scope = appScope,
            store = smartTubeDevicesStore,
            client =
                SmartTubeLoungeClient(
                    transport =
                        PinnedPublicHttpTransport(
                            client = publicHttpClient,
                            maxRedirects = 0,
                        )
                ),
            onSaveVideoProgress = { entryId, progress ->
                repository.updateReadProgress(
                    itemId = entryId,
                    progress = progress,
                    fromAudioPlayback = false,
                )
            },
        )
    }

    @OptIn(UnstableApi::class)
    fun createAudioDataSourceFactory(): DataSource.Factory =
        createAudioDataSourceFactory(appContext, baseClient = publicHttpClient)

    private fun isServerEndpointReachable(serverUrl: String): Boolean =
        PublicUrlValidator.isServerEndpointAllowed(
            rawServerUrl = serverUrl,
            isVpnActive = networkTierProvider::isVpnTransportActive,
        ) && !(syncManagerDelegate.isInitialized() && syncManager.isServerInBackoff())

    fun prewarm() {
        networkTierProvider.isVpnTransportActive()
        appScope.launch {
            settings.prewarm()
            PeerSyncScheduler.schedulePeriodicSync(appContext)
        }
        appScope.launch { repository.prewarm() }
    }

    override fun close() {
        if (castSessionManagerDelegate.isInitialized()) {
            runCatchingIgnoring { castSessionManagerDelegate.value.close() }
        }
        if (audioPlayerBackendDelegate.isInitialized()) {
            runCatchingIgnoring { audioPlayerBackend.shutdownBackend() }
        }
        appScope.cancel()
        if (httpTransportDelegate.isInitialized()) {
            runCatchingIgnoring { httpTransport.close() }
        }
        if (publicHttpClientDelegate.isInitialized()) {
            runCatchingIgnoring {
                publicHttpClient.dispatcher.cancelAll()
                publicHttpClient.dispatcher.executorService.shutdown()
                publicHttpClient.connectionPool.evictAll()
            }
        }
        if (networkTierProviderDelegate.isInitialized()) {
            runCatchingIgnoring { networkTierProviderDelegate.value.close() }
        }
        if (databaseDelegate.isInitialized()) {
            runCatchingIgnoring { database.close() }
        }
    }
}
