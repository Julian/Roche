package com.grayvines.roche.media

import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.isServerUnreachableFailure
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RemoteMediaDto
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.remote.StreamProgressListener
import com.grayvines.roche.data.remote.maxMediaBytesForType
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Bounded-concurrency downloader for per-item server media files and external article/thumbnail
 * images used by [OfflineCacheManager].
 */
internal class OfflineMediaDownloader(
    private val serverApi: RocheServerApi,
    private val publicWebFetcher: PublicWebFetcher,
    private val layout: MediaStorageLayout,
    private val canUseServer: (String, String) -> Boolean,
    private val onServerTransportFailure: () -> Unit,
    private val evictItemFiles: suspend (String) -> Unit,
) {
    private val imageLocks = KeyedMutexMap()

    internal suspend fun cacheItemMediaBestEffort(
        serverUrl: String,
        token: String,
        itemId: String,
        thumbnailMediaId: String?,
        externalImageUrls: List<String>,
        isFlightActive: () -> Boolean,
        shouldEvictOnCancel: () -> Boolean,
        onPrimaryMediaProgress: StreamProgressListener? = null,
    ): Int {
        if (layout.rootDir == null) return 0
        val (remoteMedia, canDownloadServerMedia) =
            fetchRemoteMediaIfReachable(serverUrl, token, itemId)
        val eligibleIds =
            if (canDownloadServerMedia) {
                collectEligibleMediaIds(remoteMedia, thumbnailMediaId)
            } else {
                emptyList()
            }
        val maxBytesById = remoteMedia.associate { it.id to maxMediaBytesForType(it.mediaType) }
        val eligibleMedia = eligibleIds.map { id ->
            id to (maxBytesById[id] ?: MAX_OFFLINE_MEDIA_BYTES)
        }
        val thumbnailIds = collectThumbnailMediaIds(remoteMedia, thumbnailMediaId)
        val primaryIds = eligibleIds.filterNot { it in thumbnailIds }
        val singlePrimaryProgress = if (primaryIds.size == 1) onPrimaryMediaProgress else null
        val cachedPrimaryCount =
            downloadEligibleMediaConcurrently(
                serverUrl = serverUrl,
                token = token,
                itemId = itemId,
                eligibleMedia = eligibleMedia,
                thumbnailIds = thumbnailIds,
                externalImageUrls = externalImageUrls,
                isFlightActive = isFlightActive,
                shouldEvictOnCancel = shouldEvictOnCancel,
                onPrimaryMediaProgress = singlePrimaryProgress,
            )
        return if (isFlightActive()) cachedPrimaryCount else 0
    }

    private suspend fun downloadEligibleMediaConcurrently(
        serverUrl: String,
        token: String,
        itemId: String,
        eligibleMedia: List<Pair<String, Long>>,
        thumbnailIds: Set<String>,
        externalImageUrls: List<String>,
        isFlightActive: () -> Boolean,
        shouldEvictOnCancel: () -> Boolean,
        onPrimaryMediaProgress: StreamProgressListener?,
    ): Int {
        val cachedPrimaryCount = AtomicInteger(0)
        val semaphore = Semaphore(MAX_CONCURRENT_ITEM_MEDIA)
        coroutineScope {
            for ((mediaId, maxBytes) in eligibleMedia) {
                launch {
                    semaphore.withPermit {
                        val isThumbnail = mediaId in thumbnailIds
                        if (
                            cacheSingleServerMediaIfEligible(
                                serverUrl = serverUrl,
                                token = token,
                                itemId = itemId,
                                mediaId = mediaId,
                                maxBytes = maxBytes,
                                isThumbnail = isThumbnail,
                                isFlightActive = isFlightActive,
                                shouldEvictOnCancel = shouldEvictOnCancel,
                                onProgress = if (isThumbnail) null else onPrimaryMediaProgress,
                            )
                        ) {
                            cachedPrimaryCount.incrementAndGet()
                        }
                    }
                }
            }
            for (imageUrl in externalImageUrls) {
                launch {
                    semaphore.withPermit {
                        cacheOfflineItemImageBestEffort(
                            layout = layout,
                            imageLocks = imageLocks,
                            publicWebFetcher = publicWebFetcher,
                            itemId = itemId,
                            imageUrl = imageUrl,
                            isFlightActive = isFlightActive,
                        )
                    }
                }
            }
        }
        return cachedPrimaryCount.get()
    }

    private suspend fun fetchRemoteMediaIfReachable(
        serverUrl: String,
        token: String,
        itemId: String,
    ): Pair<List<RemoteMediaDto>, Boolean> {
        if (!canUseServer(serverUrl, token)) return emptyList<RemoteMediaDto>() to false
        var serverMediaFailedUnreachable = false
        val remoteMedia = runSuspendCatching {
            serverApi.fetchItemMedia(serverUrl, token, itemId)
        }
            .onFailure { err ->
                if (isServerUnreachableFailure(err)) {
                    serverMediaFailedUnreachable = true
                    onServerTransportFailure()
                }
            }
            .getOrDefault(emptyList())
        return remoteMedia to !serverMediaFailedUnreachable
    }

    private fun collectThumbnailMediaIds(
        remoteMedia: List<RemoteMediaDto>,
        thumbnailMediaId: String?,
    ): Set<String> =
        remoteMedia
            .filter { it.mediaType.equals("thumbnail", ignoreCase = true) }
            .map { it.id }
            .toMutableSet()
            .apply { thumbnailMediaId?.takeIf { it.isNotBlank() }?.let { add(it) } }

    private suspend fun cacheSingleServerMediaIfEligible(
        serverUrl: String,
        token: String,
        itemId: String,
        mediaId: String,
        maxBytes: Long,
        isThumbnail: Boolean,
        isFlightActive: () -> Boolean,
        shouldEvictOnCancel: () -> Boolean,
        onProgress: StreamProgressListener?,
    ): Boolean {
        if (!isFlightActive() || !canUseServer(serverUrl, token)) return false
        val cached =
            downloadAndCacheSingleMedia(
                serverUrl = serverUrl,
                token = token,
                itemId = itemId,
                mediaId = mediaId,
                maxBytes = maxBytes,
                isFlightActive = isFlightActive,
                shouldEvictOnCancel = shouldEvictOnCancel,
                onProgress = onProgress,
            )
        return cached && !isThumbnail
    }

    private suspend fun downloadAndCacheSingleMedia(
        serverUrl: String,
        token: String,
        itemId: String,
        mediaId: String,
        maxBytes: Long,
        isFlightActive: () -> Boolean,
        shouldEvictOnCancel: () -> Boolean,
        onProgress: StreamProgressListener?,
    ): Boolean {
        if (!isFlightActive()) return false
        val (targetFile, alreadyCached) =
            withContext(Dispatchers.IO) {
                val file =
                    layout.itemMediaFile(itemId = itemId, fileName = mediaId, createParent = true)
                val cached = file != null && file.isFile && file.length() in 1L..maxBytes
                file to cached
            }
        if (targetFile == null) return false
        return if (alreadyCached) {
            isFlightActive()
        } else {
            streamServerMediaToTarget(
                serverUrl = serverUrl,
                token = token,
                itemId = itemId,
                mediaId = mediaId,
                targetFile = targetFile,
                maxBytes = maxBytes,
                isFlightActive = isFlightActive,
                shouldEvictOnCancel = shouldEvictOnCancel,
                onProgress = onProgress,
            )
        }
    }

    private suspend fun streamServerMediaToTarget(
        serverUrl: String,
        token: String,
        itemId: String,
        mediaId: String,
        targetFile: File,
        maxBytes: Long,
        isFlightActive: () -> Boolean,
        shouldEvictOnCancel: () -> Boolean,
        onProgress: StreamProgressListener?,
    ): Boolean {
        val streamed =
            serverApi.streamMediaToFile(
                serverUrl = serverUrl,
                token = token,
                mediaId = mediaId,
                targetFile = targetFile,
                maxBytes = maxBytes,
                onProgress = onProgress,
            )
        val stillActive = isFlightActive()
        if (!stillActive && shouldEvictOnCancel()) {
            evictItemFiles(itemId)
        }
        return streamed && stillActive
    }
}

private const val MAX_CONCURRENT_ITEM_MEDIA = 4
