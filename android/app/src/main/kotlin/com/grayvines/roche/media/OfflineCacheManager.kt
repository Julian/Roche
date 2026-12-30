package com.grayvines.roche.media

import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.extractArxivIdentifier
import com.grayvines.roche.core.extractEntryFetchError
import com.grayvines.roche.core.hasFullPaperReaderHtml
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.feeds.fetchAndCachePodcastChaptersIfNeeded
import com.grayvines.roche.data.isServerUnreachableFailure
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.DbWritePriority
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RemoteItemDto
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.sync.NetworkTierProvider
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal class OfflineCacheManager(
    private val dao: RocheDao,
    private val serverApi: RocheServerApi,
    private val settings: SettingsRepository,
    private val writeLock: DbWriteLock,
    private val publicWebFetcher: PublicWebFetcher = PublicWebFetcher(),
    cacheDir: File? = null,
    private val maxOfflineCacheBytes: Long = DEFAULT_MAX_OFFLINE_CACHE_BYTES,
    private val isServerReachable: (String) -> Boolean = { true },
    private val onServerTransportFailure: () -> Unit = {},
    private val networkTierProvider: NetworkTierProvider = NetworkTierProvider { NetworkTier.WIFI },
    clockMs: () -> Long = ::defaultOfflineMonotonicClockMs,
    diskUsageScanner: (File) -> List<CachedItemDirInfo> = ::scanCachedItemDirectories,
) {
    private val layout = MediaStorageLayout(cacheDir)
    internal val autoDownloadBackoff = OfflineDownloadBackoffTracker(clockMs = clockMs)
    private val diskUsageTracker =
        OfflineDiskUsageTracker(layout = layout, scanner = diskUsageScanner)
    private val mediaDownloader =
        OfflineMediaDownloader(
            serverApi = serverApi,
            publicWebFetcher = publicWebFetcher,
            layout = layout,
            canUseServer = ::canUseServer,
            onServerTransportFailure = onServerTransportFailure,
            evictItemFiles = ::evictCachedItemFilesLocked,
        )
    private val activeFlights = ConcurrentHashMap<String, DownloadFlight>()
    private val itemEpochs = ConcurrentHashMap<String, AtomicLong>()
    private val itemLocks = KeyedMutexMap()
    private val chapterHydrationLocks = KeyedMutexMap()
    private val quotaMutex = Mutex()
    private val _inFlightEntryIds = MutableStateFlow<Set<String>>(emptySet())
    internal val inFlightEntryIds: StateFlow<Set<String>> = _inFlightEntryIds.asStateFlow()

    private class DownloadFlight(
        val cancelJob: CompletableJob,
        val writePriority: DbWritePriority,
    ) {
        val result = CompletableDeferred<Boolean>()
    }

    private fun nextItemEpoch(itemId: String): Long =
        itemEpochs.computeIfAbsent(itemId) { AtomicLong(0L) }.incrementAndGet()

    private fun currentItemEpoch(itemId: String): Long = itemEpochs[itemId]?.get() ?: 0L

    private fun publishInFlightIds() {
        _inFlightEntryIds.value = activeFlights.keys.toSet()
    }

    internal suspend fun setOfflineCacheState(
        itemId: String,
        enabled: Boolean,
        writePriority: DbWritePriority = DbWritePriority.INTERACTIVE,
    ): Boolean {
        autoDownloadBackoff.clear(itemId)
        return if (!enabled) {
            disableOfflineCache(itemId, writePriority)
        } else {
            enableOfflineCacheInternal(
                itemId = itemId,
                enforceQuotaAfter = true,
                writePriority = writePriority,
            )
        }
    }

    private suspend fun enableOfflineCacheInternal(
        itemId: String,
        enforceQuotaAfter: Boolean,
        writePriority: DbWritePriority,
    ): Boolean {
        val cancelJob = Job(currentCoroutineContext()[Job])
        val candidate = DownloadFlight(cancelJob, writePriority)
        val existing = activeFlights.putIfAbsent(itemId, candidate)
        if (existing != null) {
            cancelJob.cancel()
            return existing.result.await()
        }
        nextItemEpoch(itemId)
        publishInFlightIds()
        return executeDownloadFlight(
            itemId = itemId,
            flight = candidate,
            enforceQuotaAfter = enforceQuotaAfter,
        )
    }

    private suspend fun disableOfflineCache(
        itemId: String,
        writePriority: DbWritePriority,
    ): Boolean {
        nextItemEpoch(itemId)
        val removed = activeFlights.remove(itemId)
        removed?.cancelJob?.cancel()
        publishInFlightIds()
        itemLocks.withKeyLock(itemId) {
            if (activeFlights[itemId] == null) {
                writeLock.withLock(writePriority) { dao.updateItemCachedOffline(itemId, false) }
                withContext(NonCancellable) { evictCachedItemFilesLocked(itemId) }
            }
        }
        return false
    }

    private suspend fun executeDownloadFlight(
        itemId: String,
        flight: DownloadFlight,
        enforceQuotaAfter: Boolean,
    ): Boolean {
        var outcome = false
        var failure: Throwable? = null
        try {
            val result = runFlightLocked(itemId, flight)
            outcome = result.getOrDefault(false)
            failure = result.exceptionOrNull()
            if (outcome && enforceQuotaAfter) {
                // Run quota eviction strictly after releasing itemLocks[itemId] and outside
                // flight.cancelJob so global lock order stays acyclic:
                // quotaMutex -> itemLocks[*] -> writeLock.
                enforceOfflineDiskQuotaBestEffort(protectedItemId = itemId)
            }
        } finally {
            completeFlight(itemId, flight, outcome, failure)
        }
        failure?.let { throw it }
        return outcome
    }

    private suspend fun runFlightLocked(itemId: String, flight: DownloadFlight): Result<Boolean> =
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

    private fun completeFlight(
        itemId: String,
        flight: DownloadFlight,
        outcome: Boolean,
        failure: Throwable?,
    ) {
        flight.cancelJob.complete()
        activeFlights.remove(itemId, flight)
        publishInFlightIds()
        if (failure != null) {
            flight.result.completeExceptionally(failure)
        } else {
            flight.result.complete(outcome)
        }
    }

    private suspend fun enforceOfflineDiskQuotaBestEffort(protectedItemId: String?) {
        runSuspendCatching { enforceOfflineDiskQuota(protectedItemId = protectedItemId) }
            .onFailure { err ->
                RocheLog.warn(LOG_TAG, "Failed to enforce offline cache quota", err)
            }
    }

    private fun canUseServer(serverUrl: String, token: String): Boolean =
        serverUrl.isNotBlank() && token.isNotBlank() && isServerReachable(serverUrl)

    internal suspend fun hydrateItemForReader(itemId: String) {
        val existing = dao.getItemById(itemId) ?: return
        if (needsReaderHtmlHydration(existing)) {
            hydrateItemDetailFromServerForReader(itemId)
            hydrateReaderHtmlOnDeviceIfNeeded(dao, writeLock, publicWebFetcher, itemId)
        }
        hydratePodcastChaptersIfNeeded(itemId)
    }

    internal suspend fun hydratePodcastChaptersIfNeeded(itemId: String): Boolean =
        chapterHydrationLocks.withKeyLock(itemId) {
            hydratePodcastChaptersForItem(
                dao = dao,
                writeLock = writeLock,
                publicWebFetcher = publicWebFetcher,
                settings = settings,
                networkTierProvider = networkTierProvider,
                itemId = itemId,
            )
        }

    private suspend fun hydrateItemDetailFromServerForReader(itemId: String) {
        val currentSettings = settings.settings.first()
        val serverUrl = currentSettings.serverUrl
        val token = currentSettings.bearerToken
        if (!canUseServer(serverUrl, token)) return
        runSuspendCatching {
            val detail = serverApi.fetchItemDetail(serverUrl, token, itemId)
            writeLock.withWriteTx(dao, DbWritePriority.INTERACTIVE) {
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
            throwOnFetchFailure = true,
            afterPersistInTx = afterPersistInTx,
            writePriority = DbWritePriority.INTERACTIVE,
        )
    }

    private fun isFlightActive(itemId: String, flight: DownloadFlight): Boolean =
        activeFlights[itemId] === flight

    private suspend fun populateOfflineCache(itemId: String, flight: DownloadFlight): Boolean {
        val initialItem = dao.getItemById(itemId) ?: return false
        var committed = false
        try {
            committed = populateOfflineCacheLocked(itemId, initialItem, flight)
            return committed
        } finally {
            if (!committed) {
                withContext(NonCancellable) { abortOfflineCacheAttempt(itemId, flight) }
            }
        }
    }

    private suspend fun populateOfflineCacheLocked(
        itemId: String,
        initialItem: InboxItemRow,
        flight: DownloadFlight,
    ): Boolean {
        val currentSettings = settings.settings.first()
        val serverUrl = currentSettings.serverUrl
        val token = currentSettings.bearerToken
        val (hydrated, latest) =
            hydrateForOfflineCache(serverUrl, token, itemId, initialItem, flight)
        if (!isFlightActive(itemId, flight) || latest == null) return false
        val audioUrl = resolveOfflineAudioUrl(hydrated, latest)
        val audioEnclosureCached =
            !audioUrl.isNullOrBlank() && cacheAudioEnclosure(itemId, audioUrl, flight)
        val cachedPrimaryMediaCount =
            mediaDownloader.cacheItemMediaBestEffort(
                serverUrl = serverUrl,
                token = token,
                itemId = itemId,
                thumbnailMediaId = hydrated?.thumbnailMediaId ?: latest.thumbnailMediaId,
                externalImageUrls = collectExternalImageUrls(hydrated, latest),
                isFlightActive = { isFlightActive(itemId, flight) },
                shouldEvictOnCancel = {
                    val current = activeFlights[itemId]
                    current == null || current === flight
                },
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
        initialItem: InboxItemRow,
        flight: DownloadFlight,
    ): Pair<InboxItemRow?, InboxItemRow?> {
        val needsServerDetail =
            canUseServer(serverUrl, token) && needsServerDetailHydrationForOfflineCache(initialItem)
        val serverHydrated =
            if (needsServerDetail) {
                hydrateItemDetailBestEffort(serverUrl, token, itemId, flight)
            } else {
                null
            }
        val latestAfterServer = if (needsServerDetail) dao.getItemById(itemId) else initialItem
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
                    writePriority = flight.writePriority,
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
                writeLock.withLock(flight.writePriority) {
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
        if (committed) {
            diskUsageTracker.refreshItem(itemId)
        }
        return committed
    }

    private suspend fun abortOfflineCacheAttempt(itemId: String, flight: DownloadFlight) {
        val current = activeFlights[itemId]
        if (current == null || current === flight) {
            writeLock.withLock(flight.writePriority) { dao.updateItemCachedOffline(itemId, false) }
            evictCachedItemFilesLocked(itemId)
        }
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
        val eligibleIds = candidateIds.filterNot(autoDownloadBackoff::isInCooldown)
        if (eligibleIds.isEmpty()) return
        downloadAutoBatchWithQuota(eligibleIds)
    }

    private suspend fun downloadAutoBatchWithQuota(eligibleIds: List<String>) {
        val semaphore = Semaphore(MAX_CONCURRENT_AUTO_DOWNLOADS)
        val lastDownloadedId = AtomicReference<String?>(null)
        val batchDownloadedBytes = AtomicLong(0L)
        try {
            coroutineScope {
                for (itemId in eligibleIds) {
                    launch {
                        semaphore.withPermit {
                            runAutoBatchItemIfWithinBudget(
                                itemId = itemId,
                                batchDownloadedBytes = batchDownloadedBytes,
                                lastDownloadedId = lastDownloadedId,
                            )
                        }
                    }
                }
            }
        } finally {
            val downloaded = lastDownloadedId.get()
            if (downloaded != null) {
                withContext(NonCancellable) {
                    enforceOfflineDiskQuotaBestEffort(protectedItemId = downloaded)
                }
            }
        }
    }

    private suspend fun runAutoBatchItemIfWithinBudget(
        itemId: String,
        batchDownloadedBytes: AtomicLong,
        lastDownloadedId: AtomicReference<String?>,
    ) {
        if (networkTierProvider.currentNetworkTier() != NetworkTier.WIFI) return
        if (maxOfflineCacheBytes > 0L && batchDownloadedBytes.get() >= maxOfflineCacheBytes) return
        if (downloadSingleAutoEpisode(itemId)) {
            lastDownloadedId.set(itemId)
            val trackedTotal = diskUsageTracker.totalCachedBytes()
            val cumulativeBytes =
                batchDownloadedBytes.addAndGet(diskUsageTracker.cachedBytesForItem(itemId))
            maybeEnforceMidBatchQuota(itemId, cumulativeBytes, trackedTotal)
        }
    }

    private suspend fun maybeEnforceMidBatchQuota(
        itemId: String,
        cumulativeBytes: Long,
        trackedTotal: Long?,
    ) {
        if (maxOfflineCacheBytes <= 0L) return
        val overshootCap = computeMidBatchOvershootCap(maxOfflineCacheBytes)
        if (
            cumulativeBytes < maxOfflineCacheBytes &&
                trackedTotal != null &&
                trackedTotal > overshootCap
        ) {
            enforceOfflineDiskQuotaBestEffort(protectedItemId = itemId)
        }
    }

    private suspend fun downloadSingleAutoEpisode(itemId: String): Boolean {
        if (networkTierProvider.currentNetworkTier() != NetworkTier.WIFI) return false
        val succeeded = runSuspendCatching {
            enableOfflineCacheInternal(
                itemId = itemId,
                enforceQuotaAfter = false,
                writePriority = DbWritePriority.BACKGROUND,
            )
        }
            .getOrDefault(false)
        if (succeeded) {
            autoDownloadBackoff.clear(itemId)
        } else {
            autoDownloadBackoff.recordFailure(itemId)
        }
        return succeeded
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
        applyHydratedDetail(itemId, detail, flight.writePriority)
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
        writePriority: DbWritePriority,
    ): InboxItemRow? =
        writeLock.withWriteTx(dao, writePriority) {
            dao.getItemById(itemId)?.let { current ->
                val hydrated = mergeHydratedItemDetail(current, detail)
                dao.upsertItem(hydrated, markDirty = false)
                attachNonTombstonedTags(dao = dao, itemId = itemId, tagNames = detail.tagNames)
                hydrated
            }
        }

    internal fun isInFlight(itemId: String): Boolean = activeFlights.containsKey(itemId)

    /**
     * Serializes an external offline file write (such as saving a shared local PDF) with
     * [evictFilesIfEpochUnchanged] and quota eviction under [itemLocks], advancing the item's cache
     * epoch so any previously scheduled deferred eviction skips the newly written files.
     */
    internal suspend fun withItemFileWrite(
        itemId: String,
        block: suspend () -> Boolean,
    ): Boolean {
        nextItemEpoch(itemId)
        return itemLocks.withKeyLock(itemId) {
            nextItemEpoch(itemId)
            val written = block()
            if (written) {
                diskUsageTracker.refreshItem(itemId)
            }
            written
        }
    }

    /**
     * Synchronously invalidates any pre-existing in-flight download and returns an epoch token so a
     * deferred background file eviction can skip deleting files if the user re-downloads or
     * re-caches [itemId] before the background coroutine runs.
     */
    internal fun prepareDeferredEviction(itemId: String): Long {
        val epoch = nextItemEpoch(itemId)
        val removed = activeFlights.remove(itemId)
        removed?.cancelJob?.cancel()
        publishInFlightIds()
        return epoch
    }

    internal suspend fun evictFilesIfEpochUnchanged(itemId: String, expectedEpoch: Long) {
        itemLocks.withKeyLock(itemId) {
            val epochMatches = currentItemEpoch(itemId) == expectedEpoch
            if (
                epochMatches &&
                    activeFlights[itemId] == null &&
                    dao.getItemStateById(itemId)?.isCachedOffline != true
            ) {
                evictCachedItemFilesLocked(itemId)
            }
        }
    }

    internal suspend fun evictCachedItemFiles(itemId: String) {
        nextItemEpoch(itemId)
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
        diskUsageTracker.recordEvicted(itemId)
    }

    internal suspend fun notifyItemFilesChanged(itemId: String) {
        itemLocks.withKeyLock(itemId) { diskUsageTracker.refreshItem(itemId) }
    }

    internal suspend fun cachedBytesByEntryId(): Map<String, Long> =
        diskUsageTracker.cachedBytesByEntryId()

    internal suspend fun enforceOfflineDiskQuota(protectedItemId: String? = null) {
        if (layout.itemsDir == null || maxOfflineCacheBytes <= 0L) return
        quotaMutex.withLock {
            val entries = diskUsageTracker.snapshotEntries()
            val totalBytes = entries.sumOf { it.sizeBytes }
            if (totalBytes > maxOfflineCacheBytes) {
                val cachedIds = entries.map { it.itemId }
                val archivedIds = loadArchivedEntryIds(dao, cachedIds)
                val localPdfIds = loadLocalPdfEntryIds(dao, cachedIds)
                val protectedIds = activeFlights.keys + localPdfIds + listOfNotNull(protectedItemId)
                val candidates = sortQuotaEvictionCandidates(entries, protectedIds, archivedIds)
                evictCandidatesUntilUnderQuota(candidates, totalBytes)
            }
        }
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
            if (activeFlights.containsKey(candidate.itemId)) {
                false
            } else {
                withContext(NonCancellable) {
                    val removed =
                        withContext(Dispatchers.IO) {
                            runCatching { candidate.dir.deleteRecursively() }.getOrDefault(false)
                        }
                    if (removed) {
                        diskUsageTracker.recordEvicted(candidate.itemId)
                        writeLock.withBackgroundLock {
                            dao.updateItemCachedOffline(candidate.itemId, false)
                        }
                    }
                    removed
                }
            }
        }
}

private const val MAX_CONCURRENT_AUTO_DOWNLOADS = 3
private const val LOG_TAG = "OfflineCacheManager"

internal fun needsReaderHtmlHydration(item: InboxItemRow): Boolean =
    item.contentHtml.isNullOrBlank() ||
        extractArxivIdentifier(item.url) != null &&
            !hasFullPaperReaderHtml(item.contentHtml, item.summary)

internal suspend fun hydrateReaderHtmlOnDeviceIfNeeded(
    dao: RocheDao,
    writeLock: DbWriteLock,
    publicWebFetcher: PublicWebFetcher,
    itemId: String,
) {
    val afterServer = dao.getItemById(itemId) ?: return
    val hasRecordedError = extractEntryFetchError(afterServer.metadataJson) != null
    if (!hasRecordedError && needsReaderHtmlHydration(afterServer)) {
        hydrateReaderArticleOrArxivOnDevice(
            dao = dao,
            writeLock = writeLock,
            publicWebFetcher = publicWebFetcher,
            item = afterServer,
            writePriority = DbWritePriority.INTERACTIVE,
        )
    }
}

internal suspend fun hydratePodcastChaptersForItem(
    dao: RocheDao,
    writeLock: DbWriteLock,
    publicWebFetcher: PublicWebFetcher,
    settings: SettingsRepository,
    networkTierProvider: NetworkTierProvider,
    itemId: String,
): Boolean {
    val nodeId = settings.currentLocalPeerId()
    return runSuspendCatching {
            fetchAndCachePodcastChaptersIfNeeded(
                dao = dao,
                writeLock = writeLock,
                publicWebFetcher = publicWebFetcher,
                entryId = itemId,
                nodeId = nodeId,
                writePriority = DbWritePriority.INTERACTIVE,
                isOffline = { networkTierProvider.currentNetworkTier() == NetworkTier.OFFLINE },
            )
        }
        .getOrDefault(false)
}
