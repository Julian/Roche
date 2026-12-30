package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.DbWritePriority
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.ResponseTooLargeException
import com.grayvines.roche.playback.extractPodcastChapterUrl
import com.grayvines.roche.playback.parseMetadataJsonChapters
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.roche_core.PodcastEpisodeMeta
import uniffi.roche_core_ffi.podcastBackfillMetadataJson
import uniffi.roche_core_ffi.podcastParseJsonChapters

private const val MAX_PODCAST_CHAPTER_BYTES = 2 * 1024 * 1024
private const val PODCAST_CHAPTER_FETCH_TIMEOUT_MS = 5_000L
private const val DEFAULT_CHAPTER_COOLDOWN_MS = 15L * 60L * 1_000L
private const val MAX_CHAPTER_COOLDOWN_ENTRIES = 1_024
private const val COOLDOWN_INITIAL_CAPACITY = 16
private const val COOLDOWN_LOAD_FACTOR = 0.75f

/**
 * Bounded in-memory negative-cache cooldown keyed by `(entryId, chapterUrl)` so broken, timed-out,
 * or empty Podcasting 2.0 JSON chapter endpoints aren't re-fetched on every Reader/Player open.
 */
internal class PodcastChapterFetchCooldown(
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = DEFAULT_CHAPTER_COOLDOWN_MS,
    private val maxEntries: Int = MAX_CHAPTER_COOLDOWN_ENTRIES,
) {
    private val lock = Any()
    private val failedAtByKey =
        LinkedHashMap<String, Long>(COOLDOWN_INITIAL_CAPACITY, COOLDOWN_LOAD_FACTOR, true)

    fun isCoolingDown(entryId: String, chapterUrl: String): Boolean =
        synchronized(lock) {
            val key = buildKey(entryId, chapterUrl)
            val failedAt = failedAtByKey[key] ?: return false
            if (clockMs() - failedAt >= ttlMs) {
                failedAtByKey.remove(key)
                false
            } else {
                true
            }
        }

    fun recordMiss(entryId: String, chapterUrl: String) {
        synchronized(lock) {
            val key = buildKey(entryId, chapterUrl)
            if (key !in failedAtByKey) {
                while (failedAtByKey.size >= maxEntries) {
                    val eldestKey = failedAtByKey.entries.firstOrNull()?.key ?: break
                    failedAtByKey.remove(eldestKey)
                }
            }
            failedAtByKey[key] = clockMs()
        }
    }

    fun clear(entryId: String, chapterUrl: String) {
        synchronized(lock) { failedAtByKey.remove(buildKey(entryId, chapterUrl)) }
    }

    private fun buildKey(entryId: String, chapterUrl: String): String = "$entryId\u0000$chapterUrl"
}

internal val defaultPodcastChapterFetchCooldown = PodcastChapterFetchCooldown()

internal suspend fun fetchAndCachePodcastChaptersIfNeeded(
    dao: RocheDao,
    writeLock: DbWriteLock,
    publicWebFetcher: PublicWebFetcher,
    entryId: String,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
    cooldown: PodcastChapterFetchCooldown = defaultPodcastChapterFetchCooldown,
    writePriority: DbWritePriority = DbWritePriority.INTERACTIVE,
    isOffline: () -> Boolean = { false },
): Boolean {
    val existing = dao.getEntryById(entryId) ?: return false
    if (parseMetadataJsonChapters(existing.metadataJson).isNotEmpty()) return false
    val chapterUrl = extractPodcastChapterUrl(existing.metadataJson) ?: return false
    if (isOffline() || cooldown.isCoolingDown(entryId, chapterUrl)) return false

    val fetchResult =
        withTimeoutOrNull(PODCAST_CHAPTER_FETCH_TIMEOUT_MS) {
            publicWebFetcher.fetchJson(chapterUrl, maxBytes = MAX_PODCAST_CHAPTER_BYTES)
        }
    val rawJson =
        extractFetchedChapterJsonOrRecordMiss(fetchResult, cooldown, entryId, chapterUrl)
            ?: return false
    val parsedChapters = podcastParseJsonChapters(rawJson)
    if (parsedChapters.isEmpty()) {
        cooldown.recordMiss(entryId, chapterUrl)
        return false
    }
    val patchMeta =
        PodcastEpisodeMeta(
            chapters = parsedChapters,
            podcastindexChapterUrl = null,
            podcastindexTranscriptUrl = null,
            podcastindexTranscriptType = null,
            enclosureMimeType = null,
            enclosureFileSize = null,
            videoUrl = null,
        )
    val saved =
        writeLock.withWriteTx(dao, writePriority) {
            persistParsedPodcastChaptersInTx(dao, entryId, patchMeta, nodeId)
        }
    if (saved) {
        cooldown.clear(entryId, chapterUrl)
    }
    return saved
}

private fun extractFetchedChapterJsonOrRecordMiss(
    fetchResult: Result<String>?,
    cooldown: PodcastChapterFetchCooldown,
    entryId: String,
    chapterUrl: String,
): String? {
    if (fetchResult == null) {
        cooldown.recordMiss(entryId, chapterUrl)
        return null
    }
    return fetchResult.fold(
        onSuccess = { body ->
            if (body.isBlank()) {
                cooldown.recordMiss(entryId, chapterUrl)
                null
            } else {
                body
            }
        },
        onFailure = { err ->
            if (shouldRecordChapterFetchCooldown(err)) {
                cooldown.recordMiss(entryId, chapterUrl)
            }
            null
        },
    )
}

internal fun shouldRecordChapterFetchCooldown(error: Throwable): Boolean =
    error is HttpStatusException ||
        error is ResponseTooLargeException ||
        error is TimeoutCancellationException ||
        error is IllegalArgumentException

private suspend fun persistParsedPodcastChaptersInTx(
    dao: RocheDao,
    entryId: String,
    patchMeta: PodcastEpisodeMeta,
    nodeId: String,
): Boolean {
    val latest = dao.getEntryById(entryId)
    val nextMeta =
        latest
            ?.takeIf { parseMetadataJsonChapters(it.metadataJson).isEmpty() }
            ?.let {
                podcastBackfillMetadataJson(
                    existingMetadataJson = it.metadataJson,
                    meta = patchMeta,
                    playedDurationMs = null,
                    replaceVideoUrl = false,
                )
            }
    if (latest == null || nextMeta == null) return false
    val markDirty = latest.url?.let(::isSyncableItemUrl) == true
    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
    dao.upsertEntryPreservingMatchKey(
        latest.copy(
            metadataJson = nextMeta,
            updatedAt = nowUtcIso(),
            hlc = hlc,
            isLocalDirty = markDirty || latest.isLocalDirty,
        )
    )
    return true
}
