package com.grayvines.roche.media

import android.content.Context
import android.graphics.Bitmap
import coil3.ImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.disk.DiskCache
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.intercept.Interceptor
import coil3.key.Keyer
import coil3.memory.MemoryCache
import coil3.network.DeDupeConcurrentRequestStrategy
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.request.Options
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.request.maxBitmapSize
import coil3.serviceLoaderEnabled
import coil3.size.Precision
import coil3.size.Scale
import coil3.size.Size
import coil3.toBitmap
import coil3.toUri
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.remote.looksLikeMarkupPayload
import com.grayvines.roche.data.settings.SettingsRepository
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okio.Buffer
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import okio.buffer
import okio.source
import uniffi.roche_core.EpubResource

internal const val MAX_EPUB_INLINE_IMAGE_BYTES = 16 * 1024 * 1024

internal class RocheImageKeyer : Keyer<RocheImageModel> {
    override fun key(data: RocheImageModel, options: Options): String = data.diskCacheKey
}

/**
 * Core image sourcing & cache-hygiene pipeline shared by Coil 3's [RocheImageFetcher] and
 * [RocheImageOutcomeInterceptor]. Kept free of Android `Context` dependencies so offline
 * precedence, Tailnet server auth routing, EPUB inline ZIP reads, request coalescing, disk cache
 * eviction, and failure cooldowns are all directly unit-testable on the host JVM.
 */
internal class RocheImageSourcePipeline(
    private val mediaStorageLayout: MediaStorageLayout,
    private val serverApi: RocheServerApi,
    private val settings: SettingsRepository,
    private val isServerReachable: (String) -> Boolean = { true },
    internal val failureTracker: ImageFailureTracker = ImageFailureTracker(),
    private val epubDocumentStore: EpubDocumentStore =
        EpubDocumentStore(mediaStorageLayout.rootDir),
) {
    private val serverKeyLocks = KeyedMutexMap()

    internal fun findOfflineFile(model: RocheImageModel): File? {
        val itemId = model.offlineItemId ?: return null
        return when (model) {
            is RocheImageModel.PublicImage ->
                mediaStorageLayout.itemImageFile(itemId, diskCacheKey(model.url))?.takeIf {
                    isValidLocalImageFile(it)
                }
            is RocheImageModel.ServerMediaImage ->
                mediaStorageLayout.itemMediaFile(itemId, model.mediaId)?.takeIf {
                    isValidLocalImageFile(it)
                }
            is RocheImageModel.EpubAssetImage -> null
            is RocheImageModel.LocalOfflineCover -> resolveLocalOfflineCoverFile(model)
        }
    }

    internal fun openDiskCacheSnapshot(
        diskCache: DiskCache?,
        diskKey: String,
    ): SourceFetchResult? {
        val cache = diskCache ?: return null
        val snapshot = runCatching { cache.openSnapshot(diskKey) }.getOrNull() ?: return null
        return SourceFetchResult(
            source =
                ImageSource(
                    file = snapshot.data,
                    fileSystem = cache.fileSystem,
                    diskCacheKey = diskKey,
                    closeable = snapshot,
                ),
            mimeType = null,
            dataSource = DataSource.DISK,
        )
    }

    internal suspend fun fetchPublicImage(
        model: RocheImageModel.PublicImage,
        diskCache: DiskCache?,
        fetchRemote: suspend (diskKey: String) -> FetchResult?,
    ): FetchResult? {
        val cached =
            withContext(Dispatchers.IO) {
                findOfflineFile(model)?.let(::offlineFileResult)
                    ?: openDiskCacheSnapshot(diskCache, model.diskCacheKey)
            }
        return when {
            cached != null -> cached
            failureTracker.isRecentlyFailed(model.url) -> throw ImageCooldownException(model.url)
            else -> fetchRemote(model.diskCacheKey)
        }
    }

    internal suspend fun fetchServerMedia(
        model: RocheImageModel.ServerMediaImage,
        diskCache: DiskCache?,
    ): SourceFetchResult {
        val offlineFile = withContext(Dispatchers.IO) { findOfflineFile(model) }
        if (offlineFile != null) {
            return offlineFileResult(offlineFile)
        }
        return serverKeyLocks.withKeyLock(model.mediaId) {
            val diskHit =
                withContext(Dispatchers.IO) { openDiskCacheSnapshot(diskCache, model.diskCacheKey) }
            if (diskHit != null) {
                diskHit
            } else if (failureTracker.isRecentlyFailed(model.mediaId)) {
                throw ImageCooldownException(model.mediaId)
            } else {
                fetchServerMediaRemote(model, diskCache)
            }
        }
    }

    internal suspend fun fetchEpubAsset(model: RocheImageModel.EpubAssetImage): SourceFetchResult =
        withContext(Dispatchers.IO) {
            val cleanPath = model.epubFilePath.trim()
            val canonicalFile =
                if (cleanPath.isEmpty()) {
                    null
                } else {
                    resolveContainedFileInItemsDir(mediaStorageLayout.itemsDir, File(cleanPath))
                }
            if (canonicalFile == null) {
                throw IOException("Blocked EPUB asset outside offline items directory")
            }
            val resource =
                readValidatedEpubImageResource(
                    canonicalPath = canonicalFile.path,
                    archivePath = model.archivePath,
                )
            SourceFetchResult(
                source =
                    ImageSource(
                        source = ByteArrayInputStream(resource.bytes).source().buffer(),
                        fileSystem = FileSystem.SYSTEM,
                        metadata = null,
                    ),
                mimeType = resource.mediaType.takeIf { it.isNotBlank() },
                dataSource = DataSource.DISK,
            )
        }

    internal suspend fun fetchLocalOfflineCover(
        model: RocheImageModel.LocalOfflineCover
    ): SourceFetchResult =
        withContext(Dispatchers.IO) {
            val file =
                resolveLocalOfflineCoverFile(model)
                    ?: throw IOException(
                        "Local offline cover unavailable: ${model.offlineItemId}/${model.fileKey}"
                    )
            offlineFileResult(file)
        }

    private fun resolveLocalOfflineCoverFile(model: RocheImageModel.LocalOfflineCover): File? =
        mediaStorageLayout
            .itemImageFile(model.offlineItemId, model.fileKey)
            ?.let { candidate ->
                resolveContainedFileInItemsDir(mediaStorageLayout.itemsDir, candidate)
            }
            ?.takeIf { file ->
                isValidLocalImageFile(file, maxBytes = MAX_EPUB_INLINE_IMAGE_BYTES.toLong())
            }

    private fun readValidatedEpubImageResource(
        canonicalPath: String,
        archivePath: String,
    ): EpubResource {
        val resource =
            epubDocumentStore.readImageResource(canonicalPath, archivePath)
                ?: throw IOException("EPUB asset not found: $archivePath")
        val bytes = resource.bytes
        val isInvalidPayload =
            bytes.isEmpty() ||
                bytes.size > MAX_EPUB_INLINE_IMAGE_BYTES ||
                looksLikeMarkupPayload(bytes)
        if (isInvalidPayload) {
            throw IOException("Rejected invalid EPUB inline image: $archivePath")
        }
        return resource
    }

    internal suspend fun recordOutcome(
        model: RocheImageModel,
        succeeded: Boolean,
        throwable: Throwable?,
        diskCacheProvider: () -> DiskCache?,
    ) {
        if (model is RocheImageModel.EpubAssetImage || model is RocheImageModel.LocalOfflineCover) {
            return
        }
        if (succeeded) {
            failureTracker.clear(model.cooldownKey)
            return
        }
        val shouldRecordFailure =
            throwable !is CancellationException &&
                throwable !is ImageCooldownException &&
                throwable !is ServerMediaUnavailableException
        if (shouldRecordFailure) {
            withContext(Dispatchers.IO) {
                runCatchingIgnoring { diskCacheProvider()?.remove(model.diskCacheKey) }
            }
            failureTracker.recordFailure(model.cooldownKey)
        }
    }

    private suspend fun fetchServerMediaRemote(
        model: RocheImageModel.ServerMediaImage,
        diskCache: DiskCache?,
    ): SourceFetchResult {
        val currentSettings = settings.settings.first()
        val serverUrl = currentSettings.serverUrl
        val token = currentSettings.bearerToken
        if (serverUrl.isBlank() || token.isBlank() || !isServerReachable(serverUrl)) {
            throw ServerMediaUnavailableException(model.mediaId)
        }
        return if (diskCache != null) {
            streamServerMediaToDiskCache(serverUrl, token, model, diskCache)
        } else {
            fetchServerMediaInMemory(serverUrl, token, model.mediaId)
        }
    }

    private suspend fun streamServerMediaToDiskCache(
        serverUrl: String,
        token: String,
        model: RocheImageModel.ServerMediaImage,
        diskCache: DiskCache,
    ): SourceFetchResult {
        val editor =
            withContext(Dispatchers.IO) { diskCache.openEditor(model.diskCacheKey) }
                ?: return fetchServerMediaInMemory(serverUrl, token, model.mediaId)
        var committed = false
        var openedSnapshot: DiskCache.Snapshot? = null
        var returned = false
        return try {
            val targetFile = editor.data.toFile()
            val streamed =
                serverApi.streamMediaToFile(
                    serverUrl = serverUrl,
                    token = token,
                    mediaId = model.mediaId,
                    targetFile = targetFile,
                    maxBytes = MAX_IMAGE_BYTES,
                )
            val valid =
                streamed && withContext(Dispatchers.IO) { isValidLocalImageFile(targetFile) }
            if (!valid) {
                throw IOException("Failed to fetch valid server media: ${model.mediaId}")
            }
            val snapshot =
                withContext(Dispatchers.IO) {
                    editor.commitAndOpenSnapshot()?.also {
                        committed = true
                        openedSnapshot = it
                    }
                } ?: throw IOException("Failed to commit server media cache: ${model.mediaId}")
            snapshotToFetchResult(snapshot, diskCache, model.diskCacheKey, DataSource.NETWORK)
                .also { returned = true }
        } finally {
            cleanupServerMediaEditor(editor, committed, returned, openedSnapshot)
        }
    }

    private suspend fun cleanupServerMediaEditor(
        editor: DiskCache.Editor,
        committed: Boolean,
        returned: Boolean,
        openedSnapshot: DiskCache.Snapshot?,
    ) {
        if (!committed) {
            withContext(NonCancellable + Dispatchers.IO) { runCatchingIgnoring { editor.abort() } }
        } else if (!returned) {
            runCatchingIgnoring { openedSnapshot?.close() }
        }
    }

    private fun snapshotToFetchResult(
        snapshot: DiskCache.Snapshot,
        diskCache: DiskCache,
        diskKey: String,
        dataSource: DataSource,
    ): SourceFetchResult =
        SourceFetchResult(
            source =
                ImageSource(
                    file = snapshot.data,
                    fileSystem = diskCache.fileSystem,
                    diskCacheKey = diskKey,
                    closeable = snapshot,
                ),
            mimeType = null,
            dataSource = dataSource,
        )

    private suspend fun fetchServerMediaInMemory(
        serverUrl: String,
        token: String,
        mediaId: String,
    ): SourceFetchResult {
        val bytes =
            serverApi.fetchMediaBytes(serverUrl, token, mediaId)?.takeIf {
                it.size in 1..MAX_IMAGE_BYTES && !looksLikeMarkupPayload(it)
            } ?: throw IOException("Failed to fetch server media bytes: $mediaId")
        return SourceFetchResult(
            source = ImageSource(source = Buffer().write(bytes), fileSystem = FileSystem.SYSTEM),
            mimeType = null,
            dataSource = DataSource.NETWORK,
        )
    }

    private fun offlineFileResult(file: File): SourceFetchResult =
        SourceFetchResult(
            source = ImageSource(file = file.toOkioPath(), fileSystem = FileSystem.SYSTEM),
            mimeType = null,
            dataSource = DataSource.DISK,
        )
}

internal class RocheImageFetcher(
    private val data: RocheImageModel,
    private val options: Options,
    private val imageLoader: ImageLoader,
    private val pipeline: RocheImageSourcePipeline,
    private val publicNetworkFetcherFactory: Fetcher.Factory<coil3.Uri>,
) : Fetcher {
    override suspend fun fetch(): FetchResult? =
        when (data) {
            is RocheImageModel.PublicImage ->
                pipeline.fetchPublicImage(data, imageLoader.diskCache) { diskKey ->
                    val delegateOptions = options.copy(diskCacheKey = diskKey)
                    val delegate =
                        publicNetworkFetcherFactory.create(
                            data = data.url.toUri(),
                            options = delegateOptions,
                            imageLoader = imageLoader,
                        )
                    delegate?.fetch()
                }
            is RocheImageModel.ServerMediaImage ->
                pipeline.fetchServerMedia(data, imageLoader.diskCache)
            is RocheImageModel.EpubAssetImage -> pipeline.fetchEpubAsset(data)
            is RocheImageModel.LocalOfflineCover -> pipeline.fetchLocalOfflineCover(data)
        }

    class Factory(
        private val pipeline: RocheImageSourcePipeline,
        private val publicNetworkFetcherFactory: Fetcher.Factory<coil3.Uri>,
    ) : Fetcher.Factory<RocheImageModel> {
        override fun create(
            data: RocheImageModel,
            options: Options,
            imageLoader: ImageLoader,
        ): Fetcher =
            RocheImageFetcher(
                data = data,
                options = options,
                imageLoader = imageLoader,
                pipeline = pipeline,
                publicNetworkFetcherFactory = publicNetworkFetcherFactory,
            )
    }
}

internal fun validateRocheImageRequestData(data: Any): RocheImageModel =
    data as? RocheImageModel
        ?: throw IllegalArgumentException(
            "Unsupported Coil image request data: ${data::class.simpleName}"
        )

internal class RocheImageOutcomeInterceptor(
    private val pipeline: RocheImageSourcePipeline,
    private val diskCacheProvider: () -> DiskCache?,
) : Interceptor {
    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val model = runCatching {
            validateRocheImageRequestData(chain.request.data)
        }
            .getOrElse { err ->
                return ErrorResult(image = null, request = chain.request, throwable = err)
            }
        val result = chain.proceed()
        pipeline.recordOutcome(
            model = model,
            succeeded = result is SuccessResult,
            throwable = (result as? ErrorResult)?.throwable,
            diskCacheProvider = diskCacheProvider,
        )
        return result
    }
}

/**
 * Application-scoped Coil 3 image engine holding the hardened [ImageLoader], negative retry
 * cooldown tracker, and multi-candidate favicon winner cache.
 */
class RocheImageEngine
internal constructor(
    private val appContext: Context,
    val imageLoader: ImageLoader,
    internal val failureTracker: ImageFailureTracker,
    internal val faviconWinners: FaviconWinnerCache,
) {
    fun clearFailedKey(key: String) {
        failureTracker.clear(key)
    }

    internal fun orderedFaviconCandidates(candidates: List<String>): List<String> =
        faviconWinners.orderedCandidates(candidates)

    suspend fun loadArtworkBitmap(
        urlOrMediaId: String,
        offlineItemId: String? = null,
    ): Bitmap? {
        val model =
            resolveImageModel(
                rawKey = urlOrMediaId,
                allowServerMedia = true,
                offlineItemId = offlineItemId,
            ) ?: return null
        val request =
            ImageRequest.Builder(appContext)
                .data(model)
                .size(TARGET_THUMBNAIL_PX)
                .scale(Scale.FIT)
                .precision(Precision.INEXACT)
                // Media3 artwork is compressed into JPEG/PNG bytes for notifications, which
                // requires software-readable pixels.
                .allowHardware(false)
                .build()
        val result = imageLoader.execute(request)
        return (result as? SuccessResult)?.image?.toBitmap()
    }

    fun shutdown() {
        runCatchingIgnoring { imageLoader.shutdown() }
    }
}

@OptIn(ExperimentalCoilApi::class)
internal fun createRocheImageEngine(
    appContext: Context,
    publicHttpClientProvider: () -> OkHttpClient,
    serverApi: RocheServerApi,
    settings: SettingsRepository,
    mediaStorageLayout: MediaStorageLayout,
    isServerReachable: (String) -> Boolean,
    epubDocumentStore: EpubDocumentStore = EpubDocumentStore(mediaStorageLayout.rootDir),
): RocheImageEngine {
    val failureTracker = ImageFailureTracker()
    val faviconWinners = FaviconWinnerCache()
    val pipeline =
        RocheImageSourcePipeline(
            mediaStorageLayout = mediaStorageLayout,
            serverApi = serverApi,
            settings = settings,
            isServerReachable = isServerReachable,
            failureTracker = failureTracker,
            epubDocumentStore = epubDocumentStore,
        )
    val publicImageClient by lazy {
        createPublicImageOkHttpClient(baseClient = publicHttpClientProvider())
    }
    val publicNetworkFetcherFactory =
        OkHttpNetworkFetcherFactory(
            callFactory = { publicImageClient },
            concurrentRequestStrategy = { DeDupeConcurrentRequestStrategy() },
        )
    val imageLoader =
        buildRocheImageLoader(
            appContext = appContext,
            pipeline = pipeline,
            publicNetworkFetcherFactory = publicNetworkFetcherFactory,
        )
    return RocheImageEngine(
        appContext = appContext,
        imageLoader = imageLoader,
        failureTracker = failureTracker,
        faviconWinners = faviconWinners,
    )
}

private fun buildRocheImageLoader(
    appContext: Context,
    pipeline: RocheImageSourcePipeline,
    publicNetworkFetcherFactory: Fetcher.Factory<coil3.Uri>,
): ImageLoader {
    var loaderRef: ImageLoader? = null
    val imageLoader =
        ImageLoader.Builder(appContext)
            // Disable ServiceLoader discovery so coil-network-okhttp never auto-registers an
            // unguarded default OkHttpClient and cold start avoids classpath scanning.
            .serviceLoaderEnabled(false)
            .maxBitmapSize(Size(MAX_BITMAP_DIMENSION_PX, MAX_BITMAP_DIMENSION_PX))
            .fetcherCoroutineContext(Dispatchers.IO.limitedParallelism(MAX_CONCURRENT_IMAGE_LOADS))
            .memoryCache {
                MemoryCache.Builder().maxSizeBytes(COIL_MEMORY_CACHE_MAX_BYTES).build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(appContext.cacheDir, COIL_DISK_CACHE_SUBDIR).toOkioPath())
                    .maxSizeBytes(COIL_DISK_CACHE_MAX_BYTES)
                    .build()
            }
            .components {
                add(
                    RocheImageOutcomeInterceptor(
                        pipeline = pipeline,
                        diskCacheProvider = { loaderRef?.diskCache },
                    )
                )
                add(RocheImageKeyer())
                add(
                    RocheImageFetcher.Factory(
                        pipeline = pipeline,
                        publicNetworkFetcherFactory = publicNetworkFetcherFactory,
                    )
                )
                // Also bind raw HTTPS URIs to the exact same SSRF-hardened OkHttp client so no
                // caller can ever bypass ImageSecurityInterceptor or PublicPinnedDns.
                add(publicNetworkFetcherFactory)
            }
            .build()
    loaderRef = imageLoader
    return imageLoader
}
