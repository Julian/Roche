package com.grayvines.roche.playback.smarttube

import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpTransport
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

private const val OEMBED_POSITIVE_TTL_MS = 60L * 60L * 1_000L
private const val OEMBED_STALE_TTL_MS = 24L * 60L * 60L * 1_000L
private const val OEMBED_AUTHORITATIVE_MISS_TTL_MS = 15L * 60L * 1_000L
private const val OEMBED_TRANSIENT_BACKOFF_MS = 30L * 1_000L
private const val OEMBED_FETCH_TIMEOUT_MS = 3_000L
private const val MAX_OEMBED_CACHE_ENTRIES = 128
private const val MAX_OEMBED_RESPONSE_BYTES = 32 * 1024
private const val HTTP_OK_MIN = 200
private const val HTTP_OK_MAX = 299
private val AUTHORITATIVE_MISS_CODES = setOf(400, 401, 403, 404)

internal data class ResolvedSmartTubeVideoMeta(
    val entryId: String? = null,
    val title: String,
    val channel: String = "",
)

internal fun interface SmartTubeVideoMetadataResolver {
    suspend fun resolve(videoId: String): ResolvedSmartTubeVideoMeta?
}

private data class OembedCacheEntry(
    val meta: ParsedYouTubeOembedMeta?,
    val freshUntilMs: Long,
    val staleUntilMs: Long,
)

private sealed interface OembedFetchOutcome {
    data class Found(val meta: ParsedYouTubeOembedMeta) : OembedFetchOutcome

    data object AuthoritativeMiss : OembedFetchOutcome

    data object TransientFailure : OembedFetchOutcome
}

/**
 * Resolves metadata (`entryId`, `title`, `channel`) for a YouTube `videoId` reported by a TV's
 * Lounge `nowPlaying` stream: checks Roche's local SQLite library first, then falls back to a
 * bounded stale-while-error YouTube oEmbed lookup with offline gating and race-free single-flight
 * deduplication.
 */
internal class DefaultSmartTubeVideoMetadataResolver(
    private val transport: HttpTransport,
    private val localLookup: suspend (videoId: String) -> ResolvedSmartTubeVideoMeta? = { null },
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val isOffline: () -> Boolean = { false },
) : SmartTubeVideoMetadataResolver {
    private val cacheLock = Any()
    private val cache = LinkedHashMap<String, OembedCacheEntry>(32, 0.75f, true)
    private val inFlight =
        ConcurrentHashMap<String, CompletableDeferred<ParsedYouTubeOembedMeta?>>()

    override suspend fun resolve(videoId: String): ResolvedSmartTubeVideoMeta? {
        val local = runSuspendCatching { localLookup(videoId) }.getOrNull()
        if (local != null && local.title.isNotBlank() && local.channel.isNotBlank()) {
            return local
        }
        val oembed = resolveOembed(videoId)
        val title = local?.title?.takeIf { it.isNotBlank() } ?: oembed?.title ?: return local
        val channel = local?.channel?.takeIf { it.isNotBlank() } ?: oembed?.authorName.orEmpty()
        return ResolvedSmartTubeVideoMeta(
            entryId = local?.entryId,
            title = title,
            channel = channel,
        )
    }

    private suspend fun resolveOembed(videoId: String): ParsedYouTubeOembedMeta? {
        val now = clockMs()
        val cached = readCacheEntry(videoId, now)
        if (cached != null && cached.freshUntilMs > now) {
            return cached.meta
        }
        if (isOffline()) {
            return cached?.takeIf { it.staleUntilMs > now }?.meta
        }
        return awaitOrFetchSingleFlight(videoId, cached)
    }

    private suspend fun awaitOrFetchSingleFlight(
        videoId: String,
        priorEntry: OembedCacheEntry?,
    ): ParsedYouTubeOembedMeta? {
        val created = CompletableDeferred<ParsedYouTubeOembedMeta?>()
        val existing = inFlight.putIfAbsent(videoId, created)
        if (existing != null) {
            return existing.await()
        }
        return try {
            val outcome = runSuspendCatching { fetchAndUpdateCache(videoId, priorEntry) }
            outcome
                .onSuccess { created.complete(it) }
                .onFailure { created.completeExceptionally(it) }
            outcome.getOrThrow()
        } finally {
            if (!created.isCompleted) {
                // Complete with null rather than cancelling so cancelling one caller (e.g.
                // metadataCoordinator.cancel) never throws CancellationException into independent
                // waiters (e.g. refreshAvailability).
                created.complete(null)
            }
            inFlight.remove(videoId, created)
        }
    }

    private suspend fun fetchAndUpdateCache(
        videoId: String,
        priorEntry: OembedCacheEntry?,
    ): ParsedYouTubeOembedMeta? {
        val now = clockMs()
        val refreshedCache = readCacheEntry(videoId, now)
        if (refreshedCache != null && refreshedCache.freshUntilMs > now) {
            return refreshedCache.meta
        }
        val fallbackEntry = refreshedCache ?: priorEntry
        val outcome = executeOembedRequest(videoId)
        val finishedAt = clockMs()
        return applyOutcomeToCache(videoId, outcome, fallbackEntry, finishedAt)
    }

    private suspend fun executeOembedRequest(videoId: String): OembedFetchOutcome {
        val url =
            SmartTubeLoungeParser.youtubeOembedUrl(videoId)
                ?: return OembedFetchOutcome.AuthoritativeMiss
        val response =
            withTimeoutOrNull(OEMBED_FETCH_TIMEOUT_MS) {
                runSuspendCatching {
                    transport.execute(
                        HttpRequest(
                            method = "GET",
                            url = url,
                            headers = mapOf("Accept" to "application/json"),
                            requirePublicIp = true,
                            maxResponseBytes = MAX_OEMBED_RESPONSE_BYTES,
                        )
                    )
                }
                    .getOrNull()
            }
        return when {
            response == null -> OembedFetchOutcome.TransientFailure
            response.statusCode in HTTP_OK_MIN..HTTP_OK_MAX ->
                SmartTubeLoungeParser.parseYouTubeOembedResponse(response.body)?.let {
                    OembedFetchOutcome.Found(it)
                } ?: OembedFetchOutcome.TransientFailure
            response.statusCode in AUTHORITATIVE_MISS_CODES -> OembedFetchOutcome.AuthoritativeMiss
            else -> OembedFetchOutcome.TransientFailure
        }
    }

    private fun applyOutcomeToCache(
        videoId: String,
        outcome: OembedFetchOutcome,
        priorEntry: OembedCacheEntry?,
        nowMs: Long,
    ): ParsedYouTubeOembedMeta? =
        when (outcome) {
            is OembedFetchOutcome.Found -> {
                writeCache(
                    videoId,
                    OembedCacheEntry(
                        meta = outcome.meta,
                        freshUntilMs = nowMs + OEMBED_POSITIVE_TTL_MS,
                        staleUntilMs = nowMs + OEMBED_STALE_TTL_MS,
                    ),
                )
                outcome.meta
            }
            OembedFetchOutcome.AuthoritativeMiss -> {
                writeCache(
                    videoId,
                    OembedCacheEntry(
                        meta = null,
                        freshUntilMs = nowMs + OEMBED_AUTHORITATIVE_MISS_TTL_MS,
                        staleUntilMs = nowMs + OEMBED_AUTHORITATIVE_MISS_TTL_MS,
                    ),
                )
                null
            }
            OembedFetchOutcome.TransientFailure -> {
                val usableStale = priorEntry?.takeIf { it.meta != null && it.staleUntilMs > nowMs }
                val backoffUntil = nowMs + OEMBED_TRANSIENT_BACKOFF_MS
                writeCache(
                    videoId,
                    OembedCacheEntry(
                        meta = usableStale?.meta,
                        freshUntilMs = backoffUntil,
                        staleUntilMs = usableStale?.staleUntilMs ?: backoffUntil,
                    ),
                )
                usableStale?.meta
            }
        }

    private fun readCacheEntry(videoId: String, nowMs: Long): OembedCacheEntry? =
        synchronized(cacheLock) {
            cache[videoId]?.let { existing ->
                if (existing.staleUntilMs > nowMs || existing.freshUntilMs > nowMs) {
                    existing
                } else {
                    cache.remove(videoId)
                    null
                }
            }
        }

    private fun writeCache(videoId: String, entry: OembedCacheEntry) {
        synchronized(cacheLock) {
            cache[videoId] = entry
            while (cache.size > MAX_OEMBED_CACHE_ENTRIES) {
                val eldestKey = cache.keys.firstOrNull() ?: break
                cache.remove(eldestKey)
            }
        }
    }
}
