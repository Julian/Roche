package com.grayvines.roche.media

import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.extractArxivIdentifier
import com.grayvines.roche.core.extractEntryFetchError
import com.grayvines.roche.core.hasFullPaperReaderHtml
import com.grayvines.roche.core.isLocalDocumentUrl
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
import com.grayvines.roche.data.remote.StreamToFileResult
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.sync.NetworkTierProvider
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.StateFlow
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
    cacheDir: File? = null,
    private val maxOfflineCacheBytes: Long = DEFAULT_MAX_OFFLINE_CACHE_BYTES,
    private val isServerReachable: (String) -> Boolean = { true },
    private val onServerTransportFailure: () -> Unit = {},
    private val networkTierProvider: NetworkTierProvider = NetworkTierProvider { NetworkTier.WIFI },
    clockMs: () -> Long = ::defaultOfflineMonotonicClockMs,
    diskUsageScanner: (File) -> List<CachedItemDirInfo> = ::scanCachedItemDirectories,
    private val activeAudioEntryIdProvider: () -> String? = { null },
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
    private val autoDownloadRunner =
        OfflineAutoDownloadRunner(
            dao = dao,
            networkTierProvider = networkTierProvider,
            autoDownloadBackoff = autoDownloadBackoff,
            diskUsageTracker = diskUsageTracker,
            maxOfflineCacheBytes = maxOfflineCacheBytes,
            downloadEpisode = { itemId ->
                enableOfflineCacheInternal(
                        itemId = itemId,
                        enforceQuotaAfter = false,
                        writePriority = DbWritePriority.BACKGROUND,
                    )
                    .isCached
            },
            enforceQuota = { protectedItemId ->
                enforceOfflineDiskQuotaBestEffort(protectedItemId = protectedItemId)
            },
        )
    private val flightRegistry = OfflineDownloadFlightRegistry()
    private val itemLocks = KeyedMutexMap()
    private val chapterHydrationLocks = KeyedMutexMap()
    private val quotaMutex = Mutex()
    internal val inFlightEntryIds: StateFlow<Set<String>> = flightRegistry.inFlightEntryIds
    internal val downloadProgressByEntryId: StateFlow<Map<String, OfflineDownloadProgress>> =
        flightRegistry.downloadProgressByEntryId

    internal suspend fun setOfflineCacheState(
        itemId: String,
        enabled: Boolean,
        writePriority: DbWritePriority = DbWritePriority.INTERACTIVE,
    ): Boolean =
        setOfflineCacheStateDetailed(
                itemId = itemId,
                enabled = enabled,
                writePriority = writePriority,
            )
            .isCached

    internal suspend fun setOfflineCacheStateDetailed(
        itemId: String,
        enabled: Boolean,
        writePriority: DbWritePriority = DbWritePriority.INTERACTIVE,
    ): OfflineCacheResult {
        autoDownloadBackoff.clear(itemId)
        return if (!enabled) {
            val hadActive = disableOfflineCache(itemId, writePriority)
            OfflineCacheResult(isCached = false, wasCancelled = hadActive)
        } else {
            enableOfflineCacheInternal(
                itemId = itemId,
                enforceQuotaAfter = true,
                writePriority = writePriority,
            )
        }
    }

    /**
     * Cancels an active uncommitted download for [itemId] and cleans up partial files without
     * affecting an already-completed offline download. Returns `true` only when an active download
     * was cancelled.
     */
    internal suspend fun cancelInFlightDownload(itemId: String): Boolean {
        autoDownloadBackoff.clear(itemId)
        val (cancelled, _) = flightRegistry.cancelActive(itemId, advanceEpoch = false)
        if (!cancelled) return false
        itemLocks.withKeyLock(itemId) {
            if (
                !flightRegistry.isInFlight(itemId) &&
                    dao.getItemStateById(itemId)?.isCachedOffline != true
            ) {
                withContext(NonCancellable) { evictCachedItemFilesLocked(itemId) }
            }
        }
        return true
    }

    private suspend fun enableOfflineCacheInternal(
        itemId: String,
        enforceQuotaAfter: Boolean,
        writePriority: DbWritePriority,
    ): OfflineCacheResult {
        while (true) {
            val cancelJob = Job(currentCoroutineContext()[Job])
            val candidate = DownloadFlight(cancelJob, writePriority)
            val existing = flightRegistry.tryStart(itemId, candidate)
            if (existing == null) {
                return executeDownloadFlight(
                    itemId = itemId,
                    flight = candidate,
                    enforceQuotaAfter = enforceQuotaAfter,
                )
            }
            cancelJob.cancel()
            val joined = existing.result.await()
            val canRetryAfterCallerAbort =
                joined.wasCancelled &&
                    !existing.explicitlyCancelled &&
                    currentCoroutineContext().isActive
            if (!canRetryAfterCallerAbort) {
                return joined
            }
        }
    }

    private suspend fun disableOfflineCache(
        itemId: String,
        writePriority: DbWritePriority,
    ): Boolean {
        val (cancelledActive, _) = flightRegistry.cancelActive(itemId, advanceEpoch = true)
        itemLocks.withKeyLock(itemId) {
            if (!flightRegistry.isInFlight(itemId)) {
                writeLock.withLock(writePriority) { dao.updateItemCachedOffline(itemId, false) }
                withContext(NonCancellable) { evictCachedItemFilesLocked(itemId) }
            }
        }
        return cancelledActive
    }

    private suspend fun executeDownloadFlight(
        itemId: String,
        flight: DownloadFlight,
        enforceQuotaAfter: Boolean,
    ): OfflineCacheResult {
        var outcome = OfflineCacheResult(isCached = false)
        var failure: Throwable? = null
        try {
            val result = runFlightLocked(itemId, flight)
            outcome = result.getOrDefault(OfflineCacheResult(isCached = false))
            failure = result.exceptionOrNull()
            if (outcome.isCached && enforceQuotaAfter) {
                // Run quota eviction strictly after releasing itemLocks[itemId] and outside
                // flight.cancelJob so global lock order stays acyclic:
                // quotaMutex -> itemLocks[*] -> writeLock.
                enforceOfflineDiskQuotaBestEffort(protectedItemId = itemId)
            }
        } catch (ce: CancellationException) {
            if (flight.isCommitted) {
                outcome = OfflineCacheResult(isCached = true)
            } else if (!outcome.isCached) {
                flight.wasCancelled = true
                outcome = OfflineCacheResult(isCached = false, wasCancelled = true)
            }
            throw ce
        } finally {
            completeFlight(itemId, flight, outcome, failure)
        }
        failure?.let { throw it }
        return outcome
    }

    private suspend fun runFlightLocked(
        itemId: String,
        flight: DownloadFlight,
    ): Result<OfflineCacheResult> =
        try {
            runSuspendCatching {
                withContext(flight.cancelJob) {
                    itemLocks.withKeyLock(itemId) { populateUnderItemLock(itemId, flight) }
                }
            }
        } catch (ce: CancellationException) {
            if (currentCoroutineContext().isActive && flight.cancelJob.isCancelled) {
                Result.success(OfflineCacheResult(isCached = false, wasCancelled = true))
            } else {
                throw ce
            }
        }

    private suspend fun populateUnderItemLock(
        itemId: String,
        flight: DownloadFlight,
    ): OfflineCacheResult =
        try {
            if (!flightRegistry.isActive(itemId, flight)) {
                OfflineCacheResult(isCached = false, wasCancelled = flight.wasCancelled)
            } else {
                val cached = populateOfflineCache(itemId = itemId, flight = flight)
                OfflineCacheResult(
                    isCached = cached,
                    wasCancelled = flight.wasCancelled,
                    failureReason = if (cached) null else flight.failureReason,
                )
            }
        } finally {
            flightRegistry.detachIfSame(itemId, flight)
        }

    private fun completeFlight(
        itemId: String,
        flight: DownloadFlight,
        outcome: OfflineCacheResult,
        failure: Throwable?,
    ) {
        flight.cancelJob.complete()
        flightRegistry.detachIfSame(itemId, flight)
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

    private suspend fun populateOfflineCache(itemId: String, flight: DownloadFlight): Boolean {
        val initialItem = dao.getItemById(itemId) ?: return false
        var committed = false
        try {
            committed = populateOfflineCacheLocked(itemId, initialItem, flight)
            return committed
        } finally {
            if (!committed && !flight.isCommitted) {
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
        if (!flightRegistry.isActive(itemId, flight) || latest == null) return false
        val audioUrl = resolveOfflineAudioUrl(hydrated, latest)
        val normalizedType = (hydrated?.contentType ?: latest.contentType).lowercase(Locale.ROOT)
        recordMissingAudioUrlIfNeeded(itemId, normalizedType, audioUrl, flight)
        val audioEnclosureCached =
            !audioUrl.isNullOrBlank() && cacheAudioEnclosure(itemId, audioUrl, flight)
        val cachedPrimaryMediaCount =
            cacheServerAndExternalMedia(
                mediaDownloader = mediaDownloader,
                flightRegistry = flightRegistry,
                serverUrl = serverUrl,
                token = token,
                itemId = itemId,
                hydrated = hydrated,
                latest = latest,
                audioUrl = audioUrl,
                flight = flight,
            )
        val mediaReady =
            evaluateOfflinePrimaryMediaReady(
                layout = layout,
                publicWebFetcher = publicWebFetcher,
                flightRegistry = flightRegistry,
                itemId = itemId,
                targetItem = hydrated ?: latest,
                normalizedType = normalizedType,
                hasAudioUrl = !audioUrl.isNullOrBlank(),
                audioEnclosureCached = audioEnclosureCached,
                cachedPrimaryMediaCount = cachedPrimaryMediaCount,
                flight = flight,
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
        if (!flightRegistry.isActive(itemId, flight) || latestAfterServer == null) {
            return serverHydrated to latestAfterServer
        }
        val onDeviceHydrated =
            if (latestAfterServer.contentHtml.isNullOrBlank()) {
                hydrateArticleHtmlOnDevice(
                    dao = dao,
                    writeLock = writeLock,
                    publicWebFetcher = publicWebFetcher,
                    item = latestAfterServer,
                    shouldPersist = { flightRegistry.isActive(itemId, flight) },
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
        if (!mediaReady || !flightRegistry.isActive(itemId, flight)) return false
        var committed = false
        try {
            committed =
                writeLock.withLock(flight.writePriority) {
                    if (
                        dao.getItemById(itemId) != null &&
                            flightRegistry.markCommitted(itemId, flight)
                    ) {
                        withContext(NonCancellable) { dao.updateItemCachedOffline(itemId, true) }
                        true
                    } else {
                        false
                    }
                }
        } finally {
            if (committed || flight.isCommitted) {
                withContext(NonCancellable) { diskUsageTracker.refreshItem(itemId) }
            }
        }
        return committed
    }

    private suspend fun abortOfflineCacheAttempt(itemId: String, flight: DownloadFlight) {
        if (flightRegistry.hasNoOtherActiveFlight(itemId, flight)) {
            writeLock.withLock(flight.writePriority) { dao.updateItemCachedOffline(itemId, false) }
            evictCachedItemFilesLocked(itemId)
        }
    }

    internal suspend fun autoDownloadNewEpisodes() {
        autoDownloadRunner.run()
    }

    private suspend fun cacheAudioEnclosure(
        itemId: String,
        audioUrl: String,
        flight: DownloadFlight,
    ): Boolean {
        if (!flightRegistry.isActive(itemId, flight)) return false
        val targetFile =
            withContext(Dispatchers.IO) {
                layout.audioEnclosureFile(itemId, createParent = true)
            }
        if (targetFile == null) {
            flight.failureReason = "storage error"
            RocheLog.warn(LOG_TAG, "Cannot cache audio item $itemId: unavailable storage target")
            return false
        }
        withContext(Dispatchers.IO) { sweepOrphanedPartFiles(targetFile) }
        val streamResult =
            publicWebFetcher.streamBinaryToFileDetailed(
                fileUrl = audioUrl,
                targetFile = targetFile,
                onProgress = { bytes, total ->
                    flightRegistry.updateProgress(itemId, flight, bytes, total)
                },
                rejectMarkupPayload = true,
            )
        if (streamResult is StreamToFileResult.Failure) {
            val formatted = formatStreamFailureReason(streamResult)
            flight.failureReason = formatted
            RocheLog.warn(
                LOG_TAG,
                "Failed to cache audio enclosure for $itemId ($formatted): " +
                    "reason=${streamResult.reason} status=${streamResult.httpStatusCode}",
            )
        }
        val streamed = streamResult is StreamToFileResult.Success
        val valid =
            streamed &&
                flightRegistry.isActive(itemId, flight) &&
                withContext(Dispatchers.IO) { targetFile.isFile && targetFile.length() > 0L }
        if (!valid && flightRegistry.hasNoOtherActiveFlight(itemId, flight)) {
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
        if (!flightRegistry.isActive(itemId, flight)) return null
        val detail = serverApi.fetchItemDetail(serverUrl, token, itemId)
        if (!flightRegistry.isActive(itemId, flight)) return null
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

    internal fun isInFlight(itemId: String): Boolean = flightRegistry.isInFlight(itemId)

    /**
     * Serializes an external offline file write (such as saving a shared local PDF) with
     * [evictFilesIfEpochUnchanged] and quota eviction under [itemLocks], advancing the item's cache
     * epoch so any previously scheduled deferred eviction skips the newly written files.
     */
    internal suspend fun withItemFileWrite(
        itemId: String,
        block: suspend () -> Boolean,
    ): Boolean {
        flightRegistry.nextEpoch(itemId)
        return itemLocks.withKeyLock(itemId) {
            flightRegistry.nextEpoch(itemId)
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
    internal fun prepareDeferredEviction(itemId: String): Long =
        flightRegistry.cancelActive(itemId, advanceEpoch = true).second

    internal suspend fun evictFilesIfEpochUnchanged(itemId: String, expectedEpoch: Long) {
        itemLocks.withKeyLock(itemId) {
            val epochMatches = flightRegistry.currentEpoch(itemId) == expectedEpoch
            if (
                epochMatches &&
                    !flightRegistry.isInFlight(itemId) &&
                    dao.getItemStateById(itemId)?.isCachedOffline != true
            ) {
                evictCachedItemFilesLocked(itemId)
            }
        }
    }

    internal suspend fun evictCachedItemFiles(itemId: String) {
        flightRegistry.cancelActive(itemId, advanceEpoch = true)
        itemLocks.withKeyLock(itemId) {
            if (!flightRegistry.isInFlight(itemId)) {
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
                val localDocumentIds = loadLocalDocumentEntryIds(dao, cachedIds)
                val protectedIds =
                    flightRegistry.activeEntryIdsSnapshot() +
                        localDocumentIds +
                        listOfNotNull(protectedItemId, currentActiveAudioEntryId())
                val candidates = sortQuotaEvictionCandidates(entries, protectedIds, archivedIds)
                evictCandidatesUntilUnderQuota(candidates, totalBytes)
            }
        }
    }

    private fun currentActiveAudioEntryId(): String? =
        activeAudioEntryIdProvider()?.trim()?.takeIf { it.isNotEmpty() }

    private fun isActiveAudioEntry(itemId: String): Boolean = currentActiveAudioEntryId() == itemId

    private suspend fun evictCandidatesUntilUnderQuota(
        candidates: List<CachedItemDirInfo>,
        initialBytes: Long,
    ) {
        var remainingBytes = initialBytes
        for (candidate in candidates) {
            if (remainingBytes <= maxOfflineCacheBytes) break
            if (
                !flightRegistry.isInFlight(candidate.itemId) &&
                    !isActiveAudioEntry(candidate.itemId) &&
                    evictSingleQuotaCandidate(candidate)
            ) {
                remainingBytes = (remainingBytes - candidate.sizeBytes).coerceAtLeast(0L)
            }
        }
    }

    private suspend fun evictSingleQuotaCandidate(candidate: CachedItemDirInfo): Boolean =
        itemLocks.withKeyLock(candidate.itemId) {
            if (
                flightRegistry.isInFlight(candidate.itemId) || isActiveAudioEntry(candidate.itemId)
            ) {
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

private const val LOG_TAG = "OfflineCacheManager"

internal fun recordMissingAudioUrlIfNeeded(
    itemId: String,
    normalizedType: String,
    audioUrl: String?,
    flight: DownloadFlight,
) {
    val isAudioType = normalizedType == CONTENT_TYPE_AUDIO || normalizedType == CONTENT_TYPE_PODCAST
    if (audioUrl.isNullOrBlank() && isAudioType) {
        flight.failureReason = "no audio URL"
        RocheLog.warn(LOG_TAG, "Cannot cache audio item $itemId: missing audio URL")
    }
}

@Suppress("LongParameterList")
internal suspend fun cacheServerAndExternalMedia(
    mediaDownloader: OfflineMediaDownloader,
    flightRegistry: OfflineDownloadFlightRegistry,
    serverUrl: String,
    token: String,
    itemId: String,
    hydrated: InboxItemRow?,
    latest: InboxItemRow,
    audioUrl: String?,
    flight: DownloadFlight,
): Int {
    val progressListener =
        if (audioUrl.isNullOrBlank()) {
            { bytes: Long, total: Long? ->
                flightRegistry.updateProgress(itemId, flight, bytes, total)
            }
        } else {
            null
        }
    return mediaDownloader.cacheItemMediaBestEffort(
        serverUrl = serverUrl,
        token = token,
        itemId = itemId,
        thumbnailMediaId = hydrated?.thumbnailMediaId ?: latest.thumbnailMediaId,
        externalImageUrls = collectExternalImageUrls(hydrated, latest),
        isFlightActive = { flightRegistry.isActive(itemId, flight) },
        shouldEvictOnCancel = { flightRegistry.hasNoOtherActiveFlight(itemId, flight) },
        onPrimaryMediaProgress = progressListener,
    )
}

@Suppress("LongParameterList")
internal suspend fun evaluateOfflinePrimaryMediaReady(
    layout: MediaStorageLayout,
    publicWebFetcher: PublicWebFetcher,
    flightRegistry: OfflineDownloadFlightRegistry,
    itemId: String,
    targetItem: InboxItemRow,
    normalizedType: String,
    hasAudioUrl: Boolean,
    audioEnclosureCached: Boolean,
    cachedPrimaryMediaCount: Int,
    flight: DownloadFlight,
): Boolean {
    val isEpub = normalizedType == CONTENT_TYPE_EPUB
    val existingEpubCached =
        isEpub && withContext(Dispatchers.IO) { hasCachedEpubFileForEntry(layout, itemId) }
    val needsDirectFallback = if (isEpub) !existingEpubCached else cachedPrimaryMediaCount == 0
    val directDocCached =
        needsDirectFallback &&
            cacheDirectDocumentFallbackIfNeeded(
                layout = layout,
                publicWebFetcher = publicWebFetcher,
                flightRegistry = flightRegistry,
                itemId = itemId,
                targetItem = targetItem,
                normalizedType = normalizedType,
                flight = flight,
            )
    val effectivePrimaryMediaCount = if (directDocCached) 1 else cachedPrimaryMediaCount
    val epubFileCached = isEpub && (existingEpubCached || directDocCached)
    return isRequiredMediaCached(
        contentType = normalizedType,
        hasAudioUrl = hasAudioUrl,
        audioEnclosureCached = audioEnclosureCached,
        cachedPrimaryMediaCount = effectivePrimaryMediaCount,
        epubFileCached = epubFileCached,
    )
}

internal suspend fun cacheDirectDocumentFallbackIfNeeded(
    layout: MediaStorageLayout,
    publicWebFetcher: PublicWebFetcher,
    flightRegistry: OfflineDownloadFlightRegistry,
    itemId: String,
    targetItem: InboxItemRow,
    normalizedType: String,
    flight: DownloadFlight,
): Boolean =
    when {
        isDirectPdfFallbackType(normalizedType) ->
            cacheDirectPublicPdfBestEffort(
                item = targetItem,
                normalizedType = normalizedType,
                layout = layout,
                publicWebFetcher = publicWebFetcher,
                isFlightActive = { flightRegistry.isActive(itemId, flight) },
                onProgress = { bytes, total ->
                    flightRegistry.updateProgress(itemId, flight, bytes, total)
                },
                onFailureReason = { reason ->
                    if (flight.failureReason == null) {
                        flight.failureReason = reason
                    }
                },
            )
        isDirectEpubFallbackType(normalizedType) ->
            cacheDirectPublicEpubBestEffort(
                item = targetItem,
                normalizedType = normalizedType,
                layout = layout,
                publicWebFetcher = publicWebFetcher,
                isFlightActive = { flightRegistry.isActive(itemId, flight) },
                onProgress = { bytes, total ->
                    flightRegistry.updateProgress(itemId, flight, bytes, total)
                },
                onFailureReason = { reason ->
                    if (flight.failureReason == null) {
                        flight.failureReason = reason
                    }
                },
            )
        else -> false
    }

internal fun needsReaderHtmlHydration(item: InboxItemRow): Boolean {
    if (item.contentType.equals(CONTENT_TYPE_EPUB, ignoreCase = true)) return false
    if (isLocalDocumentUrl(item.url)) return false
    return item.contentHtml.isNullOrBlank() ||
        extractArxivIdentifier(item.url) != null &&
            !hasFullPaperReaderHtml(item.contentHtml, item.summary)
}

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
