package com.grayvines.roche.data.boards

import com.grayvines.roche.core.coreJson
import com.grayvines.roche.core.readBoundedText
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.writeBytesAtomicallyToFile
import java.io.File
import kotlinx.serialization.Serializable

private const val PREVIEW_DISK_CACHE_VERSION = 1
internal const val MAX_PREVIEW_DISK_ENTRIES = 512
private const val MAX_PREVIEW_DISK_CACHE_CHARS = 1 * 1024 * 1024
private const val PREVIEW_CACHE_FILE_NAME = "board_link_preview_cache.json"
internal const val PREVIEW_POSITIVE_STALE_TTL_MS = 24L * 60L * 60L * 1000L
internal const val PREVIEW_AUTHORITATIVE_EMPTY_TTL_MS = 2L * 60L * 60L * 1000L

@Serializable
internal data class PersistedBoardPreview(
    val fetchedAtMs: Long,
    val thumbnailUrl: String? = null,
)

@Serializable
private data class PersistedBoardPreviewEnvelope(
    val version: Int = PREVIEW_DISK_CACHE_VERSION,
    val entries: Map<String, PersistedBoardPreview> = emptyMap(),
)

internal class BoardPreviewDiskCache(
    private val cacheDir: File?,
    private val maxCacheChars: Int = MAX_PREVIEW_DISK_CACHE_CHARS,
) {
    private val cacheFile: File?
        get() = cacheDir?.let { File(it, PREVIEW_CACHE_FILE_NAME) }

    fun load(nowMs: Long = System.currentTimeMillis()): Map<String, PersistedBoardPreview> {
        val file = cacheFile?.takeIf { it.isFile } ?: return emptyMap()
        val parsed = runCatching {
            val raw = file.inputStream().use { input -> readBoundedText(input, maxCacheChars) }
            coreJson.decodeFromString(PersistedBoardPreviewEnvelope.serializer(), raw)
        }
            .getOrNull()
        if (parsed == null || parsed.version != PREVIEW_DISK_CACHE_VERSION) {
            return emptyMap()
        }
        return pruneAndBoundEntries(parsed.entries, nowMs)
    }

    fun save(
        entries: Map<String, PersistedBoardPreview>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val dir = cacheDir ?: return
        val target = File(dir, PREVIEW_CACHE_FILE_NAME)
        val ordered = pruneAndSortEntries(entries, nowMs)
        runCatchingIgnoring {
            val encoded = encodeWithinCharLimit(ordered)
            writeBytesAtomicallyToFile(encoded.toByteArray(Charsets.UTF_8), target)
        }
    }

    private fun encodeWithinCharLimit(
        newestFirst: List<Map.Entry<String, PersistedBoardPreview>>
    ): String {
        val full = encodeEntries(newestFirst)
        if (full.length <= maxCacheChars) return full
        var low = 0
        var high = newestFirst.size
        var bestEncoded = encodeEntries(emptyList())
        while (low < high) {
            val mid = low + (high - low + 1) / 2
            val candidate = encodeEntries(newestFirst.subList(0, mid))
            if (candidate.length <= maxCacheChars) {
                bestEncoded = candidate
                low = mid
            } else {
                high = mid - 1
            }
        }
        return bestEncoded
    }

    private fun encodeEntries(entries: List<Map.Entry<String, PersistedBoardPreview>>): String =
        coreJson.encodeToString(
            PersistedBoardPreviewEnvelope.serializer(),
            PersistedBoardPreviewEnvelope(
                version = PREVIEW_DISK_CACHE_VERSION,
                entries = entries.associate { it.key to it.value },
            ),
        )

    private fun pruneAndSortEntries(
        entries: Map<String, PersistedBoardPreview>,
        nowMs: Long,
    ): List<Map.Entry<String, PersistedBoardPreview>> =
        entries.entries
            .filter { (_, entry) ->
                val ageMs = nowMs - entry.fetchedAtMs
                val maxAge =
                    if (entry.thumbnailUrl != null) {
                        PREVIEW_POSITIVE_STALE_TTL_MS
                    } else {
                        PREVIEW_AUTHORITATIVE_EMPTY_TTL_MS
                    }
                ageMs in 0L..maxAge
            }
            .sortedByDescending { it.value.fetchedAtMs }
            .take(MAX_PREVIEW_DISK_ENTRIES)

    private fun pruneAndBoundEntries(
        entries: Map<String, PersistedBoardPreview>,
        nowMs: Long,
    ): Map<String, PersistedBoardPreview> =
        pruneAndSortEntries(entries, nowMs).associate { it.key to it.value }
}
