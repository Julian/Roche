package com.grayvines.roche.media

import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.isServerUnreachableFailure
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RemoteMediaDto
import com.grayvines.roche.data.remote.RocheServerApi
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
    private val thumbnailDiskCache: ThumbnailDiskCache,
    private val isServerReachable: (String) -> Boolean,
    private val onServerTransportFailure: () -> Unit,
    private val evictItemFiles: suspend (String) -> Unit,
) {
    private fun canUseServer(serverUrl: String, token: String): Boolean =
        serverUrl.isNotBlank() && token.isNotBlank() && isServerReachable(serverUrl)

    internal suspend fun cacheItemMediaBestEffort(
        serverUrl: String,
        token: String,
        itemId: String,
        thumbnailMediaId: String?,
        externalImageUrls: List<String>,
        isFlightActive: () -> Boolean,
        shouldEvictOnCancel: () -> Boolean,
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
        val thumbnailIds = collectThumbnailMediaIds(remoteMedia, thumbnailMediaId)
        val cachedPrimaryCount =
            downloadEligibleMediaConcurrently(
                serverUrl = serverUrl,
                token = token,
                itemId = itemId,
                eligibleIds = eligibleIds,
                thumbnailIds = thumbnailIds,
                externalImageUrls = externalImageUrls,
                isFlightActive = isFlightActive,
                shouldEvictOnCancel = shouldEvictOnCancel,
            )
        return if (isFlightActive()) cachedPrimaryCount else 0
    }

    private suspend fun downloadEligibleMediaConcurrently(
        serverUrl: String,
        token: String,
        itemId: String,
        eligibleIds: List<String>,
        thumbnailIds: Set<String>,
        externalImageUrls: List<String>,
        isFlightActive: () -> Boolean,
        shouldEvictOnCancel: () -> Boolean,
    ): Int {
        val cachedPrimaryCount = AtomicInteger(0)
        val semaphore = Semaphore(MAX_CONCURRENT_ITEM_MEDIA)
        coroutineScope {
            for (mediaId in eligibleIds) {
                launch {
                    semaphore.withPermit {
                        if (
                            cacheSingleServerMediaIfEligible(
                                serverUrl = serverUrl,
                                token = token,
                                itemId = itemId,
                                mediaId = mediaId,
                                isThumbnail = mediaId in thumbnailIds,
                                isFlightActive = isFlightActive,
                                shouldEvictOnCancel = shouldEvictOnCancel,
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
                        cacheExternalThumbnailBestEffort(
                            thumbnailDiskCache = thumbnailDiskCache,
                            publicWebFetcher = publicWebFetcher,
                            thumbnailUrl = imageUrl,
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
        isThumbnail: Boolean,
        isFlightActive: () -> Boolean,
        shouldEvictOnCancel: () -> Boolean,
    ): Boolean {
        if (!isFlightActive() || !canUseServer(serverUrl, token)) return false
        val cached =
            downloadAndCacheSingleMedia(
                serverUrl = serverUrl,
                token = token,
                itemId = itemId,
                mediaId = mediaId,
                isThumbnail = isThumbnail,
                isFlightActive = isFlightActive,
                shouldEvictOnCancel = shouldEvictOnCancel,
            )
        return cached && !isThumbnail
    }

    private suspend fun downloadAndCacheSingleMedia(
        serverUrl: String,
        token: String,
        itemId: String,
        mediaId: String,
        isThumbnail: Boolean,
        isFlightActive: () -> Boolean,
        shouldEvictOnCancel: () -> Boolean,
    ): Boolean {
        if (!isFlightActive()) return false
        val (targetFile, alreadyCached) =
            withContext(Dispatchers.IO) {
                val file =
                    layout.itemMediaFile(itemId = itemId, fileName = mediaId, createParent = true)
                val cached =
                    file != null && file.isFile && file.length() in 1L..MAX_OFFLINE_MEDIA_BYTES
                file to cached
            }
        if (targetFile == null) return false
        return if (alreadyCached) {
            if (isThumbnail) {
                copyMediaThumbnailIfMissing(mediaId, targetFile)
            }
            isFlightActive()
        } else {
            streamServerMediaToTarget(
                serverUrl = serverUrl,
                token = token,
                itemId = itemId,
                mediaId = mediaId,
                targetFile = targetFile,
                isThumbnail = isThumbnail,
                isFlightActive = isFlightActive,
                shouldEvictOnCancel = shouldEvictOnCancel,
            )
        }
    }

    private suspend fun streamServerMediaToTarget(
        serverUrl: String,
        token: String,
        itemId: String,
        mediaId: String,
        targetFile: File,
        isThumbnail: Boolean,
        isFlightActive: () -> Boolean,
        shouldEvictOnCancel: () -> Boolean,
    ): Boolean {
        val streamed =
            serverApi.streamMediaToFile(
                serverUrl = serverUrl,
                token = token,
                mediaId = mediaId,
                targetFile = targetFile,
                maxBytes = MAX_OFFLINE_MEDIA_BYTES,
            )
        val stillActive = isFlightActive()
        if (!stillActive && shouldEvictOnCancel()) {
            evictItemFiles(itemId)
        } else if (stillActive && streamed && isThumbnail) {
            copyMediaThumbnailIfMissing(mediaId, targetFile)
        }
        return streamed && stillActive
    }

    private suspend fun copyMediaThumbnailIfMissing(mediaId: String, targetFile: File) {
        val alreadyInThumbCache =
            withContext(Dispatchers.IO) { thumbnailDiskCache.findCachedFile(mediaId) != null }
        if (!alreadyInThumbCache) {
            runSuspendCatching { thumbnailDiskCache.copyFromFile(mediaId, targetFile) }
        }
    }
}

private const val MAX_CONCURRENT_ITEM_MEDIA = 4
