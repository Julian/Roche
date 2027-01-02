package com.grayvines.roche

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.DocumentImportCoordinator
import com.grayvines.roche.data.DocumentImportOutcome
import com.grayvines.roche.data.RocheRepository
import com.grayvines.roche.data.boards.BoardPreviewRepository
import com.grayvines.roche.data.dearrow.DeArrowRepository
import com.grayvines.roche.data.enrichment.AlbumStreamingResolver
import com.grayvines.roche.data.feeds.SharedDocumentCacheStore
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PinnedPublicHttpTransport
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.remote.ServerOkHttpTransport
import com.grayvines.roche.data.remote.VpnTransportCheck
import com.grayvines.roche.data.remote.createPublicOkHttpClient
import com.grayvines.roche.data.remote.shutdownOkHttpClient
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.sync.AndroidNetworkTierProvider
import com.grayvines.roche.data.sync.NetworkTierProvider
import com.grayvines.roche.data.sync.PeerSyncScheduler
import com.grayvines.roche.data.sync.ServerConnectivityState
import com.grayvines.roche.media.EpubDocumentStore
import com.grayvines.roche.media.MediaStorageLayout
import com.grayvines.roche.media.PdfDocumentStore
import com.grayvines.roche.media.RocheImageEngine
import com.grayvines.roche.media.cleanupLegacyThumbnailCacheDir
import com.grayvines.roche.media.createRocheImageEngine
import com.grayvines.roche.playback.FilePlaybackSessionStore
import com.grayvines.roche.playback.Media3AudioBackend
import com.grayvines.roche.playback.PLAYBACK_SESSION_FILE_NAME
import com.grayvines.roche.playback.PlaybackResumptionCollaborator
import com.grayvines.roche.playback.PlaybackSessionPersistence
import com.grayvines.roche.playback.PodcastPlaybackOrchestrator
import com.grayvines.roche.playback.PodcastPlayerController
import com.grayvines.roche.playback.RESUMPTION_ARTWORK_TIMEOUT_MS
import com.grayvines.roche.playback.RepositoryPlaybackResumptionCollaborator
import com.grayvines.roche.playback.cast.CastSessionManager
import com.grayvines.roche.playback.compressArtworkBytes
import com.grayvines.roche.playback.createAudioDataSourceFactory
import com.grayvines.roche.playback.createManagedPlayerController
import com.grayvines.roche.playback.smarttube.DefaultSmartTubeVideoMetadataResolver
import com.grayvines.roche.playback.smarttube.ResolvedSmartTubeVideoMeta
import com.grayvines.roche.playback.smarttube.SmartTubeController
import com.grayvines.roche.playback.smarttube.SmartTubeDevicesStore
import com.grayvines.roche.playback.smarttube.SmartTubeLoungeClient
import com.grayvines.roche.reader.ArticleBlockCache
import java.io.File
import java.security.SecureRandom
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient

data class PendingReaderOpenRequest(
    val nonce: String,
    val entryId: String,
    val statusMessage: String? = null,
)

class AppGraph(context: Context) : AutoCloseable {
    internal val appContext = context.applicationContext
    private val pendingReaderOpensLock = Any()
    private val pendingReaderOpens = LinkedHashMap<String, PendingReaderOpenRequest>()
    private val pendingReaderNonceRng = SecureRandom()
    private val documentImportOutcomesChannel =
        Channel<DocumentImportOutcome>(capacity = Channel.BUFFERED)

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val documentImportOutcomes: Flow<DocumentImportOutcome> =
        documentImportOutcomesChannel.receiveAsFlow()

    private val databaseDelegate = lazy { RocheDatabase.create(appContext) }

    val database: RocheDatabase by databaseDelegate

    val settings: SettingsRepository by lazy { SettingsRepository.create(appContext) }

    private val networkTierProviderDelegate = lazy { AndroidNetworkTierProvider(appContext) }

    val networkTierProvider: NetworkTierProvider by networkTierProviderDelegate

    internal val vpnCheck: VpnTransportCheck by lazy {
        VpnTransportCheck(networkTierProvider::isVpnTransportActive)
    }

    private val publicHttpClientDelegate = lazy { createPublicOkHttpClient() }

    internal val publicHttpClient: OkHttpClient by publicHttpClientDelegate

    private val httpTransportDelegate = lazy {
        ServerOkHttpTransport(vpnCheck = vpnCheck, publicClient = publicHttpClient)
    }

    internal val httpTransport: ServerOkHttpTransport by httpTransportDelegate

    val serverApi: RocheServerApi by lazy {
        RocheServerApi(
            vpnCheck = vpnCheck,
            transport = httpTransport,
        )
    }

    val publicWebFetcher: PublicWebFetcher by lazy {
        PublicWebFetcher(transport = PinnedPublicHttpTransport(client = publicHttpClient))
    }

    val offlineCacheDir: File by lazy { File(appContext.filesDir, "offline_media") }

    val mediaStorageLayout: MediaStorageLayout by lazy { MediaStorageLayout(offlineCacheDir) }

    val pdfDocumentStore: PdfDocumentStore by lazy { PdfDocumentStore(cacheRoot = offlineCacheDir) }

    val epubDocumentStore: EpubDocumentStore by lazy {
        EpubDocumentStore(cacheRoot = offlineCacheDir)
    }

    val sharedDocumentCacheStore: SharedDocumentCacheStore by lazy {
        SharedDocumentCacheStore(cacheDir = offlineCacheDir)
    }

    val articleBlockCache: ArticleBlockCache by lazy { ArticleBlockCache() }

    val deArrowRepository: DeArrowRepository by lazy {
        DeArrowRepository(
            publicWebFetcher = publicWebFetcher,
            settingsRepository = settings,
            scope = appScope,
            cacheDir = appContext.cacheDir,
        )
    }

    val boardPreviewRepository: BoardPreviewRepository by lazy {
        BoardPreviewRepository(
            publicWebFetcher = publicWebFetcher,
            scope = appScope,
            cacheDir = appContext.cacheDir,
            isOffline = { networkTierProvider.currentNetworkTier() == NetworkTier.OFFLINE },
        )
    }

    internal val serverConnectivity: ServerConnectivityState by lazy {
        ServerConnectivityState(isVpnActive = networkTierProvider::isVpnTransportActive)
    }

    val repository: RocheRepository by lazy {
        RocheRepository.create(
            database = database,
            serverApi = serverApi,
            settings = settings,
            cacheDir = offlineCacheDir,
            networkTierProvider = networkTierProvider,
            backgroundScope = appScope,
            albumStreamingResolver = AlbumStreamingResolver(transport = publicWebFetcher.transport),
            publicWebFetcher = publicWebFetcher,
            serverConnectivity = serverConnectivity,
            peekBoardPreviewThumbnail = boardPreviewRepository::peekThumbnail,
            onBoardExtractedThumbnail = boardPreviewRepository::seedFound,
            activeAudioEntryIdProvider = {
                if (playerControllerDelegate.isInitialized()) {
                    playerController.state.value.currentEntryId
                } else {
                    null
                }
            },
            sharedDocumentCacheStore = sharedDocumentCacheStore,
        )
    }

    val documentImportCoordinator: DocumentImportCoordinator by lazy {
        DocumentImportCoordinator(
            database = database,
            repository = repository,
            serverApi = serverApi,
            settings = settings,
            sharedDocumentCacheStore = sharedDocumentCacheStore,
            mediaStorageLayout = mediaStorageLayout,
            offlineCacheManager = repository.offlineCacheManager,
            scheduleImmediateSync = { PeerSyncScheduler.scheduleImmediateSync(appContext) },
        )
    }

    private val imageEngineDelegate = lazy {
        createRocheImageEngine(
            appContext = appContext,
            publicHttpClientProvider = { publicHttpClient },
            serverApi = serverApi,
            settings = settings,
            mediaStorageLayout = mediaStorageLayout,
            isServerReachable = serverConnectivity::isServerEndpointReachable,
            epubDocumentStore = epubDocumentStore,
        )
    }

    val imageEngine: RocheImageEngine by imageEngineDelegate

    val allowedLocalAudioDirs: List<File> by lazy { mediaStorageLayout.allowedAudioDirs() }

    private val audioPlayerBackendDelegate = lazy {
        Media3AudioBackend(
            context = appContext,
            allowedLocalDirs = allowedLocalAudioDirs,
            parentScope = appScope,
            artworkBitmapLoader = { entryId, artworkUrl ->
                imageEngine.loadArtworkBitmap(artworkUrl, offlineItemId = entryId)
            },
        )
    }

    val audioPlayerBackend: Media3AudioBackend by audioPlayerBackendDelegate

    val playbackSessionFile: File by lazy { File(appContext.filesDir, PLAYBACK_SESSION_FILE_NAME) }

    val playbackSessionStore: PlaybackSessionPersistence by lazy {
        FilePlaybackSessionStore(
            file = playbackSessionFile,
            scope = appScope,
        )
    }

    val playbackOrchestrator: PodcastPlaybackOrchestrator by lazy {
        PodcastPlaybackOrchestrator(
            repository = repository,
            settingsRepository = settings,
            sessionPersistence = playbackSessionStore,
        )
    }

    val playbackResumptionCollaborator: PlaybackResumptionCollaborator by lazy {
        RepositoryPlaybackResumptionCollaborator(
            repository = repository,
            settingsRepository = settings,
            sessionPersistence = playbackSessionStore,
            backgroundScope = appScope,
        )
    }

    private val playerControllerDelegate = lazy {
        createManagedPlayerController(
            scope = appScope,
            repository = repository,
            settingsRepository = settings,
            sessionPersistence = playbackSessionStore,
            orchestrator = playbackOrchestrator,
            playerBackend = audioPlayerBackend,
            observerScope = appScope,
        )
    }

    val playerController: PodcastPlayerController by playerControllerDelegate

    private val castSessionManagerDelegate = lazy { CastSessionManager(appContext) }

    val castSessionManager: CastSessionManager by castSessionManagerDelegate

    private val smartTubeDevicesStore: SmartTubeDevicesStore by lazy {
        SmartTubeDevicesStore.create(appContext)
    }

    val smartTubeController: SmartTubeController by lazy {
        val loungeTransport = PinnedPublicHttpTransport(client = publicHttpClient, maxRedirects = 0)
        SmartTubeController(
            scope = appScope,
            store = smartTubeDevicesStore,
            client = SmartTubeLoungeClient(transport = loungeTransport),
            onSaveVideoProgress = { entryId, progress ->
                repository.inbox.updateReadProgress(
                    itemId = entryId,
                    progress = progress,
                    fromAudioPlayback = false,
                )
            },
            metadataResolver =
                DefaultSmartTubeVideoMetadataResolver(
                    transport = loungeTransport,
                    localLookup = { videoId ->
                        val watchUrl = "https://www.youtube.com/watch?v=$videoId"
                        repository.feeds.lookupUrlInLibrary(watchUrl)?.let { matched ->
                            ResolvedSmartTubeVideoMeta(
                                entryId = matched.entryId,
                                title = matched.title,
                                channel = matched.feedTitle.orEmpty(),
                            )
                        }
                    },
                    isOffline = { networkTierProvider.currentNetworkTier() == NetworkTier.OFFLINE },
                ),
        )
    }

    @OptIn(UnstableApi::class)
    fun createAudioDataSourceFactory(): DataSource.Factory =
        createAudioDataSourceFactory(appContext, baseClient = publicHttpClient)

    fun hasActivePlaybackEpisodeInMemory(): Boolean =
        playerControllerDelegate.isInitialized() && playerController.state.value.hasActiveEpisode

    suspend fun loadPlaybackArtworkBytes(
        entryId: String?,
        artworkUrl: String?,
        timeoutMs: Long = RESUMPTION_ARTWORK_TIMEOUT_MS,
    ): ByteArray? {
        val cleanUrl = artworkUrl?.trim()?.takeIf { it.isNotBlank() } ?: return null
        if (audioPlayerBackendDelegate.isInitialized()) {
            audioPlayerBackend.peekCachedArtworkBytes(cleanUrl)?.let {
                return it
            }
        }
        return withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.Default) {
                runSuspendCatching {
                    imageEngine
                        .loadArtworkBitmap(cleanUrl, offlineItemId = entryId)
                        ?.let(::compressArtworkBytes)
                }
                    .getOrNull()
                    ?.takeIf { it.isNotEmpty() }
            }
        }
    }

    fun enqueuePendingReaderOpen(entryId: String, statusMessage: String? = null): String {
        val cleanEntryId = entryId.trim()
        require(cleanEntryId.isNotEmpty()) { "Pending reader entryId cannot be blank" }
        val nonceBytes = ByteArray(PENDING_READER_NONCE_BYTES)
        pendingReaderNonceRng.nextBytes(nonceBytes)
        val nonce = nonceBytes.toHexString()
        val request =
            PendingReaderOpenRequest(
                nonce = nonce,
                entryId = cleanEntryId,
                statusMessage = statusMessage?.trim()?.takeIf { it.isNotEmpty() },
            )
        synchronized(pendingReaderOpensLock) {
            while (pendingReaderOpens.size >= MAX_PENDING_READER_OPENS) {
                val oldestKey = pendingReaderOpens.keys.firstOrNull() ?: break
                pendingReaderOpens.remove(oldestKey)
            }
            pendingReaderOpens[nonce] = request
        }
        return nonce
    }

    fun consumePendingReaderOpen(nonce: String?): PendingReaderOpenRequest? {
        val key = nonce?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return synchronized(pendingReaderOpensLock) { pendingReaderOpens.remove(key) }
    }

    fun launchDocumentImport(uri: Uri): Job =
        appScope.launch(Dispatchers.IO) {
            val outcome =
                runSafeDocumentImportFromUri(
                    appContext = appContext,
                    uri = uri,
                    coordinator = documentImportCoordinator,
                )
            documentImportOutcomesChannel.send(outcome)
        }

    fun persistPlaybackSessionIfInitialized() {
        if (playerControllerDelegate.isInitialized()) {
            playerController.persistSessionSnapshotWithLivePosition()
        }
    }

    fun prewarm() {
        appScope.launch(Dispatchers.IO) {
            networkTierProvider.isVpnTransportActive()
            settings.prewarm()
            cleanupLegacyThumbnailCacheDir(offlineCacheDir)
            sharedDocumentCacheStore.sweepStaleStagingFiles()
            PeerSyncScheduler.schedulePeriodicSync(appContext)
        }
        appScope.launch {
            repository.prewarmColdStart()
            appScope.launch(Dispatchers.Default) {
                repository.prewarmDefaultInbox()
                repository.catalog.prewarmEpInBackgroundIfNeeded()
            }
        }
    }

    override fun close() {
        runCatchingIgnoring { documentImportOutcomesChannel.close() }
        if (castSessionManagerDelegate.isInitialized()) {
            runCatchingIgnoring { castSessionManagerDelegate.value.close() }
        }
        if (audioPlayerBackendDelegate.isInitialized()) {
            runCatchingIgnoring { audioPlayerBackend.shutdownBackend() }
        }
        if (imageEngineDelegate.isInitialized()) {
            imageEngineDelegate.value.shutdown()
        }
        appScope.cancel()
        if (httpTransportDelegate.isInitialized()) {
            runCatchingIgnoring { httpTransport.close() }
        }
        if (publicHttpClientDelegate.isInitialized()) {
            shutdownOkHttpClient(publicHttpClient)
        }
        if (networkTierProviderDelegate.isInitialized()) {
            runCatchingIgnoring { networkTierProviderDelegate.value.close() }
        }
        if (databaseDelegate.isInitialized()) {
            runCatchingIgnoring { database.close() }
        }
    }
}

private const val MAX_PENDING_READER_OPENS = 16
private const val PENDING_READER_NONCE_BYTES = 16
