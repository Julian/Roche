package com.grayvines.roche.data.boards

import com.grayvines.roche.core.RocheDispatchers
import com.grayvines.roche.core.SYNC_MAX_URL_LEN
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.extractPreviewThumbnailFromHtml
import com.grayvines.roche.core.isHttpsUrl
import com.grayvines.roche.core.isNonThumbnailUrl
import com.grayvines.roche.core.isSvgFaviconUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.sanitizePublicHttpUrl
import com.grayvines.roche.core.youtubeThumbnailUrl
import com.grayvines.roche.data.remote.BotChallengeException
import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.INVALID_REDIRECT_TARGET_MESSAGE
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.REDIRECT_MISSING_LOCATION_MESSAGE
import com.grayvines.roche.data.remote.TOO_MANY_REDIRECTS_MESSAGE
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.inferContentType
import com.grayvines.roche.model.isLikelySmallFaviconUrl
import java.io.File
import java.io.IOException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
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
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import uniffi.roche_core_ffi.FfiHttpBodyException

internal const val PREVIEW_POSITIVE_FRESH_TTL_MS = 6L * 60L * 60L * 1000L
internal const val PREVIEW_TRANSIENT_ERROR_TTL_MS = 5L * 60L * 1000L
internal const val PREVIEW_HOST_RATE_LIMIT_COOLDOWN_MS = 10L * 60L * 1000L
internal const val PREVIEW_HOST_TRANSIENT_COOLDOWN_MS = 2L * 60L * 1000L
internal const val PREVIEW_CONSECUTIVE_FAILURES_FOR_COOLDOWN = 3
internal const val PREVIEW_BATCH_DEBOUNCE_MS = 40L
internal const val PREVIEW_PER_URL_TIMEOUT_MS = 4_000L
internal const val PREVIEW_MAX_HEAD_BYTES = 128 * 1024
private const val PREVIEW_DISK_SAVE_DEBOUNCE_MS = 1_500L
private const val PREVIEW_GLOBAL_CONCURRENCY = 4
private const val PREVIEW_PER_HOST_CONCURRENCY = 2
private const val PREVIEW_MAX_MEMORY_ENTRIES = 512
private const val PREVIEW_MAX_PUBLISHED_ENTRIES = 1_024
private const val PREVIEW_MAX_TRACKED_HOSTS = 256
private const val PREVIEW_HOST_IDLE_EXPIRY_MS = 30L * 60L * 1000L
private const val PREVIEW_LRU_LOAD_FACTOR = 0.75f
private const val PREVIEW_MAX_CAUSE_CHAIN_DEPTH = 16
private const val HTTP_CLIENT_ERROR_START = 400
private const val HTTP_CLIENT_ERROR_END = 499
private const val HTTP_REQUEST_TIMEOUT = 408
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HN_HOST = "news.ycombinator.com"
private const val HN_ITEM_PATH = "/item"

internal fun canonicalizePreviewUrl(rawUrl: String?): String? {
    val trimmed = rawUrl?.trim().orEmpty()
    if (trimmed.isEmpty() || trimmed.length > SYNC_MAX_URL_LEN) return null
    val withoutFragment = trimmed.substringBefore('#').trim()
    if (withoutFragment.isEmpty() || withoutFragment.length > SYNC_MAX_URL_LEN) return null
    if (!isSyncablePublicUrl(withoutFragment)) return null
    val canonical = canonicalizeSyncUrl(withoutFragment)
    return canonical.takeIf { it.isNotEmpty() && it.length <= SYNC_MAX_URL_LEN }
}

internal fun validateUsablePreviewThumbnail(rawThumb: String?): String? {
    val clean = sanitizePublicHttpUrl(rawThumb) ?: return null
    val usable =
        isHttpsUrl(clean) &&
            !isSvgFaviconUrl(clean) &&
            !isNonThumbnailUrl(clean) &&
            !isLikelySmallFaviconUrl(clean)
    return clean.takeIf { usable }
}

internal sealed interface PreviewRoute {
    data class Immediate(val thumbnailUrl: String?) : PreviewRoute

    data class Fetchable(val canonicalUrl: String, val host: String) : PreviewRoute
}

private val NON_HTML_PREVIEW_CONTENT_TYPES =
    setOf(ContentType.PDF, ContentType.EPUB, ContentType.AUDIO, ContentType.VIDEO)

internal fun routePreviewUrl(rawUrl: String?): PreviewRoute {
    val canon = canonicalizePreviewUrl(rawUrl) ?: return PreviewRoute.Immediate(null)
    val httpUrl = canon.toHttpUrlOrNull() ?: return PreviewRoute.Immediate(null)
    val host = httpUrl.host.trim().trimEnd('.').lowercase(Locale.ROOT)
    val path = httpUrl.encodedPath.trimEnd('/')
    val ytThumb = youtubeThumbnailUrl(canon)
    val contentType = inferContentType(canon)
    val isNonHtmlMedia = contentType in NON_HTML_PREVIEW_CONTENT_TYPES
    return when {
        host.isEmpty() -> PreviewRoute.Immediate(null)
        host == HN_HOST && path.equals(HN_ITEM_PATH, ignoreCase = true) ->
            PreviewRoute.Immediate(null)
        ytThumb != null -> PreviewRoute.Immediate(ytThumb)
        isNonHtmlMedia -> PreviewRoute.Immediate(null)
        else -> PreviewRoute.Fetchable(canonicalUrl = canon, host = host)
    }
}

private data class PreviewCacheRecord(
    val hasAuthoritativeResult: Boolean,
    val thumbnailUrl: String?,
    val fetchedAtMs: Long,
    val retryAfterMs: Long = 0L,
) {
    fun isFresh(nowMs: Long): Boolean {
        if (retryAfterMs > 0L && nowMs < retryAfterMs) return true
        if (!hasAuthoritativeResult) return false
        val elapsed = nowMs - fetchedAtMs
        val ttl =
            if (thumbnailUrl != null) {
                PREVIEW_POSITIVE_FRESH_TTL_MS
            } else {
                PREVIEW_AUTHORITATIVE_EMPTY_TTL_MS
            }
        return elapsed in 0L..<ttl
    }

    fun readableThumbnail(nowMs: Long): String? {
        if (!hasAuthoritativeResult || thumbnailUrl == null) return null
        val elapsed = nowMs - fetchedAtMs
        return thumbnailUrl.takeIf { elapsed in 0L..PREVIEW_POSITIVE_STALE_TTL_MS }
    }

    fun toPersisted(): PersistedBoardPreview? =
        if (hasAuthoritativeResult) {
            PersistedBoardPreview(fetchedAtMs = fetchedAtMs, thumbnailUrl = thumbnailUrl)
        } else {
            null
        }
}

private data class HostCooldownRecord(
    val cooldownUntilMs: Long = 0L,
    val consecutiveFailures: Int = 0,
    val lastFailureAtMs: Long = 0L,
)

internal enum class PreviewErrorKind {
    RATE_LIMIT_OR_BOT,
    AUTHORITATIVE_EMPTY_HOST_OK,
    AUTHORITATIVE_EMPTY_NO_RESET,
    TRANSIENT,
}

private sealed interface PreviewFetchOutcome {
    data class Resolved(val thumbnailUrl: String?, val fetchStartedAtMs: Long) : PreviewFetchOutcome

    data class AuthoritativeEmpty(
        val countsAsHostSuccess: Boolean,
        val fetchStartedAtMs: Long,
    ) : PreviewFetchOutcome

    data class RateLimited(val fetchStartedAtMs: Long) : PreviewFetchOutcome

    data class TransientFailure(val fetchStartedAtMs: Long) : PreviewFetchOutcome

    data object Skipped : PreviewFetchOutcome
}

class BoardPreviewRepository
internal constructor(
    private val publicWebFetcher: PublicWebFetcher,
    private val scope: CoroutineScope,
    private val diskCache: BoardPreviewDiskCache,
    private val isOffline: () -> Boolean,
    private val dispatchers: RocheDispatchers = RocheDispatchers.Default,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val batchDebounceMs: Long = PREVIEW_BATCH_DEBOUNCE_MS,
    private val perUrlTimeoutMs: Long = PREVIEW_PER_URL_TIMEOUT_MS,
) {
    private val stateMutex = Mutex()
    private val diskLoadMutex = Mutex()
    private val diskWriteMutex = Mutex()
    private val globalSemaphore = Semaphore(PREVIEW_GLOBAL_CONCURRENCY)
    private val hostSemaphores = ConcurrentHashMap<String, Semaphore>()
    private val memoryCache =
        object :
            LinkedHashMap<String, PreviewCacheRecord>(
                PREVIEW_MAX_MEMORY_ENTRIES,
                PREVIEW_LRU_LOAD_FACTOR,
                true,
            ) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, PreviewCacheRecord>?
            ): Boolean = size > PREVIEW_MAX_MEMORY_ENTRIES
        }
    private val hostCooldowns = HashMap<String, HostCooldownRecord>()
    private val pendingTargets = LinkedHashMap<String, String>()
    private val inFlightUrls = HashSet<String>()
    @Volatile private var diskLoaded = false
    private var flushJob: Job? = null
    private var saveJob: Job? = null
    private var saveGeneration: Long = 0L
    private var persistedSaveGeneration: Long = 0L

    private val _previewsByCanonicalUrl = MutableStateFlow<Map<String, String?>>(emptyMap())

    constructor(
        publicWebFetcher: PublicWebFetcher,
        scope: CoroutineScope,
        cacheDir: File?,
        isOffline: () -> Boolean,
        dispatchers: RocheDispatchers = RocheDispatchers.Default,
    ) : this(
        publicWebFetcher = publicWebFetcher,
        scope = scope,
        diskCache = BoardPreviewDiskCache(cacheDir),
        isOffline = isOffline,
        dispatchers = dispatchers,
    )

    fun currentThumbnail(rawUrl: String?): String? {
        return when (val route = routePreviewUrl(rawUrl)) {
            is PreviewRoute.Immediate -> route.thumbnailUrl
            is PreviewRoute.Fetchable -> _previewsByCanonicalUrl.value[route.canonicalUrl]
        }
    }

    fun observeThumbnail(rawUrl: String?): Flow<String?> {
        val route = routePreviewUrl(rawUrl)
        return _previewsByCanonicalUrl
            .map { map ->
                when (route) {
                    is PreviewRoute.Immediate -> route.thumbnailUrl
                    is PreviewRoute.Fetchable -> map[route.canonicalUrl]
                }
            }
            .distinctUntilChanged()
    }

    fun peekThumbnail(rawUrl: String?): String? =
        when (val route = routePreviewUrl(rawUrl)) {
            is PreviewRoute.Immediate -> route.thumbnailUrl
            is PreviewRoute.Fetchable -> _previewsByCanonicalUrl.value[route.canonicalUrl]
        }

    fun seedFound(rawUrl: String?, rawThumbnailUrl: String?) {
        val route = routePreviewUrl(rawUrl) as? PreviewRoute.Fetchable ?: return
        val validThumb = validateUsablePreviewThumbnail(rawThumbnailUrl) ?: return
        scope.launch {
            ensureDiskCacheLoaded()
            val nowMs = clockMs()
            stateMutex.withLock {
                memoryCache[route.canonicalUrl] =
                    PreviewCacheRecord(
                        hasAuthoritativeResult = true,
                        thumbnailUrl = validThumb,
                        fetchedAtMs = nowMs,
                    )
                publishLocked(route.canonicalUrl, validThumb)
            }
            scheduleDiskSave()
        }
    }

    fun requestPreview(rawUrl: String?, existingThumbnailUrl: String? = null) {
        if (validateUsablePreviewThumbnail(existingThumbnailUrl) != null) return
        val route = routePreviewUrl(rawUrl) as? PreviewRoute.Fetchable ?: return
        scope.launch { enqueueFetchable(route) }
    }

    private suspend fun ensureDiskCacheLoaded() {
        if (diskLoaded) return
        diskLoadMutex.withLock {
            if (diskLoaded) return
            val nowMs = clockMs()
            val loaded = withContext(dispatchers.io) { diskCache.load(nowMs) }
            stateMutex.withLock {
                if (!diskLoaded) {
                    loaded.entries.reversed().forEach { (url, persisted) ->
                        val validThumb = validateUsablePreviewThumbnail(persisted.thumbnailUrl)
                        memoryCache.putIfAbsent(
                            url,
                            PreviewCacheRecord(
                                hasAuthoritativeResult = true,
                                thumbnailUrl = validThumb,
                                fetchedAtMs = persisted.fetchedAtMs,
                            ),
                        )
                    }
                    diskLoaded = true
                }
            }
        }
    }

    private suspend fun enqueueFetchable(route: PreviewRoute.Fetchable) {
        ensureDiskCacheLoaded()
        val nowMs = clockMs()
        val offlineNow = isOffline()
        stateMutex.withLock {
            val cached = memoryCache[route.canonicalUrl]
            cached?.readableThumbnail(nowMs)?.let { thumb ->
                publishLocked(route.canonicalUrl, thumb)
            }
            if (offlineNow) {
                return
            }
            val needsFetch = cached == null || !cached.isFresh(nowMs)
            val alreadyTracked =
                route.canonicalUrl in inFlightUrls || route.canonicalUrl in pendingTargets
            if (needsFetch && !alreadyTracked) {
                pendingTargets[route.canonicalUrl] = route.host
                scheduleFlushLocked()
            }
        }
    }

    private fun scheduleFlushLocked() {
        if (flushJob?.isActive == true) return
        flushJob = scope.launch {
            if (batchDebounceMs > 0L) delay(batchDebounceMs)
            flushPendingTargets()
        }
    }

    private suspend fun flushPendingTargets() {
        val ready = stateMutex.withLock {
            flushJob = null
            if (isOffline()) {
                pendingTargets.clear()
                emptyList()
            } else {
                val batch = ArrayList<Pair<String, String>>(pendingTargets.size)
                pendingTargets.forEach { (canonUrl, host) ->
                    if (canonUrl !in inFlightUrls) {
                        inFlightUrls.add(canonUrl)
                        batch.add(canonUrl to host)
                    }
                }
                pendingTargets.clear()
                batch
            }
        }
        interleaveByHost(ready).forEach { (canonUrl, host) ->
            scope.launch { fetchSinglePreview(canonUrl, host) }
        }
    }

    private suspend fun fetchSinglePreview(canonUrl: String, host: String) {
        var committed = false
        try {
            val outcome = executePreviewNetworkFetch(canonUrl, host)
            val shouldPersist = commitFetchOutcome(canonUrl, host, outcome)
            committed = true
            if (shouldPersist) {
                scheduleDiskSave()
            }
        } finally {
            if (!committed) {
                withContext(NonCancellable) {
                    stateMutex.withLock {
                        inFlightUrls.remove(canonUrl)
                        if (pendingTargets.isNotEmpty()) scheduleFlushLocked()
                    }
                }
            }
        }
    }

    private suspend fun executePreviewNetworkFetch(
        canonUrl: String,
        host: String,
    ): PreviewFetchOutcome {
        if (isOffline()) return PreviewFetchOutcome.Skipped
        if (isHostCoolingDown(host, clockMs())) return PreviewFetchOutcome.Skipped
        val hostSem = getHostSemaphore(host)
        return hostSem.withPermit {
            globalSemaphore.withPermit { performPermittedFetch(canonUrl, host) }
        }
    }

    private suspend fun performPermittedFetch(
        canonUrl: String,
        host: String,
    ): PreviewFetchOutcome {
        val startedAtMs = clockMs()
        if (isOffline() || isHostCoolingDown(host, startedAtMs)) {
            return PreviewFetchOutcome.Skipped
        }
        val fetchUrl = canonUrl.toHttpUrlOrNull()?.let(::encodeUriUnsafePathAndQuery) ?: canonUrl
        val result =
            withTimeoutOrNull(perUrlTimeoutMs) {
                withContext(dispatchers.io) {
                    publicWebFetcher.fetchHtmlHeadPrefix(fetchUrl, PREVIEW_MAX_HEAD_BYTES)
                }
            }
        if (result == null) {
            return PreviewFetchOutcome.TransientFailure(startedAtMs)
        }
        val err = result.exceptionOrNull()
        if (err != null) {
            return mapFetchErrorToOutcome(err, startedAtMs)
        }
        val prefix = result.getOrNull() ?: return PreviewFetchOutcome.Resolved(null, startedAtMs)
        val extracted =
            withContext(dispatchers.default) {
                extractPreviewThumbnailFromHtml(prefix.html, prefix.finalUrl)
            }
        val validThumb = validateUsablePreviewThumbnail(extracted)
        return PreviewFetchOutcome.Resolved(validThumb, startedAtMs)
    }

    private fun mapFetchErrorToOutcome(
        err: Throwable,
        startedAtMs: Long,
    ): PreviewFetchOutcome =
        when (classifyPreviewError(err)) {
            PreviewErrorKind.RATE_LIMIT_OR_BOT -> PreviewFetchOutcome.RateLimited(startedAtMs)
            PreviewErrorKind.AUTHORITATIVE_EMPTY_HOST_OK ->
                PreviewFetchOutcome.AuthoritativeEmpty(
                    countsAsHostSuccess = true,
                    fetchStartedAtMs = startedAtMs,
                )
            PreviewErrorKind.AUTHORITATIVE_EMPTY_NO_RESET ->
                PreviewFetchOutcome.AuthoritativeEmpty(
                    countsAsHostSuccess = false,
                    fetchStartedAtMs = startedAtMs,
                )
            PreviewErrorKind.TRANSIENT -> PreviewFetchOutcome.TransientFailure(startedAtMs)
        }

    private suspend fun commitFetchOutcome(
        canonUrl: String,
        host: String,
        outcome: PreviewFetchOutcome,
    ): Boolean = stateMutex.withLock {
        inFlightUrls.remove(canonUrl)
        val nowMs = clockMs()
        val existing = memoryCache[canonUrl]
        val persist =
            when (outcome) {
                PreviewFetchOutcome.Skipped -> {
                    existing?.readableThumbnail(nowMs)?.let { publishLocked(canonUrl, it) }
                    false
                }
                is PreviewFetchOutcome.Resolved -> {
                    recordHostSuccessLocked(host, outcome.fetchStartedAtMs)
                    memoryCache[canonUrl] =
                        PreviewCacheRecord(
                            hasAuthoritativeResult = true,
                            thumbnailUrl = outcome.thumbnailUrl,
                            fetchedAtMs = nowMs,
                        )
                    publishLocked(canonUrl, outcome.thumbnailUrl)
                    true
                }
                is PreviewFetchOutcome.AuthoritativeEmpty -> {
                    if (outcome.countsAsHostSuccess) {
                        recordHostSuccessLocked(host, outcome.fetchStartedAtMs)
                    }
                    memoryCache[canonUrl] =
                        PreviewCacheRecord(
                            hasAuthoritativeResult = true,
                            thumbnailUrl = null,
                            fetchedAtMs = nowMs,
                        )
                    publishLocked(canonUrl, null)
                    true
                }
                is PreviewFetchOutcome.RateLimited -> {
                    recordHostRateLimitLocked(host, nowMs)
                    recordTransientEntryLocked(canonUrl, existing, nowMs)
                    false
                }
                is PreviewFetchOutcome.TransientFailure -> {
                    recordHostTransientFailureLocked(host, nowMs)
                    recordTransientEntryLocked(canonUrl, existing, nowMs)
                    false
                }
            }
        if (pendingTargets.isNotEmpty() && !isOffline()) {
            scheduleFlushLocked()
        }
        persist
    }

    private fun recordTransientEntryLocked(
        canonUrl: String,
        existing: PreviewCacheRecord?,
        nowMs: Long,
    ) {
        val staleThumb = existing?.readableThumbnail(nowMs)
        if (existing != null && staleThumb != null) {
            memoryCache[canonUrl] =
                existing.copy(retryAfterMs = nowMs + PREVIEW_TRANSIENT_ERROR_TTL_MS)
            publishLocked(canonUrl, staleThumb)
        } else {
            memoryCache[canonUrl] =
                PreviewCacheRecord(
                    hasAuthoritativeResult = false,
                    thumbnailUrl = null,
                    fetchedAtMs = nowMs,
                    retryAfterMs = nowMs + PREVIEW_TRANSIENT_ERROR_TTL_MS,
                )
        }
    }

    private suspend fun isHostCoolingDown(host: String, nowMs: Long): Boolean =
        stateMutex.withLock {
            val record = hostCooldowns[host]
            record != null && nowMs < record.cooldownUntilMs
        }

    private fun recordHostSuccessLocked(host: String, fetchStartedAtMs: Long) {
        val existing = hostCooldowns[host] ?: return
        if (fetchStartedAtMs < existing.cooldownUntilMs) return
        hostCooldowns.remove(host)
    }

    private fun recordHostRateLimitLocked(host: String, nowMs: Long) {
        pruneHostCooldownsLocked(nowMs)
        val prev = hostCooldowns[host] ?: HostCooldownRecord()
        val until = maxOf(prev.cooldownUntilMs, nowMs + PREVIEW_HOST_RATE_LIMIT_COOLDOWN_MS)
        hostCooldowns[host] =
            HostCooldownRecord(
                cooldownUntilMs = until,
                consecutiveFailures = prev.consecutiveFailures + 1,
                lastFailureAtMs = nowMs,
            )
    }

    private fun recordHostTransientFailureLocked(host: String, nowMs: Long) {
        pruneHostCooldownsLocked(nowMs)
        val prev = hostCooldowns[host] ?: HostCooldownRecord()
        val nextCount = prev.consecutiveFailures + 1
        val until =
            if (nextCount >= PREVIEW_CONSECUTIVE_FAILURES_FOR_COOLDOWN) {
                maxOf(prev.cooldownUntilMs, nowMs + PREVIEW_HOST_TRANSIENT_COOLDOWN_MS)
            } else {
                prev.cooldownUntilMs
            }
        hostCooldowns[host] =
            HostCooldownRecord(
                cooldownUntilMs = until,
                consecutiveFailures = nextCount,
                lastFailureAtMs = nowMs,
            )
    }

    private fun pruneHostCooldownsLocked(nowMs: Long) {
        if (hostCooldowns.size < PREVIEW_MAX_TRACKED_HOSTS) return
        hostCooldowns.entries.removeAll { (_, rec) ->
            rec.cooldownUntilMs <= nowMs &&
                (rec.consecutiveFailures == 0 ||
                    nowMs - rec.lastFailureAtMs >= PREVIEW_HOST_IDLE_EXPIRY_MS)
        }
        val excess = hostCooldowns.size - PREVIEW_MAX_TRACKED_HOSTS + 1
        if (excess <= 0) return
        val inactiveVictims =
            hostCooldowns.entries
                .filter { (_, rec) -> rec.cooldownUntilMs <= nowMs }
                .sortedBy { (_, rec) -> rec.lastFailureAtMs }
                .take(excess)
                .map { it.key }
        inactiveVictims.forEach(hostCooldowns::remove)
        val remainingExcess = hostCooldowns.size - PREVIEW_MAX_TRACKED_HOSTS + 1
        if (remainingExcess > 0) {
            hostCooldowns.entries
                .sortedBy { (_, rec) -> rec.cooldownUntilMs }
                .take(remainingExcess)
                .map { it.key }
                .forEach(hostCooldowns::remove)
        }
    }

    private fun getHostSemaphore(host: String): Semaphore {
        if (hostSemaphores.size >= PREVIEW_MAX_TRACKED_HOSTS) {
            hostSemaphores.entries.removeIf { (_, sem) ->
                sem.availablePermits == PREVIEW_PER_HOST_CONCURRENCY
            }
        }
        return hostSemaphores.computeIfAbsent(host) { Semaphore(PREVIEW_PER_HOST_CONCURRENCY) }
    }

    private fun publishLocked(canonUrl: String, thumbnailUrl: String?) {
        _previewsByCanonicalUrl.update { cur ->
            if (cur.containsKey(canonUrl) && cur[canonUrl] == thumbnailUrl) {
                cur
            } else {
                val next = LinkedHashMap<String, String?>(cur.size + 1)
                next.putAll(cur)
                next.remove(canonUrl)
                next[canonUrl] = thumbnailUrl
                while (next.size > PREVIEW_MAX_PUBLISHED_ENTRIES) {
                    val eldest = next.keys.firstOrNull() ?: break
                    next.remove(eldest)
                }
                next
            }
        }
    }

    private suspend fun scheduleDiskSave() {
        stateMutex.withLock {
            val scheduledGeneration = ++saveGeneration
            saveJob?.cancel()
            saveJob =
                scope.launch(dispatchers.io) {
                    delay(PREVIEW_DISK_SAVE_DEBOUNCE_MS)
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
                        buildMap<String, PersistedBoardPreview> {
                            memoryCache.forEach { (url, rec) ->
                                rec.toPersisted()?.let { put(url, it) }
                            }
                        }
                }
            if (persistedSaveGeneration < targetGeneration) {
                diskCache.save(snapshot, clockMs())
                persistedSaveGeneration = targetGeneration
            }
        }
    }
}

internal fun classifyPreviewError(err: Throwable): PreviewErrorKind {
    val visited = HashSet<Throwable>()
    var current: Throwable? = err
    var depth = 0
    while (current != null && depth < PREVIEW_MAX_CAUSE_CHAIN_DEPTH && visited.add(current)) {
        val matched = classifySinglePreviewCause(current)
        if (matched != null) return matched
        current = current.cause
        depth += 1
    }
    return PreviewErrorKind.TRANSIENT
}

private fun classifySinglePreviewCause(cause: Throwable): PreviewErrorKind? =
    when (cause) {
        is BotChallengeException -> PreviewErrorKind.RATE_LIMIT_OR_BOT
        is HttpStatusException -> classifyHttpStatusPreviewError(cause.statusCode)
        is FfiHttpBodyException.UnsupportedEncoding,
        is FfiHttpBodyException.InvalidCompressedStream,
        is SSLPeerUnverifiedException,
        is CertificateException,
        is CertPathValidatorException,
        is IllegalArgumentException -> PreviewErrorKind.AUTHORITATIVE_EMPTY_NO_RESET
        is IOException -> classifyPreviewIoException(cause)
        else -> null
    }

private fun classifyPreviewIoException(cause: IOException): PreviewErrorKind? =
    PreviewErrorKind.AUTHORITATIVE_EMPTY_NO_RESET.takeIf {
        isPermanentPreviewPolicyMessage(cause.message)
    }

private fun classifyHttpStatusPreviewError(statusCode: Int): PreviewErrorKind =
    when {
        statusCode == HTTP_TOO_MANY_REQUESTS -> PreviewErrorKind.RATE_LIMIT_OR_BOT
        statusCode in HTTP_CLIENT_ERROR_START..HTTP_CLIENT_ERROR_END &&
            statusCode != HTTP_REQUEST_TIMEOUT -> PreviewErrorKind.AUTHORITATIVE_EMPTY_HOST_OK
        else -> PreviewErrorKind.TRANSIENT
    }

private fun isPermanentPreviewPolicyMessage(message: String?): Boolean {
    val text = message?.trim().orEmpty()
    if (text.isEmpty()) return false
    return PERMANENT_PREVIEW_POLICY_PREFIXES.any { text.startsWith(it) } ||
        text in PERMANENT_PREVIEW_POLICY_EXACT
}

private val PERMANENT_PREVIEW_POLICY_PREFIXES =
    listOf(
        "Blocked non-public upstream host",
        "Blocked disallowed upstream port",
        "Blocked private or local IP",
        "URL must ",
        "URL has ",
        "URL is ",
        "URL authority ",
    )

private val PERMANENT_PREVIEW_POLICY_EXACT =
    setOf(
        "Malformed URL",
        TOO_MANY_REDIRECTS_MESSAGE,
        REDIRECT_MISSING_LOCATION_MESSAGE,
        INVALID_REDIRECT_TARGET_MESSAGE,
        "Cannot replay one-shot request body across redirect",
    )

internal fun encodeUriUnsafePathAndQuery(httpUrl: HttpUrl): String {
    val encodedPath = httpUrl.encodedPath.replace("[", "%5B").replace("]", "%5D")
    val encodedQuery = httpUrl.encodedQuery?.replace("[", "%5B")?.replace("]", "%5D")
    val hostLiteral = if (':' in httpUrl.host) "[${httpUrl.host}]" else httpUrl.host
    val portPart =
        if (httpUrl.port == HttpUrl.defaultPort(httpUrl.scheme)) "" else ":${httpUrl.port}"
    val queryPart = encodedQuery?.let { "?$it" }.orEmpty()
    return "${httpUrl.scheme}://$hostLiteral$portPart$encodedPath$queryPart"
}

internal fun interleaveByHost(items: List<Pair<String, String>>): List<Pair<String, String>> {
    if (items.size <= 1) return items
    val queues = LinkedHashMap<String, ArrayDeque<Pair<String, String>>>()
    items.forEach { pair -> queues.getOrPut(pair.second) { ArrayDeque() }.addLast(pair) }
    val out = ArrayList<Pair<String, String>>(items.size)
    while (out.size < items.size) {
        queues.values.forEach { queue -> queue.removeFirstOrNull()?.let(out::add) }
    }
    return out
}
