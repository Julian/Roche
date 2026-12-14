package com.grayvines.roche.media

import com.grayvines.roche.core.ENTRY_KIND_PODCAST_EPISODE
import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.deterministicTagId
import com.grayvines.roche.core.extractAllImageUrlsFromHtml
import com.grayvines.roche.core.extractFirstImageUrlFromHtml
import com.grayvines.roche.core.isDirectAudioUrl
import com.grayvines.roche.core.isHttpOrHttpsUrl
import com.grayvines.roche.core.isLocalPdfUrl
import com.grayvines.roche.core.isNonThumbnailUrl
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.normalizeTagName
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.isServerUnreachableFailure
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.MAX_SQLITE_HTML_CHARS
import com.grayvines.roche.data.local.MAX_SQLITE_SUMMARY_CHARS
import com.grayvines.roche.data.local.MAX_SQLITE_TEXT_CHARS
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.attachTagsLocally
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RemoteItemDto
import com.grayvines.roche.data.remote.RemoteMediaDto
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.sync.NetworkTierProvider
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class OfflineCacheManager(
    private val dao: RocheDao,
    private val serverApi: RocheServerApi,
    private val settings: SettingsRepository,
    private val writeLock: DbWriteLock,
    private val publicWebFetcher: PublicWebFetcher = PublicWebFetcher(),
    private val cacheDir: File? = null,
    private val thumbnailDiskCache: ThumbnailDiskCache = ThumbnailDiskCache(cacheDir),
    private val maxOfflineCacheBytes: Long = DEFAULT_MAX_OFFLINE_CACHE_BYTES,
    private val isServerReachable: (String) -> Boolean = { true },
    private val onServerTransportFailure: () -> Unit = {},
    private val networkTierProvider: NetworkTierProvider = NetworkTierProvider { NetworkTier.WIFI },
) {
    private val layout = MediaStorageLayout(cacheDir)
    private val activeFlights = ConcurrentHashMap<String, DownloadFlight>()
    private val itemLocks = KeyedMutexMap()
    private val quotaMutex = Mutex()
    private val _inFlightEntryIds = MutableStateFlow<Set<String>>(emptySet())
    internal val inFlightEntryIds: StateFlow<Set<String>> = _inFlightEntryIds.asStateFlow()

    private class DownloadFlight(val cancelJob: CompletableJob) {
        val result = CompletableDeferred<Boolean>()
    }

    private fun publishInFlightIds() {
        _inFlightEntryIds.value = activeFlights.keys.toSet()
    }

    internal suspend fun setOfflineCacheState(itemId: String, enabled: Boolean): Boolean {
        if (!enabled) {
            return disableOfflineCache(itemId)
        }
        val cancelJob = Job(currentCoroutineContext()[Job])
        val candidate = DownloadFlight(cancelJob)
        val existing = activeFlights.putIfAbsent(itemId, candidate)
        if (existing != null) {
            cancelJob.cancel()
            return existing.result.await()
        }
        publishInFlightIds()
        return executeDownloadFlight(itemId, candidate)
    }

    private suspend fun disableOfflineCache(itemId: String): Boolean {
        val removed = activeFlights.remove(itemId)
        removed?.cancelJob?.cancel()
        publishInFlightIds()
        itemLocks.withKeyLock(itemId) {
            if (activeFlights[itemId] == null) {
                writeLock.withLock { dao.updateItemCachedOffline(itemId, false) }
                evictCachedItemFilesLocked(itemId)
            }
        }
        return false
    }

    private suspend fun executeDownloadFlight(itemId: String, flight: DownloadFlight): Boolean {
        var outcome = false
        var failure: Throwable? = null
        try {
            val result =
                try {
                    runSuspendCatching {
                        withContext(flight.cancelJob) {
                            itemLocks.withKeyLock(itemId) {
                                if (isFlightActive(itemId, flight)) {
                                    populateOfflineCache(itemId = itemId, flight = flight)
                                } else {
                                    false
                                }
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    if (currentCoroutineContext().isActive && flight.cancelJob.isCancelled) {
                        Result.success(false)
                    } else {
                        throw ce
                    }
                }
            outcome = result.getOrDefault(false)
            failure = result.exceptionOrNull()
            if (outcome) {
                // Run quota eviction strictly after releasing itemLocks[itemId] and outside
                // flight.cancelJob so global lock order stays acyclic:
                // quotaMutex -> itemLocks[*] -> writeLock.
                runSuspendCatching { enforceOfflineDiskQuota(protectedItemId = itemId) }
                    .onFailure { err ->
                        RocheLog.warn(LOG_TAG, "Failed to enforce offline cache quota", err)
                    }
            }
        } finally {
            flight.cancelJob.complete()
            activeFlights.remove(itemId, flight)
            publishInFlightIds()
            val err = failure
            if (err != null) {
                flight.result.completeExceptionally(err)
            } else {
                flight.result.complete(outcome)
            }
        }
        failure?.let { throw it }
        return outcome
    }

    private fun canUseServer(serverUrl: String, token: String): Boolean =
        serverUrl.isNotBlank() && token.isNotBlank() && isServerReachable(serverUrl)

    internal suspend fun hydrateItemForReader(itemId: String) {
        val existing = dao.getItemById(itemId) ?: return
        if (!existing.contentHtml.isNullOrBlank()) return
        val currentSettings = settings.settings.first()
        val serverUrl = currentSettings.serverUrl
        val token = currentSettings.bearerToken
        if (canUseServer(serverUrl, token)) {
            runSuspendCatching {
                val detail = serverApi.fetchItemDetail(serverUrl, token, itemId)
                writeLock.withWriteTx(dao) {
                    val latest = dao.getItemById(itemId)
                    if (latest != null) {
                        dao.upsertItem(mergeHydratedItemDetail(latest, detail), markDirty = false)
                    }
                }
            }
                .onFailure { err ->
                    if (isServerUnreachableFailure(err)) {
                        onServerTransportFailure()
                    }
                    RocheLog.warn(LOG_TAG, "Failed to hydrate reader item $itemId", err)
                }
        }
        val afterServer = dao.getItemById(itemId)
        if (afterServer != null && afterServer.contentHtml.isNullOrBlank()) {
            hydrateArticleHtmlOnDevice(
                dao = dao,
                writeLock = writeLock,
                publicWebFetcher = publicWebFetcher,
                item = afterServer,
            )
        }
    }

    internal suspend fun fetchFullArticleForReader(
        itemId: String,
        nodeId: String,
        afterPersistInTx: (suspend (RocheDao, InboxItemRow) -> Unit)? = null,
    ): InboxItemRow? {
        val current = dao.getItemById(itemId) ?: return null
        return fetchFullArticleOnDevice(
            dao = dao,
            writeLock = writeLock,
            publicWebFetcher = publicWebFetcher,
            item = current,
            onlyIfBlank = false,
            onlyIfRicher = false,
            markDirty = isSyncableItemUrl(current.url),
            nodeId = nodeId,
            afterPersistInTx = afterPersistInTx,
        )
    }

    private fun isFlightActive(itemId: String, flight: DownloadFlight): Boolean =
        activeFlights[itemId] === flight

    private suspend fun populateOfflineCache(itemId: String, flight: DownloadFlight): Boolean {
        if (dao.getItemById(itemId) == null) return false
        val currentSettings = settings.settings.first()
        val serverUrl = currentSettings.serverUrl
        val token = currentSettings.bearerToken
        val (hydrated, latest) = hydrateForOfflineCache(serverUrl, token, itemId, flight)
        if (!isFlightActive(itemId, flight) || latest == null) {
            return abortOfflineCacheAttempt(itemId, flight)
        }
        val audioUrl = resolveOfflineAudioUrl(hydrated, latest)
        val audioEnclosureCached =
            !audioUrl.isNullOrBlank() && cacheAudioEnclosure(itemId, audioUrl, flight)
        val cachedPrimaryMediaCount =
            cacheItemMediaBestEffort(
                serverUrl = serverUrl,
                token = token,
                itemId = itemId,
                thumbnailMediaId = hydrated?.thumbnailMediaId ?: latest.thumbnailMediaId,
                externalImageUrls = collectExternalImageUrls(hydrated, latest),
                flight = flight,
            )
        val normalizedType = (hydrated?.contentType ?: latest.contentType).lowercase(Locale.ROOT)
        val directPdfCached =
            cachedPrimaryMediaCount == 0 &&
                isDirectPdfFallbackType(normalizedType) &&
                cacheDirectPublicPdfBestEffort(
                    item = hydrated ?: latest,
                    normalizedType = normalizedType,
                    layout = layout,
                    publicWebFetcher = publicWebFetcher,
                    isFlightActive = { isFlightActive(itemId, flight) },
                )
        val effectivePrimaryMediaCount = if (directPdfCached) 1 else cachedPrimaryMediaCount
        val mediaReady =
            isRequiredMediaCached(
                contentType = normalizedType,
                hasAudioUrl = !audioUrl.isNullOrBlank(),
                audioEnclosureCached = audioEnclosureCached,
                cachedPrimaryMediaCount = effectivePrimaryMediaCount,
            )
        return finalizeOfflineCacheAttempt(itemId, flight, mediaReady)
    }

    private suspend fun hydrateForOfflineCache(
        serverUrl: String,
        token: String,
        itemId: String,
        flight: DownloadFlight,
    ): Pair<InboxItemRow?, InboxItemRow?> {
        val serverHydrated =
            if (canUseServer(serverUrl, token)) {
                hydrateItemDetailBestEffort(serverUrl, token, itemId, flight)
            } else {
                null
            }
        val latestAfterServer = dao.getItemById(itemId)
        if (!isFlightActive(itemId, flight) || latestAfterServer == null) {
            return serverHydrated to latestAfterServer
        }
        val onDeviceHydrated =
            if (latestAfterServer.contentHtml.isNullOrBlank()) {
                hydrateArticleHtmlOnDevice(
                    dao = dao,
                    writeLock = writeLock,
                    publicWebFetcher = publicWebFetcher,
                    item = latestAfterServer,
                    shouldPersist = { isFlightActive(itemId, flight) },
                )
            } else {
                null
            }
        return (onDeviceHydrated ?: serverHydrated) to (onDeviceHydrated ?: latestAfterServer)
    }

    private suspend fun finalizeOfflineCacheAttempt(
        itemId: String,
        flight: DownloadFlight,
        mediaReady: Boolean,
    ): Boolean {
        val committed =
            if (mediaReady && isFlightActive(itemId, flight)) {
                writeLock.withLock {
                    if (isFlightActive(itemId, flight) && dao.getItemById(itemId) != null) {
                        dao.updateItemCachedOffline(itemId, true)
                        true
                    } else {
                        false
                    }
                }
            } else {
                false
            }
        return if (committed) {
            true
        } else {
            abortOfflineCacheAttempt(itemId, flight)
        }
    }

    private suspend fun abortOfflineCacheAttempt(itemId: String, flight: DownloadFlight): Boolean {
        val current = activeFlights[itemId]
        if (current == null || current === flight) {
            writeLock.withLock { dao.updateItemCachedOffline(itemId, false) }
            evictCachedItemFilesLocked(itemId)
        }
        return false
    }

    internal suspend fun autoDownloadNewEpisodes() {
        if (networkTierProvider.currentNetworkTier() != NetworkTier.WIFI) return
        val autoDownloadFeedIds =
            dao.getAllFeeds().filter { it.isActive && it.autoDownloadEpisodes }.map { it.id }
        if (autoDownloadFeedIds.isEmpty()) return
        val candidateIds = LinkedHashSet<String>()
        for (feedId in autoDownloadFeedIds) {
            candidateIds.addAll(
                dao.getUncachedAudioIdsForFeed(
                    feedId = feedId,
                    limit = MAX_AUTO_DOWNLOAD_PER_FEED,
                )
            )
        }
        for (itemId in candidateIds) {
            setOfflineCacheState(itemId = itemId, enabled = true)
        }
    }

    private suspend fun cacheAudioEnclosure(
        itemId: String,
        audioUrl: String,
        flight: DownloadFlight,
    ): Boolean {
        val targetFile =
            if (isFlightActive(itemId, flight)) {
                withContext(Dispatchers.IO) {
                    layout.audioEnclosureFile(itemId, createParent = true)
                }
            } else {
                null
            } ?: return false
        val streamed = publicWebFetcher.streamBinaryToFile(audioUrl, targetFile)
        val valid =
            streamed &&
                isFlightActive(itemId, flight) &&
                withContext(Dispatchers.IO) { targetFile.isFile && targetFile.length() > 0L }
        val current = activeFlights[itemId]
        if (!valid && (current == null || current === flight)) {
            evictCachedItemFilesLocked(itemId)
        }
        return valid
    }

    private suspend fun hydrateItemDetailBestEffort(
        serverUrl: String,
        token: String,
        itemId: String,
        flight: DownloadFlight,
    ): InboxItemRow? = runSuspendCatching {
        if (!isFlightActive(itemId, flight)) return null
        val detail = serverApi.fetchItemDetail(serverUrl, token, itemId)
        if (!isFlightActive(itemId, flight)) return null
        applyHydratedDetail(itemId, detail)
    }
        .onFailure { err ->
            if (isServerUnreachableFailure(err)) {
                onServerTransportFailure()
            }
        }
        .getOrNull()

    private suspend fun applyHydratedDetail(
        itemId: String,
        detail: RemoteItemDto,
    ): InboxItemRow? =
        writeLock.withWriteTx(dao) {
            dao.getItemById(itemId)?.let { current ->
                val hydrated = mergeHydratedItemDetail(current, detail)
                dao.upsertItem(hydrated, markDirty = false)
                val tombstones =
                    dao.getAllTombstones()
                        .filter {
                            it.entityType.equals(
                                TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                                ignoreCase = true,
                            )
                        }
                        .mapTo(HashSet()) { it.naturalKey }
                val allowedTags =
                    detail.tagNames.filter { rawTag ->
                        val tagId = deterministicTagId(normalizeTagName(rawTag))
                        collectionEntryNaturalKey(tagId, itemId) !in tombstones
                    }
                if (allowedTags.isNotEmpty()) {
                    attachTagsLocally(
                        dao = dao,
                        itemId = itemId,
                        tagNames = allowedTags,
                        markDirty = false,
                    )
                }
                hydrated
            }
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

    private suspend fun cacheItemMediaBestEffort(
        serverUrl: String,
        token: String,
        itemId: String,
        thumbnailMediaId: String?,
        externalImageUrls: List<String> = emptyList(),
        flight: DownloadFlight,
    ): Int {
        if (cacheDir == null) return 0
        val (remoteMedia, canDownloadServerMedia) =
            fetchRemoteMediaIfReachable(serverUrl, token, itemId)
        val eligibleIds =
            if (canDownloadServerMedia) {
                collectEligibleMediaIds(remoteMedia, thumbnailMediaId)
            } else {
                emptyList()
            }
        val thumbnailIds =
            remoteMedia
                .filter { it.mediaType.equals("thumbnail", ignoreCase = true) }
                .map { it.id }
                .toMutableSet()
                .apply { thumbnailMediaId?.takeIf { it.isNotBlank() }?.let { add(it) } }

        var cachedPrimaryCount = 0
        for (mediaId in eligibleIds) {
            if (!isFlightActive(itemId, flight) || !canUseServer(serverUrl, token)) break
            val isThumbnail = mediaId in thumbnailIds
            val cached =
                downloadAndCacheSingleMedia(
                    serverUrl = serverUrl,
                    token = token,
                    itemId = itemId,
                    mediaId = mediaId,
                    isThumbnail = isThumbnail,
                    flight = flight,
                )
            if (cached && !isThumbnail) {
                cachedPrimaryCount++
            }
        }
        for (imageUrl in externalImageUrls) {
            cacheExternalThumbBestEffort(
                itemId = itemId,
                thumbnailUrl = imageUrl,
                flight = flight,
            )
        }
        return if (isFlightActive(itemId, flight)) cachedPrimaryCount else 0
    }

    private suspend fun cacheExternalThumbBestEffort(
        itemId: String,
        thumbnailUrl: String,
        flight: DownloadFlight,
    ) {
        if (!isFlightActive(itemId, flight)) return
        val fetched =
            publicWebFetcher.fetchImageBytes(
                imageUrl = thumbnailUrl,
                maxBytes = MAX_OFFLINE_THUMBNAIL_BYTES.toInt(),
            )
        val bytes = fetched?.takeIf { it.isNotEmpty() && it.size <= MAX_OFFLINE_THUMBNAIL_BYTES }
        if (bytes == null) return
        if (isFlightActive(itemId, flight)) {
            runSuspendCatching { thumbnailDiskCache.writeBytes(thumbnailUrl, bytes) }
        }
    }

    private suspend fun downloadAndCacheSingleMedia(
        serverUrl: String,
        token: String,
        itemId: String,
        mediaId: String,
        isThumbnail: Boolean,
        flight: DownloadFlight,
    ): Boolean {
        val targetFile =
            if (isFlightActive(itemId, flight)) {
                withContext(Dispatchers.IO) {
                    layout.itemMediaFile(itemId = itemId, fileName = mediaId, createParent = true)
                }
            } else {
                null
            } ?: return false
        val streamed =
            serverApi.streamMediaToFile(
                serverUrl = serverUrl,
                token = token,
                mediaId = mediaId,
                targetFile = targetFile,
                maxBytes = MAX_OFFLINE_MEDIA_BYTES,
            )
        val stillActive = isFlightActive(itemId, flight)
        val current = activeFlights[itemId]
        if (!stillActive && (current == null || current === flight)) {
            evictCachedItemFilesLocked(itemId)
        } else if (stillActive && streamed && isThumbnail) {
            runSuspendCatching { thumbnailDiskCache.copyFromFile(mediaId, targetFile) }
        }
        return streamed && stillActive
    }

    internal suspend fun evictCachedItemFiles(itemId: String) {
        val removed = activeFlights.remove(itemId)
        removed?.cancelJob?.cancel()
        publishInFlightIds()
        itemLocks.withKeyLock(itemId) {
            if (activeFlights[itemId] == null) {
                evictCachedItemFilesLocked(itemId)
            }
        }
    }

    private suspend fun evictCachedItemFilesLocked(itemId: String) {
        withContext(Dispatchers.IO) {
            runSuspendCatching { layout.itemDir(itemId)?.deleteRecursively() }
                .onFailure { err ->
                    RocheLog.warn(LOG_TAG, "Failed to evict offline files for $itemId", err)
                }
        }
    }

    internal suspend fun cachedBytesByEntryId(): Map<String, Long> {
        val itemsRoot = layout.itemsDir ?: return emptyMap()
        return withContext(Dispatchers.IO) {
            scanCachedItemDirectories(itemsRoot).associate { it.itemId to it.sizeBytes }
        }
    }

    internal suspend fun enforceOfflineDiskQuota(protectedItemId: String? = null) {
        val itemsRoot = layout.itemsDir ?: return
        if (maxOfflineCacheBytes <= 0L) return
        quotaMutex.withLock {
            val entries = withContext(Dispatchers.IO) { scanCachedItemDirectories(itemsRoot) }
            val totalBytes = entries.sumOf { it.sizeBytes }
            if (totalBytes > maxOfflineCacheBytes) {
                val archivedIds = loadArchivedEntryIds()
                val localPdfIds = loadLocalPdfEntryIds(entries.map { it.itemId })
                val protectedIds = activeFlights.keys + localPdfIds + listOfNotNull(protectedItemId)
                val candidates = sortQuotaEvictionCandidates(entries, protectedIds, archivedIds)
                evictCandidatesUntilUnderQuota(candidates, totalBytes)
            }
        }
    }

    private suspend fun loadLocalPdfEntryIds(cachedItemIds: List<String>): Set<String> {
        if (cachedItemIds.isEmpty()) return emptySet()
        val result = HashSet<String>()
        for (chunk in cachedItemIds.distinct().chunked(LOCAL_PDF_LOOKUP_CHUNK_SIZE)) {
            for (entry in dao.getEntriesByIds(chunk)) {
                if (isLocalPdfUrl(entry.url)) {
                    result.add(entry.id)
                }
            }
        }
        return result
    }

    private suspend fun loadArchivedEntryIds(): Set<String> {
        val wantIds = dao.getAllWantEntryIds().toHashSet()
        return dao.getAllEntryStates()
            .filter { state ->
                state.inboxState.equals("dismissed", ignoreCase = true) ||
                    state.inboxState.equals("none", ignoreCase = true) &&
                        !state.readAt.isNullOrBlank() &&
                        state.entryId !in wantIds
            }
            .mapTo(HashSet()) { it.entryId }
    }

    private suspend fun evictCandidatesUntilUnderQuota(
        candidates: List<CachedItemDirInfo>,
        initialBytes: Long,
    ) {
        var remainingBytes = initialBytes
        for (candidate in candidates) {
            if (remainingBytes <= maxOfflineCacheBytes) break
            if (
                !activeFlights.containsKey(candidate.itemId) && evictSingleQuotaCandidate(candidate)
            ) {
                remainingBytes = (remainingBytes - candidate.sizeBytes).coerceAtLeast(0L)
            }
        }
    }

    private suspend fun evictSingleQuotaCandidate(candidate: CachedItemDirInfo): Boolean =
        itemLocks.withKeyLock(candidate.itemId) {
            writeLock.withLock {
                if (activeFlights.containsKey(candidate.itemId)) {
                    false
                } else {
                    val deleted =
                        withContext(Dispatchers.IO) {
                            runCatching { candidate.dir.deleteRecursively() }.getOrDefault(false)
                        }
                    if (deleted) {
                        dao.updateItemCachedOffline(candidate.itemId, false)
                    }
                    deleted
                }
            }
        }
}

internal data class CachedItemDirInfo(
    val itemId: String,
    val dir: File,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
)

internal fun sortQuotaEvictionCandidates(
    entries: List<CachedItemDirInfo>,
    protectedIds: Set<String>,
    archivedIds: Set<String>,
): List<CachedItemDirInfo> =
    entries
        .filter { it.itemId !in protectedIds }
        .sortedWith(
            compareBy<CachedItemDirInfo> { if (it.itemId in archivedIds) 0 else 1 }
                .thenBy { it.lastModifiedMs }
                .thenBy { it.itemId }
        )

internal fun scanCachedItemDirectories(itemsRoot: File): List<CachedItemDirInfo> {
    if (!itemsRoot.isDirectory) return emptyList()
    return itemsRoot.listFiles().orEmpty().mapNotNull(::measureCachedItemDirectory)
}

private fun measureCachedItemDirectory(child: File): CachedItemDirInfo? {
    if (!child.isDirectory) return null
    var total = 0L
    var latestMod = child.lastModified()
    for (file in child.walkTopDown()) {
        if (file.isFile) {
            total += file.length()
            latestMod = maxOf(latestMod, file.lastModified())
        }
    }
    return if (total > 0L) {
        CachedItemDirInfo(
            itemId = child.name,
            dir = child,
            sizeBytes = total,
            lastModifiedMs = latestMod,
        )
    } else {
        null
    }
}

internal fun resolveOfflineAudioUrl(hydrated: InboxItemRow?, latest: InboxItemRow): String? {
    val audioUrl = (hydrated?.audioUrl ?: latest.audioUrl)?.trim()?.takeIf { it.isNotBlank() }
    val isPodcastEpisode =
        (hydrated?.entryKind ?: latest.entryKind).equals(
            ENTRY_KIND_PODCAST_EPISODE,
            ignoreCase = true,
        )
    val podcastVideoUrl =
        (hydrated?.videoUrl ?: latest.videoUrl)?.trim()?.takeIf {
            isPodcastEpisode && it.isNotBlank()
        }
    return audioUrl
        ?: podcastVideoUrl
        ?: latest.url.takeIf {
            (latest.contentType.equals(CONTENT_TYPE_AUDIO, ignoreCase = true) ||
                latest.contentType.equals(CONTENT_TYPE_PODCAST, ignoreCase = true)) &&
                isDirectAudioUrl(it)
        }
}

internal fun collectExternalImageUrls(hydrated: InboxItemRow?, latest: InboxItemRow): List<String> {
    val htmlContent = hydrated?.contentHtml ?: latest.contentHtml
    val itemUrl = (hydrated?.url ?: latest.url).takeIf { it.isNotBlank() }
    val thumbUrl =
        (hydrated?.thumbnailUrl ?: latest.thumbnailUrl)?.trim()?.takeIf {
            it.isNotBlank() && !isNonThumbnailUrl(it)
        } ?: extractFirstImageUrlFromHtml(htmlContent, baseUrl = itemUrl)
    return buildList {
            if (!thumbUrl.isNullOrBlank()) add(thumbUrl)
            addAll(extractAllImageUrlsFromHtml(htmlContent, baseUrl = itemUrl))
        }
        .distinct()
        .take(MAX_OFFLINE_EXTERNAL_IMAGES)
}

internal fun isRequiredMediaCached(
    contentType: String,
    hasAudioUrl: Boolean,
    audioEnclosureCached: Boolean,
    cachedPrimaryMediaCount: Int,
): Boolean {
    val requiresAudio =
        hasAudioUrl || contentType == CONTENT_TYPE_AUDIO || contentType == CONTENT_TYPE_PODCAST
    val requiresDocumentOrVideo =
        !requiresAudio && (contentType == "pdf" || contentType == "paper" || contentType == "video")
    return when {
        requiresAudio -> audioEnclosureCached || cachedPrimaryMediaCount > 0
        requiresDocumentOrVideo -> cachedPrimaryMediaCount > 0
        else -> true
    }
}

private fun String?.nonBlankOr(fallback: String?): String? =
    this?.takeIf { it.isNotBlank() } ?: fallback

internal fun mergeHydratedItemDetail(local: InboxItemRow, detail: RemoteItemDto): InboxItemRow {
    val authoritativeDetail = detail.id.isNotBlank() && detail.id == local.id
    val mergedContentType =
        if (authoritativeDetail) {
            detail.contentType.ifBlank { local.contentType }
        } else {
            local.contentType
        }
    val isAudio =
        mergedContentType.equals(CONTENT_TYPE_AUDIO, ignoreCase = true) ||
            mergedContentType.equals(CONTENT_TYPE_PODCAST, ignoreCase = true)
    val hadAudio =
        local.contentType.equals(CONTENT_TYPE_AUDIO, ignoreCase = true) ||
            local.contentType.equals(CONTENT_TYPE_PODCAST, ignoreCase = true) ||
            !local.audioUrl.isNullOrBlank()
    val mergedAudioUrl =
        detail.audioUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: local.audioUrl.takeIf { !authoritativeDetail || isAudio }
    val mergedVideoUrl = detail.videoUrl?.trim()?.takeIf { it.isNotEmpty() } ?: local.videoUrl
    val hasMergedAudio = isAudio || !mergedAudioUrl.isNullOrBlank()
    val mergedDuration =
        detail.duration.nonBlankOr(if (hadAudio && !hasMergedAudio) null else local.duration)
    return local.copy(
        title = detail.title.ifBlank { local.title },
        author = detail.author.nonBlankOr(local.author),
        summary = detail.summary.nonBlankOr(local.summary)?.take(MAX_SQLITE_SUMMARY_CHARS),
        contentText =
            detail.contentText
                .nonBlankOr(local.contentText?.takeIf { it.isNotBlank() && it != local.summary })
                ?.take(MAX_SQLITE_TEXT_CHARS),
        contentHtml = detail.contentHtml.nonBlankOr(local.contentHtml)?.take(MAX_SQLITE_HTML_CHARS),
        contentType = mergedContentType,
        thumbnailMediaId = detail.thumbnailMediaId.nonBlankOr(local.thumbnailMediaId),
        duration = mergedDuration,
        thumbnailUrl = detail.thumbnailUrl.nonBlankOr(local.thumbnailUrl),
        audioUrl = mergedAudioUrl,
        videoUrl = mergedVideoUrl,
    )
}

internal fun collectEligibleMediaIds(
    remoteMedia: List<RemoteMediaDto>,
    thumbnailMediaId: String?,
): List<String> {
    val result = LinkedHashSet<String>()
    remoteMedia.forEach { media ->
        val sizeOk = media.fileSize == null || media.fileSize in 1..MAX_OFFLINE_MEDIA_BYTES
        if (media.id.isNotBlank() && sizeOk) {
            result.add(media.id)
        }
    }
    thumbnailMediaId?.trim()?.takeIf { it.isNotBlank() }?.let { result.add(it) }
    return result.toList()
}

internal fun diskCacheKey(mediaOrUrl: String): String =
    if (isHttpOrHttpsUrl(mediaOrUrl)) {
        val digest =
            MessageDigest.getInstance("SHA-256").digest(mediaOrUrl.toByteArray(Charsets.UTF_8))
        "url_" + digest.joinToString("") { "%02x".format(it) }
    } else {
        mediaOrUrl
    }

internal fun resolveCachedAudioFile(cacheDir: File?, itemId: String): File? =
    MediaStorageLayout(cacheDir).audioEnclosureFile(itemId)?.takeIf {
        it.isFile && it.length() > 0L
    }

private const val CONTENT_TYPE_AUDIO = "audio"
private const val CONTENT_TYPE_PODCAST = "podcast"
internal const val MAX_AUTO_DOWNLOAD_PER_FEED = 5
private const val LOCAL_PDF_LOOKUP_CHUNK_SIZE = 450
internal const val MAX_OFFLINE_MEDIA_BYTES = 50L * 1024L * 1024L
private const val MAX_OFFLINE_THUMBNAIL_BYTES = 10L * 1024L * 1024L
private const val MAX_OFFLINE_EXTERNAL_IMAGES = 16
internal const val DEFAULT_MAX_OFFLINE_CACHE_BYTES = 512L * 1024L * 1024L
private const val LOG_TAG = "OfflineCacheManager"
