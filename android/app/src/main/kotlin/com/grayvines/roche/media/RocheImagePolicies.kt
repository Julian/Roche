package com.grayvines.roche.media

import androidx.collection.LruCache
import com.grayvines.roche.core.isHttpsUrl
import com.grayvines.roche.data.feeds.EPUB_COVER_IMAGE_FILE_KEY
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

internal const val MAX_BITMAP_DIMENSION_PX = 2_048
internal const val TARGET_FAVICON_PX = 128
internal const val TARGET_THUMBNAIL_PX = 256
internal const val TARGET_GRID_COVER_PX = 512
internal const val TARGET_INLINE_IMAGE_PX = 1_440
internal const val MAX_CONCURRENT_IMAGE_LOADS = 4
internal const val FAILED_RETRY_COOLDOWN_MS = 60_000L
internal const val COIL_MEMORY_CACHE_MAX_BYTES = 36L * 1024L * 1024L
internal const val COIL_DISK_CACHE_MAX_BYTES = 64L * 1024L * 1024L
internal const val COIL_DISK_CACHE_SUBDIR = "coil_image_cache"
private const val MAX_FAILED_KEYS = 256
private const val MAX_FAVICON_WINNERS = 1_024
private const val SAFE_SERVER_MEDIA_PUNCTUATION = "-_."

/**
 * Strongly typed image request models enforced across Roche's Coil 3 pipeline.
 *
 * Separating [PublicImage], [ServerMediaImage], [EpubAssetImage], and [LocalOfflineCover] ensures
 * external article/favicon requests can never fall through to the authenticated Tailnet server API
 * and EPUB inline/cover assets read strictly from local cached storage without network calls, while
 * carrying optional [offlineItemId] metadata for zero-network offline local-file precedence.
 */
sealed interface RocheImageModel {
    val offlineItemId: String?
    val diskCacheKey: String
    val cooldownKey: String

    data class PublicImage(
        val url: String,
        override val offlineItemId: String? = null,
        val retryAttempt: Int = 0,
    ) : RocheImageModel {
        override val diskCacheKey: String
            get() = "$PUBLIC_DISK_KEY_PREFIX$url"

        override val cooldownKey: String
            get() = url
    }

    data class ServerMediaImage(
        val mediaId: String,
        override val offlineItemId: String? = null,
    ) : RocheImageModel {
        override val diskCacheKey: String
            get() = "$SERVER_DISK_KEY_PREFIX$mediaId"

        override val cooldownKey: String
            get() = mediaId

        init {
            require(isSafeServerMediaId(mediaId)) { "Invalid server media ID" }
        }
    }

    data class EpubAssetImage(
        val epubFilePath: String,
        val archivePath: String,
        val epubFingerprint: String,
        override val offlineItemId: String? = null,
        val retryAttempt: Int = 0,
    ) : RocheImageModel {
        override val diskCacheKey: String
            get() =
                "$EPUB_ASSET_KEY_PREFIX|$epubFilePath|$epubFingerprint|$archivePath|r=$retryAttempt"

        override val cooldownKey: String
            get() = "$EPUB_ASSET_KEY_PREFIX|$epubFilePath|$epubFingerprint|$archivePath"
    }

    data class LocalOfflineCover(
        override val offlineItemId: String,
        val fileKey: String = EPUB_COVER_IMAGE_FILE_KEY,
    ) : RocheImageModel {
        override val diskCacheKey: String
            get() = "$LOCAL_OFFLINE_COVER_KEY_PREFIX|$offlineItemId|$fileKey"

        override val cooldownKey: String
            get() = diskCacheKey

        init {
            require(offlineItemId.isNotBlank()) { "Offline item ID cannot be blank" }
            require(isSafeServerMediaId(fileKey)) { "Invalid offline cover file key" }
        }
    }

    private companion object {
        private const val PUBLIC_DISK_KEY_PREFIX = "public:"
        private const val SERVER_DISK_KEY_PREFIX = "server:"
        private const val EPUB_ASSET_KEY_PREFIX = "epub-asset"
        private const val LOCAL_OFFLINE_COVER_KEY_PREFIX = "local-cover"
    }
}

internal fun resolveImageModel(
    rawKey: String?,
    allowServerMedia: Boolean,
    offlineItemId: String? = null,
    retryAttempt: Int = 0,
): RocheImageModel? {
    val clean = rawKey?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val normalizedOfflineId = offlineItemId?.trim()?.takeIf { it.isNotEmpty() }
    return when {
        isHttpsUrl(clean) ->
            RocheImageModel.PublicImage(
                url = clean,
                offlineItemId = normalizedOfflineId,
                retryAttempt = retryAttempt,
            )
        allowServerMedia && isSafeServerMediaId(clean) ->
            RocheImageModel.ServerMediaImage(mediaId = clean, offlineItemId = normalizedOfflineId)
        else -> null
    }
}

internal fun buildEntryImageModels(
    leadingPublicUrls: List<String?> = emptyList(),
    serverMediaId: String? = null,
    fallbackPublicUrls: List<String?> = emptyList(),
    offlineItemId: String? = null,
    includeLocalOfflineCover: Boolean = false,
): List<RocheImageModel> = buildList {
    val normalizedOfflineId = offlineItemId?.trim()?.takeIf { it.isNotEmpty() }
    leadingPublicUrls.forEach { url ->
        resolveImageModel(url, allowServerMedia = false, offlineItemId = normalizedOfflineId)
            ?.let(::add)
    }
    resolveImageModel(serverMediaId, allowServerMedia = true, offlineItemId = normalizedOfflineId)
        ?.let(::add)
    fallbackPublicUrls.forEach { url ->
        resolveImageModel(url, allowServerMedia = false, offlineItemId = normalizedOfflineId)
            ?.let(::add)
    }
    if (includeLocalOfflineCover && normalizedOfflineId != null) {
        add(RocheImageModel.LocalOfflineCover(offlineItemId = normalizedOfflineId))
    }
}
    .distinct()

internal fun buildPublicImageModels(
    urls: List<String?>,
    offlineItemId: String? = null,
): List<RocheImageModel> =
    buildEntryImageModels(leadingPublicUrls = urls, offlineItemId = offlineItemId)

internal fun normalizeFaviconCandidates(candidates: List<String>): List<String> =
    candidates.mapNotNull { it.trim().takeIf(::isHttpsUrl) }.distinct()

internal fun isSafeServerMediaId(candidate: String): Boolean {
    if (candidate.isEmpty() || candidate == "." || candidate.contains("..")) return false
    return candidate.all(::isSafeServerMediaIdChar)
}

private fun isSafeServerMediaIdChar(ch: Char): Boolean =
    ch.isAsciiLetterOrDigit() || ch in SAFE_SERVER_MEDIA_PUNCTUATION

private fun Char.isAsciiLetterOrDigit(): Boolean =
    this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

internal class ImageCooldownException(key: String) :
    IOException("Image load in retry cooldown: $key")

internal class ServerMediaUnavailableException(mediaId: String) :
    IOException("Roche server unavailable for media: $mediaId")

/**
 * Bounded negative-cache tracking transient image load failures so scrolling does not hammer dead
 * hosts or 404 URLs, while supporting explicit tap-to-retry clearing via [clear].
 */
internal class ImageFailureTracker(
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val cooldownMs: Long = FAILED_RETRY_COOLDOWN_MS,
) {
    private val failedKeys = ConcurrentHashMap<String, Long>()

    fun isRecentlyFailed(key: String): Boolean {
        val cleanKey = key.trim()
        val failedAt = failedKeys[cleanKey] ?: return false
        val elapsed = clockMs() - failedAt
        return if (elapsed in 0L..<cooldownMs) {
            true
        } else {
            failedKeys.remove(cleanKey, failedAt)
            false
        }
    }

    fun recordFailure(key: String) {
        val cleanKey = key.trim()
        if (cleanKey.isEmpty()) return
        val now = clockMs()
        if (failedKeys.size >= MAX_FAILED_KEYS && !failedKeys.containsKey(cleanKey)) {
            failedKeys.entries.removeIf { now - it.value >= cooldownMs }
            if (failedKeys.size >= MAX_FAILED_KEYS) {
                failedKeys.keys.firstOrNull()?.let { failedKeys.remove(it) }
            }
        }
        failedKeys[cleanKey] = now
    }

    fun clear(key: String) {
        val cleanKey = key.trim()
        if (cleanKey.isNotEmpty()) {
            failedKeys.remove(cleanKey)
        }
    }
}

/**
 * Thread-safe bounded LRU memorizing the winning favicon URL for each ordered candidate list so
 * scrolling or RAM eviction reloads the known-working icon directly from Coil's memory/disk cache
 * without re-probing earlier 404 candidates.
 */
internal class FaviconWinnerCache(maxEntries: Int = MAX_FAVICON_WINNERS) {
    private val lock = Any()
    private val winners = LruCache<List<String>, String>(maxEntries)

    fun rememberWinner(candidates: List<String>, winnerUrl: String) {
        val clean = normalizeFaviconCandidates(candidates)
        val cleanWinner = winnerUrl.trim()
        if (clean.isEmpty() || cleanWinner !in clean) return
        synchronized(lock) { winners.put(clean, cleanWinner) }
    }

    fun clearIfMatches(candidates: List<String>, url: String) {
        val clean = normalizeFaviconCandidates(candidates)
        val cleanUrl = url.trim()
        if (clean.isEmpty() || cleanUrl.isEmpty()) return
        synchronized(lock) {
            if (winners[clean] == cleanUrl) {
                winners.remove(clean)
            }
        }
    }

    fun orderedCandidates(candidates: List<String>): List<String> {
        val clean = normalizeFaviconCandidates(candidates)
        if (clean.size <= 1) return clean
        val winner = synchronized(lock) { winners[clean] } ?: return clean
        return if (winner in clean) {
            buildList(clean.size) {
                add(winner)
                clean.forEach { if (it != winner) add(it) }
            }
        } else {
            clean
        }
    }
}
