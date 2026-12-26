package com.grayvines.roche.data.dearrow

import com.grayvines.roche.core.BoundedJsonDiskCache
import java.io.File
import kotlinx.serialization.Serializable
import uniffi.roche_core.DeArrowBranding

private const val DISK_CACHE_VERSION = 1
private const val MAX_DISK_BUCKETS = 512
private const val MAX_DISK_CACHE_CHARS = 8 * 1024 * 1024
private const val DISK_RETENTION_MS = 30L * 24L * 60L * 60L * 1000L
private const val CACHE_FILE_NAME = "dearrow_branding_cache.json"
private const val BUCKETS_FIELD_NAME = "buckets"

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

internal class DeArrowDiskCache(
    cacheDir: File?,
    maxCacheChars: Int = MAX_DISK_CACHE_CHARS,
) {
    private val store =
        BoundedJsonDiskCache(
            cacheDir = cacheDir,
            fileName = CACHE_FILE_NAME,
            version = DISK_CACHE_VERSION,
            entriesFieldName = BUCKETS_FIELD_NAME,
            valueSerializer = PersistedDeArrowBucket.serializer(),
            maxEntries = MAX_DISK_BUCKETS,
            maxCacheChars = maxCacheChars,
            timestampMs = { it.fetchedAtMs },
            maxAgeMs = { DISK_RETENTION_MS },
        )

    fun load(nowMs: Long = System.currentTimeMillis()): Map<String, PersistedDeArrowBucket> =
        store.load(nowMs)

    fun save(
        buckets: Map<String, PersistedDeArrowBucket>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        store.save(buckets, nowMs)
    }
}
