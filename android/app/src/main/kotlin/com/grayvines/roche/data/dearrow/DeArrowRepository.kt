package com.grayvines.roche.data.dearrow

import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.settings.SettingsRepository
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.roche_core.DeArrowBranding
import uniffi.roche_core_ffi.dearrowIsValidVideoId
import uniffi.roche_core_ffi.dearrowParsePrefixBrandingJson
import uniffi.roche_core_ffi.dearrowPrefixApiUrl
import uniffi.roche_core_ffi.dearrowVideoHashPrefix

private const val POSITIVE_TTL_MS = 60L * 60L * 1000L
private const val NOT_FOUND_TTL_MS = 15L * 60L * 1000L
private const val TRANSIENT_ERROR_TTL_MS = 2L * 60L * 1000L
private const val HOST_BACKOFF_MS = 60L * 1000L
private const val FETCH_TIMEOUT_MS = 5_000L
private const val BATCH_DEBOUNCE_MS = 30L
private const val DISK_SAVE_DEBOUNCE_MS = 1_500L
private const val MAX_CONCURRENT_PREFIX_FETCHES = 4
private const val MAX_MEMORY_BUCKETS = 512
private const val MAX_PUBLISHED_VIDEO_IDS = 2_048
private const val HTTP_NOT_FOUND = 404
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_SERVICE_UNAVAILABLE = 503

data class DeArrowUiSnapshot(
    val enabled: Boolean = false,
    val brandingByVideoId: Map<String, DeArrowBranding?> = emptyMap(),
    val showOriginalVideoIds: Set<String> = emptySet(),
)

data class DeArrowVideoState(
    val brandingLoaded: Boolean = false,
    val branding: DeArrowBranding? = null,
    val showOriginal: Boolean = false,
)

private data class PrefixFetchOutcome(
    val parsedEntries: Map<String, DeArrowBranding>? = null,
    val isNotFound: Boolean = false,
    val hitRateLimit: Boolean = false,
    val skippedDueToBackoff: Boolean = false,
    val abortedBecauseDisabled: Boolean = false,
    val fetchStartedAtMs: Long = 0L,
)

private data class PrefixCacheBucket(
    val hasAuthoritativeData: Boolean,
    val dataFetchedAtMs: Long,
    val notFound: Boolean,
    val entries: Map<String, DeArrowBranding>,
    val retryAfterMs: Long = 0L,
) {
    fun shouldSkipFetch(nowMs: Long): Boolean {
        if (retryAfterMs > 0L && nowMs < retryAfterMs) {
            return true
        }
        if (!hasAuthoritativeData) {
            return false
        }
        val ttl = if (notFound) NOT_FOUND_TTL_MS else POSITIVE_TTL_MS
        val elapsed = nowMs - dataFetchedAtMs
        return elapsed in 0L until ttl
    }

    fun toPersisted(): PersistedDeArrowBucket? =
        if (!hasAuthoritativeData) {
            null
        } else {
            PersistedDeArrowBucket(
                fetchedAtMs = dataFetchedAtMs,
                notFound = notFound,
                entries = entries.mapValues { (_, v) -> PersistedDeArrowBranding.fromCore(v) },
            )
        }
}

class DeArrowRepository
internal constructor(
    private val publicWebFetcher: PublicWebFetcher,
    private val scope: CoroutineScope,
    private val diskCache: DeArrowDiskCache,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = System::currentTimeMillis,
    initialEnabled: Boolean = false,
    private val diskSaveDebounceMs: Long = DISK_SAVE_DEBOUNCE_MS,
) {
    private val stateMutex = Mutex()
    private val diskLoadMutex = Mutex()
    private val diskWriteMutex = Mutex()
    private val fetchSemaphore = Semaphore(MAX_CONCURRENT_PREFIX_FETCHES)
    private val prefixBuckets =
        object : LinkedHashMap<String, PrefixCacheBucket>(MAX_MEMORY_BUCKETS, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, PrefixCacheBucket>?
            ): Boolean = size > MAX_MEMORY_BUCKETS
        }
    private val pendingByPrefix = HashMap<String, MutableSet<String>>()
    private val inFlightPrefixes = HashSet<String>()
    @Volatile private var diskLoaded = false
    private var flushJob: Job? = null
    private var saveJob: Job? = null
    private var saveGeneration: Long = 0L
    private var persistedSaveGeneration: Long = 0L
    private var hostBackoffUntilMs: Long = 0L

    private val _enabled = MutableStateFlow(initialEnabled)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _uiSnapshot = MutableStateFlow(DeArrowUiSnapshot(enabled = initialEnabled))
    val uiSnapshot: StateFlow<DeArrowUiSnapshot> = _uiSnapshot.asStateFlow()

    init {
        if (initialEnabled) {
            scope.launch { ensureDiskCacheLoaded() }
        }
    }

    constructor(
        publicWebFetcher: PublicWebFetcher,
        settingsRepository: SettingsRepository,
        scope: CoroutineScope,
        cacheDir: File?,
    ) : this(
        publicWebFetcher = publicWebFetcher,
        scope = scope,
        diskCache = DeArrowDiskCache(cacheDir),
        initialEnabled = settingsRepository.latestSettings?.deArrowEnabled == true,
    ) {
        scope.launch {
            settingsRepository.settings
                .map { it.deArrowEnabled }
                .distinctUntilChanged()
                .collect { nextEnabled -> setEnabled(nextEnabled) }
        }
    }

    fun currentVideoState(videoId: String): DeArrowVideoState =
        extractVideoState(_uiSnapshot.value, videoId)

    fun observeVideoState(videoId: String): Flow<DeArrowVideoState> =
        _uiSnapshot.map { snapshot -> extractVideoState(snapshot, videoId) }.distinctUntilChanged()

    internal fun setEnabled(nextEnabled: Boolean) {
        if (_enabled.value == nextEnabled) return
        _enabled.value = nextEnabled
        _uiSnapshot.update { cur ->
            cur.copy(
                enabled = nextEnabled,
                showOriginalVideoIds = if (nextEnabled) cur.showOriginalVideoIds else emptySet(),
            )
        }
        if (nextEnabled) {
            scope.launch { ensureDiskCacheLoaded() }
        } else {
            scope.launch {
                stateMutex.withLock {
                    if (!_enabled.value) {
                        flushJob?.cancel()
                        flushJob = null
                        pendingByPrefix.clear()
                    }
                }
            }
        }
    }

    fun toggleShowOriginal(videoId: String) {
        val cleanId = videoId.trim()
        if (!dearrowIsValidVideoId(cleanId)) return
        _uiSnapshot.update { cur ->
            val nextSet =
                if (cleanId in cur.showOriginalVideoIds) {
                    cur.showOriginalVideoIds - cleanId
                } else {
                    cur.showOriginalVideoIds + cleanId
                }
            cur.copy(showOriginalVideoIds = nextSet)
        }
    }

    fun requestVideoId(videoId: String) {
        if (!_enabled.value) return
        val cleanId = videoId.trim()
        if (cleanId.isEmpty()) return
        scope.launch {
            if (_enabled.value) {
                val prefix = dearrowVideoHashPrefix(cleanId)
                if (prefix != null) {
                    enqueueVideoId(cleanId, prefix)
                }
            }
        }
    }

    private suspend fun ensureDiskCacheLoaded() {
        if (diskLoaded) return
        diskLoadMutex.withLock {
            if (diskLoaded) return
            val nowMs = clockMs()
            val loaded = withContext(ioDispatcher) { diskCache.load(nowMs) }
            stateMutex.withLock {
                if (!diskLoaded) {
                    // Disk cache returns buckets newest-first; insert oldest-first so the
                    // access-order LinkedHashMap evicts oldest buckets first under LRU pressure.
                    loaded.entries.reversed().forEach { (prefix, persisted) ->
                        prefixBuckets.putIfAbsent(
                            prefix,
                            PrefixCacheBucket(
                                hasAuthoritativeData = true,
                                dataFetchedAtMs = persisted.fetchedAtMs,
                                notFound = persisted.notFound,
                                entries = persisted.entries.mapValues { (_, v) -> v.toCore() },
                            ),
                        )
                    }
                    diskLoaded = true
                }
            }
        }
    }

    private suspend fun enqueueVideoId(videoId: String, prefix: String) {
        ensureDiskCacheLoaded()
        if (!_enabled.value) return
        stateMutex.withLock {
            if (_enabled.value) {
                val nowMs = clockMs()
                val cached = prefixBuckets[prefix]
                if (cached != null && cached.hasAuthoritativeData) {
                    publishVideoBrandingLocked(mapOf(videoId to cached.entries[videoId]))
                }
                if (cached == null || !cached.shouldSkipFetch(nowMs)) {
                    pendingByPrefix.getOrPut(prefix) { LinkedHashSet() }.add(videoId)
                    scheduleFlushLocked()
                }
            }
        }
    }

    private fun scheduleFlushLocked() {
        if (flushJob?.isActive == true) return
        flushJob = scope.launch {
            delay(BATCH_DEBOUNCE_MS)
            flushPendingPrefixes()
        }
    }

    private suspend fun flushPendingPrefixes() {
        val work: List<Pair<String, Set<String>>> = stateMutex.withLock {
            flushJob = null
            if (!_enabled.value) {
                pendingByPrefix.clear()
                emptyList()
            } else {
                val ready = ArrayList<Pair<String, Set<String>>>()
                val iter = pendingByPrefix.entries.iterator()
                while (iter.hasNext()) {
                    val (prefix, ids) = iter.next()
                    if (prefix !in inFlightPrefixes && ids.isNotEmpty()) {
                        inFlightPrefixes.add(prefix)
                        ready.add(prefix to ids.toSet())
                        iter.remove()
                    }
                }
                ready
            }
        }
        work.forEach { (prefix, ids) -> scope.launch { fetchPrefixBucket(prefix, ids) } }
    }

    private suspend fun fetchPrefixBucket(prefix: String, initialIds: Set<String>) {
        var committed = false
        try {
            if (!_enabled.value) return
            val inBackoff = stateMutex.withLock { clockMs() < hostBackoffUntilMs }
            val outcome =
                if (inBackoff) {
                    PrefixFetchOutcome(skippedDueToBackoff = true)
                } else {
                    performNetworkPrefixFetch(prefix)
                }
            if (outcome.abortedBecauseDisabled || !_enabled.value) return
            val shouldPersistDisk =
                commitPrefixResult(prefix = prefix, initialIds = initialIds, outcome = outcome)
            committed = true
            if (_enabled.value && shouldPersistDisk) {
                scheduleDiskSave()
            }
        } finally {
            if (!committed) {
                withContext(NonCancellable) {
                    stateMutex.withLock {
                        inFlightPrefixes.remove(prefix)
                        if (_enabled.value && pendingByPrefix.any { it.key !in inFlightPrefixes }) {
                            scheduleFlushLocked()
                        }
                    }
                }
            }
        }
    }

    private suspend fun performNetworkPrefixFetch(prefix: String): PrefixFetchOutcome {
        val url = dearrowPrefixApiUrl(prefix) ?: return PrefixFetchOutcome()
        var fetchStartedAtMs = 0L
        val fetchOutcome = fetchSemaphore.withPermit {
            if (!_enabled.value) {
                return PrefixFetchOutcome(abortedBecauseDisabled = true)
            }
            val inBackoff = stateMutex.withLock {
                fetchStartedAtMs = clockMs()
                fetchStartedAtMs < hostBackoffUntilMs
            }
            if (inBackoff) {
                return PrefixFetchOutcome(skippedDueToBackoff = true)
            }
            val result =
                withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                    withContext(ioDispatcher) { publicWebFetcher.fetchJson(url) }
                }
            val statusCode = (result?.exceptionOrNull() as? HttpStatusException)?.statusCode
            if (statusCode == HTTP_TOO_MANY_REQUESTS || statusCode == HTTP_SERVICE_UNAVAILABLE) {
                // Establish happens-before for semaphore waiters before releasing the permit.
                stateMutex.withLock {
                    hostBackoffUntilMs = maxOf(hostBackoffUntilMs, clockMs() + HOST_BACKOFF_MS)
                }
            }
            result
        }
        val body = fetchOutcome?.getOrNull()
        val parsedEntries = body?.let { json ->
            withContext(Dispatchers.Default) { dearrowParsePrefixBrandingJson(json, prefix) }
        }
        val statusCode = (fetchOutcome?.exceptionOrNull() as? HttpStatusException)?.statusCode
        val isNotFound = statusCode == HTTP_NOT_FOUND
        val hitRateLimit =
            statusCode == HTTP_TOO_MANY_REQUESTS || statusCode == HTTP_SERVICE_UNAVAILABLE
        return PrefixFetchOutcome(
            parsedEntries = parsedEntries,
            isNotFound = isNotFound,
            hitRateLimit = hitRateLimit,
            fetchStartedAtMs = fetchStartedAtMs,
        )
    }

    private suspend fun commitPrefixResult(
        prefix: String,
        initialIds: Set<String>,
        outcome: PrefixFetchOutcome,
    ): Boolean = stateMutex.withLock {
        val nowMs = clockMs()
        inFlightPrefixes.remove(prefix)
        updateHostBackoffLocked(outcome, nowMs)
        val persistDisk =
            if (outcome.skippedDueToBackoff && hostBackoffUntilMs <= nowMs) {
                false
            } else {
                commitBucketLocked(prefix, initialIds, nowMs, outcome)
            }
        if (_enabled.value && pendingByPrefix.any { it.key !in inFlightPrefixes }) {
            scheduleFlushLocked()
        }
        persistDisk
    }

    private fun updateHostBackoffLocked(outcome: PrefixFetchOutcome, nowMs: Long) {
        if (outcome.hitRateLimit) {
            hostBackoffUntilMs = maxOf(hostBackoffUntilMs, nowMs + HOST_BACKOFF_MS)
        } else if (
            (outcome.parsedEntries != null || outcome.isNotFound) &&
                outcome.fetchStartedAtMs >= hostBackoffUntilMs
        ) {
            hostBackoffUntilMs = 0L
        }
    }

    private fun commitBucketLocked(
        prefix: String,
        initialIds: Set<String>,
        nowMs: Long,
        outcome: PrefixFetchOutcome,
    ): Boolean {
        val allRequested = LinkedHashSet(initialIds)
        pendingByPrefix.remove(prefix)?.let { allRequested.addAll(it) }
        val transientRetryUntil =
            if (outcome.skippedDueToBackoff && hostBackoffUntilMs > nowMs) {
                hostBackoffUntilMs
            } else {
                nowMs + TRANSIENT_ERROR_TTL_MS
            }
        val (nextBucket, shouldPersist) =
            resolveNextBucket(prefixBuckets[prefix], outcome, nowMs, transientRetryUntil)
        prefixBuckets[prefix] = nextBucket
        if (_enabled.value && nextBucket.hasAuthoritativeData) {
            publishVideoBrandingLocked(allRequested.associateWith { id -> nextBucket.entries[id] })
        }
        return shouldPersist
    }

    private fun resolveNextBucket(
        previousBucket: PrefixCacheBucket?,
        outcome: PrefixFetchOutcome,
        nowMs: Long,
        transientRetryUntil: Long,
    ): Pair<PrefixCacheBucket, Boolean> =
        when {
            outcome.parsedEntries != null ->
                PrefixCacheBucket(
                    hasAuthoritativeData = true,
                    dataFetchedAtMs = nowMs,
                    notFound = false,
                    entries = outcome.parsedEntries,
                    retryAfterMs = 0L,
                ) to true
            outcome.isNotFound ->
                PrefixCacheBucket(
                    hasAuthoritativeData = true,
                    dataFetchedAtMs = nowMs,
                    notFound = true,
                    entries = emptyMap(),
                    retryAfterMs = 0L,
                ) to true
            previousBucket != null && previousBucket.hasAuthoritativeData ->
                // Preserve authoritative entries & original timestamp across repeated offline
                // retries.
                previousBucket.copy(retryAfterMs = transientRetryUntil) to false
            else ->
                PrefixCacheBucket(
                    hasAuthoritativeData = false,
                    dataFetchedAtMs = nowMs,
                    notFound = false,
                    entries = emptyMap(),
                    retryAfterMs = transientRetryUntil,
                ) to false
        }

    private fun publishVideoBrandingLocked(updates: Map<String, DeArrowBranding?>) {
        if (updates.isEmpty() || !_enabled.value) return
        _uiSnapshot.update { cur ->
            val hasChanges = updates.any { (id, value) ->
                !cur.brandingByVideoId.containsKey(id) || cur.brandingByVideoId[id] != value
            }
            if (!hasChanges) {
                cur
            } else {
                val merged =
                    LinkedHashMap<String, DeArrowBranding?>(
                        cur.brandingByVideoId.size + updates.size
                    )
                merged.putAll(cur.brandingByVideoId)
                updates.forEach { (id, value) ->
                    merged.remove(id)
                    merged[id] = value
                }
                while (merged.size > MAX_PUBLISHED_VIDEO_IDS) {
                    val eldestKey = merged.keys.firstOrNull() ?: break
                    merged.remove(eldestKey)
                }
                cur.copy(brandingByVideoId = merged)
            }
        }
    }

    private suspend fun scheduleDiskSave() {
        stateMutex.withLock {
            val scheduledGeneration = ++saveGeneration
            saveJob?.cancel()
            saveJob =
                scope.launch(ioDispatcher) {
                    if (diskSaveDebounceMs > 0L) {
                        delay(diskSaveDebounceMs)
                    }
                    persistDiskSnapshotIfNeeded(scheduledGeneration)
                }
        }
    }

    private suspend fun persistDiskSnapshotIfNeeded(scheduledGeneration: Long) {
        diskWriteMutex.withLock {
            currentCoroutineContext().ensureActive()
            if (persistedSaveGeneration >= scheduledGeneration) return
            val (targetGeneration, snapshot) =
                stateMutex.withLock {
                    saveGeneration to
                        buildMap<String, PersistedDeArrowBucket> {
                            prefixBuckets.forEach { (prefix, bucket) ->
                                bucket.toPersisted()?.let { put(prefix, it) }
                            }
                        }
                }
            if (persistedSaveGeneration < targetGeneration) {
                diskCache.save(snapshot, clockMs())
                persistedSaveGeneration = targetGeneration
            }
        }
    }

    internal suspend fun hasInFlightPrefixesForTest(): Boolean = stateMutex.withLock {
        inFlightPrefixes.isNotEmpty()
    }

    internal suspend fun hasCachedPrefixForTest(prefix: String): Boolean = stateMutex.withLock {
        prefix in prefixBuckets && prefix !in inFlightPrefixes && prefix !in pendingByPrefix
    }

    private fun extractVideoState(snapshot: DeArrowUiSnapshot, videoId: String): DeArrowVideoState =
        DeArrowVideoState(
            brandingLoaded = snapshot.brandingByVideoId.containsKey(videoId),
            branding = snapshot.brandingByVideoId[videoId],
            showOriginal = videoId in snapshot.showOriginalVideoIds,
        )
}
