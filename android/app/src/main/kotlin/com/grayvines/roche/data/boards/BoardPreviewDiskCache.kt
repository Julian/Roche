package com.grayvines.roche.data.boards

import com.grayvines.roche.core.BoundedJsonDiskCache
import java.io.File
import kotlinx.serialization.Serializable

private const val PREVIEW_DISK_CACHE_VERSION = 1
private const val MAX_PREVIEW_DISK_ENTRIES = 512
private const val MAX_PREVIEW_DISK_CACHE_CHARS = 1 * 1024 * 1024
private const val PREVIEW_CACHE_FILE_NAME = "board_link_preview_cache.json"
private const val ENTRIES_FIELD_NAME = "entries"
internal const val PREVIEW_POSITIVE_STALE_TTL_MS = 24L * 60L * 60L * 1000L
internal const val PREVIEW_AUTHORITATIVE_EMPTY_TTL_MS = 2L * 60L * 60L * 1000L

@Serializable
internal data class PersistedBoardPreview(
    val fetchedAtMs: Long,
    val thumbnailUrl: String? = null,
)

internal class BoardPreviewDiskCache(
    cacheDir: File?,
    maxCacheChars: Int = MAX_PREVIEW_DISK_CACHE_CHARS,
) {
    private val store =
        BoundedJsonDiskCache(
            cacheDir = cacheDir,
            fileName = PREVIEW_CACHE_FILE_NAME,
            version = PREVIEW_DISK_CACHE_VERSION,
            entriesFieldName = ENTRIES_FIELD_NAME,
            valueSerializer = PersistedBoardPreview.serializer(),
            maxEntries = MAX_PREVIEW_DISK_ENTRIES,
            maxCacheChars = maxCacheChars,
            timestampMs = { it.fetchedAtMs },
            maxAgeMs = { entry ->
                if (entry.thumbnailUrl != null) {
                    PREVIEW_POSITIVE_STALE_TTL_MS
                } else {
                    PREVIEW_AUTHORITATIVE_EMPTY_TTL_MS
                }
            },
        )

    fun load(nowMs: Long = System.currentTimeMillis()): Map<String, PersistedBoardPreview> =
        store.load(nowMs)

    fun save(
        entries: Map<String, PersistedBoardPreview>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        store.save(entries, nowMs)
    }
}
