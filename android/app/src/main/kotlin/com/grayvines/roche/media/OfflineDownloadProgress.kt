package com.grayvines.roche.media

import androidx.compose.runtime.Immutable
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.local.DbWritePriority
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.StreamFailureReason
import com.grayvines.roche.data.remote.StreamToFileResult
import com.grayvines.roche.data.sync.NetworkTierProvider
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

@Immutable
data class OfflineDownloadProgress(
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long? = null,
) {
    val fraction: Float?
        get() {
            val total = totalBytes?.takeIf { it > 0L } ?: return null
            return (bytesDownloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f)
        }

    val percent: Int?
        get() = fraction?.let { (it * PERCENT_SCALE).toInt().coerceIn(0, MAX_PERCENT) }
}

internal data class OfflineCacheResult(
    val isCached: Boolean,
    val wasCancelled: Boolean = false,
    val failureReason: String? = null,
)

internal class DownloadFlight(
    val cancelJob: CompletableJob,
    val writePriority: DbWritePriority,
) {
    val result = CompletableDeferred<OfflineCacheResult>()
    @Volatile var wasCancelled: Boolean = false
    @Volatile var explicitlyCancelled: Boolean = false
    @Volatile var isCommitted: Boolean = false
    @Volatile var failureReason: String? = null
    var progress: OfflineDownloadProgress = OfflineDownloadProgress()
}

/**
 * Coordinates active offline download flights, per-item cache epochs, and UI-visible download
 * progress snapshots under a single lock so [inFlightEntryIds] and [downloadProgressByEntryId]
 * never diverge or reorder across concurrent download threads.
 */
internal class OfflineDownloadFlightRegistry {
    private val lock = Any()
    private val activeFlights = HashMap<String, DownloadFlight>()
    private val itemEpochs = HashMap<String, Long>()
    private val _inFlightEntryIds = MutableStateFlow<Set<String>>(emptySet())
    private val _downloadProgressByEntryId =
        MutableStateFlow<Map<String, OfflineDownloadProgress>>(emptyMap())

    val inFlightEntryIds: StateFlow<Set<String>> = _inFlightEntryIds.asStateFlow()
    val downloadProgressByEntryId: StateFlow<Map<String, OfflineDownloadProgress>> =
        _downloadProgressByEntryId.asStateFlow()

    fun tryStart(itemId: String, candidate: DownloadFlight): DownloadFlight? =
        synchronized(lock) {
            val existing = activeFlights[itemId]
            if (existing != null) {
                existing
            } else {
                activeFlights[itemId] = candidate
                advanceEpochLocked(itemId)
                publishLocked()
                null
            }
        }

    fun updateProgress(
        itemId: String,
        flight: DownloadFlight,
        bytesDownloaded: Long,
        totalBytes: Long?,
    ) {
        synchronized(lock) {
            if (activeFlights[itemId] !== flight) return
            val next =
                OfflineDownloadProgress(
                    bytesDownloaded = bytesDownloaded.coerceAtLeast(0L),
                    totalBytes = totalBytes?.takeIf { it > 0L },
                )
            if (flight.progress != next) {
                flight.progress = next
                publishLocked()
            }
        }
    }

    fun markCommitted(itemId: String, flight: DownloadFlight): Boolean =
        synchronized(lock) {
            if (activeFlights[itemId] !== flight) {
                false
            } else {
                flight.isCommitted = true
                true
            }
        }

    fun detachIfSame(itemId: String, flight: DownloadFlight) {
        synchronized(lock) {
            if (activeFlights[itemId] === flight) {
                activeFlights.remove(itemId)
                publishLocked()
            }
        }
    }

    fun cancelActive(itemId: String, advanceEpoch: Boolean): Pair<Boolean, Long> {
        val (removed, epoch) =
            synchronized(lock) {
                val nextEpoch =
                    if (advanceEpoch) advanceEpochLocked(itemId) else itemEpochs[itemId] ?: 0L
                val flight = activeFlights[itemId]
                if (flight != null && !flight.isCommitted) {
                    activeFlights.remove(itemId)
                    flight.wasCancelled = true
                    flight.explicitlyCancelled = true
                    publishLocked()
                    flight to nextEpoch
                } else {
                    null to nextEpoch
                }
            }
        removed?.cancelJob?.cancel()
        return (removed != null) to epoch
    }

    fun nextEpoch(itemId: String): Long = synchronized(lock) { advanceEpochLocked(itemId) }

    fun currentEpoch(itemId: String): Long = synchronized(lock) { itemEpochs[itemId] ?: 0L }

    fun isActive(itemId: String, flight: DownloadFlight): Boolean =
        synchronized(lock) { activeFlights[itemId] === flight }

    fun isInFlight(itemId: String): Boolean =
        synchronized(lock) { activeFlights.containsKey(itemId) }

    fun activeEntryIdsSnapshot(): Set<String> = synchronized(lock) { activeFlights.keys.toSet() }

    fun hasNoOtherActiveFlight(itemId: String, flight: DownloadFlight): Boolean =
        synchronized(lock) {
            val current = activeFlights[itemId]
            current == null || current === flight
        }

    private fun advanceEpochLocked(itemId: String): Long {
        val next = (itemEpochs[itemId] ?: 0L) + 1L
        itemEpochs[itemId] = next
        return next
    }

    private fun publishLocked() {
        if (activeFlights.isEmpty()) {
            _inFlightEntryIds.value = emptySet()
            _downloadProgressByEntryId.value = emptyMap()
        } else {
            _inFlightEntryIds.value = activeFlights.keys.toSet()
            val snapshot = LinkedHashMap<String, OfflineDownloadProgress>(activeFlights.size)
            for ((id, flight) in activeFlights) {
                snapshot[id] = flight.progress
            }
            _downloadProgressByEntryId.value = snapshot
        }
    }
}

internal fun sweepOrphanedPartFiles(targetFile: File) {
    val parent = targetFile.parentFile ?: return
    val prefix = "${targetFile.name}."
    runCatchingIgnoring {
        parent.listFiles()?.forEach { child ->
            if (child.isFile && child.name.startsWith(prefix) && child.name.endsWith(".part")) {
                child.delete()
            }
        }
    }
}

internal fun formatStreamFailureReason(failure: StreamToFileResult.Failure): String =
    when (failure.reason) {
        StreamFailureReason.TOO_MANY_REDIRECTS -> "too many redirects"
        StreamFailureReason.HTTP_ERROR ->
            failure.httpStatusCode?.let { "HTTP $it" } ?: "server error"
        StreamFailureReason.HOST_OR_IP_BLOCKED -> "host blocked"
        StreamFailureReason.INVALID_URL -> "invalid URL"
        StreamFailureReason.FILE_TOO_LARGE -> "file too large"
        StreamFailureReason.INVALID_CONTENT_TYPE -> "unsupported media type"
        StreamFailureReason.EMPTY_RESPONSE -> "empty response"
        StreamFailureReason.TIMEOUT -> "connection timed out"
        StreamFailureReason.STORAGE_ERROR -> "storage error"
        StreamFailureReason.NETWORK_ERROR -> "network error"
        StreamFailureReason.UNKNOWN -> "download error"
    }

internal class OfflineAutoDownloadRunner(
    private val dao: RocheDao,
    private val networkTierProvider: NetworkTierProvider,
    private val autoDownloadBackoff: OfflineDownloadBackoffTracker,
    private val diskUsageTracker: OfflineDiskUsageTracker,
    private val maxOfflineCacheBytes: Long,
    private val downloadEpisode: suspend (itemId: String) -> Boolean,
    private val enforceQuota: suspend (protectedItemId: String) -> Unit,
) {
    suspend fun run() {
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
                withContext(NonCancellable) { enforceQuota(downloaded) }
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
            enforceQuota(itemId)
        }
    }

    private suspend fun downloadSingleAutoEpisode(itemId: String): Boolean {
        if (networkTierProvider.currentNetworkTier() != NetworkTier.WIFI) return false
        val succeeded = runSuspendCatching { downloadEpisode(itemId) }.getOrDefault(false)
        if (succeeded) {
            autoDownloadBackoff.clear(itemId)
        } else {
            autoDownloadBackoff.recordFailure(itemId)
        }
        return succeeded
    }
}

private const val MAX_CONCURRENT_AUTO_DOWNLOADS = 3
private const val PERCENT_SCALE = 100f
private const val MAX_PERCENT = 100
