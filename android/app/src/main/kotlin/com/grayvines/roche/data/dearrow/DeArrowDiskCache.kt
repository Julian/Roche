package com.grayvines.roche.data.dearrow

import com.grayvines.roche.core.coreJson
import com.grayvines.roche.core.readBoundedText
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.writeBytesAtomicallyToFile
import java.io.File
import kotlinx.serialization.Serializable
import uniffi.roche_core.DeArrowBranding

private const val DISK_CACHE_VERSION = 1
internal const val MAX_DISK_BUCKETS = 512
private const val MAX_DISK_CACHE_CHARS = 8 * 1024 * 1024
private const val DISK_RETENTION_MS = 30L * 24L * 60L * 60L * 1000L
private const val CACHE_FILE_NAME = "dearrow_branding_cache.json"

@Serializable
internal data class PersistedDeArrowBranding(
    val videoId: String,
    val title: String? = null,
    val titleIsOriginal: Boolean = false,
    val thumbnailTimestamp: Double? = null,
    val thumbnailIsOriginal: Boolean = false,
    val thumbnailIsCrowdsourced: Boolean = false,
    val thumbnailUrl: String? = null,
) {
    fun toCore(): DeArrowBranding =
        DeArrowBranding(
            videoId = videoId,
            title = title,
            titleIsOriginal = titleIsOriginal,
            thumbnailTimestamp = thumbnailTimestamp,
            thumbnailIsOriginal = thumbnailIsOriginal,
            thumbnailIsCrowdsourced = thumbnailIsCrowdsourced,
            thumbnailUrl = thumbnailUrl,
        )

    companion object {
        fun fromCore(branding: DeArrowBranding): PersistedDeArrowBranding =
            PersistedDeArrowBranding(
                videoId = branding.videoId,
                title = branding.title,
                titleIsOriginal = branding.titleIsOriginal,
                thumbnailTimestamp = branding.thumbnailTimestamp,
                thumbnailIsOriginal = branding.thumbnailIsOriginal,
                thumbnailIsCrowdsourced = branding.thumbnailIsCrowdsourced,
                thumbnailUrl = branding.thumbnailUrl,
            )
    }
}

@Serializable
internal data class PersistedDeArrowBucket(
    val fetchedAtMs: Long,
    val notFound: Boolean = false,
    val entries: Map<String, PersistedDeArrowBranding> = emptyMap(),
)

@Serializable
private data class PersistedDeArrowEnvelope(
    val version: Int = DISK_CACHE_VERSION,
    val buckets: Map<String, PersistedDeArrowBucket> = emptyMap(),
)

internal class DeArrowDiskCache(
    private val cacheDir: File?,
    private val maxCacheChars: Int = MAX_DISK_CACHE_CHARS,
) {
    private val cacheFile: File?
        get() = cacheDir?.let { File(it, CACHE_FILE_NAME) }

    fun load(nowMs: Long = System.currentTimeMillis()): Map<String, PersistedDeArrowBucket> {
        val file = cacheFile?.takeIf { it.isFile } ?: return emptyMap()
        val parsed = runCatching {
            val raw = file.inputStream().use { input -> readBoundedText(input, maxCacheChars) }
            coreJson.decodeFromString(PersistedDeArrowEnvelope.serializer(), raw)
        }
            .getOrNull()
        if (parsed == null || parsed.version != DISK_CACHE_VERSION) {
            return emptyMap()
        }
        return pruneAndBoundBuckets(parsed.buckets, nowMs)
    }

    fun save(
        buckets: Map<String, PersistedDeArrowBucket>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val dir = cacheDir ?: return
        val target = File(dir, CACHE_FILE_NAME)
        val ordered = pruneAndSortBuckets(buckets, nowMs)
        runCatchingIgnoring {
            val encoded = encodeWithinCharLimit(ordered)
            writeBytesAtomicallyToFile(encoded.toByteArray(Charsets.UTF_8), target)
        }
    }

    private fun encodeWithinCharLimit(
        newestFirst: List<Map.Entry<String, PersistedDeArrowBucket>>
    ): String {
        val full = encodeBuckets(newestFirst)
        if (full.length <= maxCacheChars) {
            return full
        }
        var low = 0
        var high = newestFirst.size
        var bestEncoded = encodeBuckets(emptyList())
        while (low < high) {
            val mid = low + (high - low + 1) / 2
            val candidate = encodeBuckets(newestFirst.subList(0, mid))
            if (candidate.length <= maxCacheChars) {
                bestEncoded = candidate
                low = mid
            } else {
                high = mid - 1
            }
        }
        return bestEncoded
    }

    private fun encodeBuckets(entries: List<Map.Entry<String, PersistedDeArrowBucket>>): String =
        coreJson.encodeToString(
            PersistedDeArrowEnvelope.serializer(),
            PersistedDeArrowEnvelope(
                version = DISK_CACHE_VERSION,
                buckets = entries.associate { it.key to it.value },
            ),
        )

    private fun pruneAndSortBuckets(
        buckets: Map<String, PersistedDeArrowBucket>,
        nowMs: Long,
    ): List<Map.Entry<String, PersistedDeArrowBucket>> =
        buckets.entries
            .filter { (_, bucket) ->
                val ageMs = nowMs - bucket.fetchedAtMs
                ageMs in 0L..DISK_RETENTION_MS
            }
            .sortedByDescending { it.value.fetchedAtMs }
            .take(MAX_DISK_BUCKETS)

    private fun pruneAndBoundBuckets(
        buckets: Map<String, PersistedDeArrowBucket>,
        nowMs: Long,
    ): Map<String, PersistedDeArrowBucket> =
        pruneAndSortBuckets(buckets, nowMs).associate { it.key to it.value }
}
