package com.grayvines.roche.media

import com.grayvines.roche.core.resolveSafeChildFile
import com.grayvines.roche.core.sanitizeCacheFileName
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val ITEMS_SUBDIR = "items"
internal const val ITEM_IMAGES_SUBDIR = "images"
internal const val LEGACY_THUMBNAILS_SUBDIR = "thumbnails"
internal const val AUDIO_ENCLOSURE_FILE_NAME = "audio_enclosure"
internal const val SHARED_PDF_FILENAME = "shared_document.pdf"
internal const val MEDIA_TMP_SUFFIX = ".tmp"

/**
 * Single source of truth for Roche's on-disk offline media layout (`items/<id>/...` and
 * `items/<id>/images/<key>`), enforcing safe child resolution against path traversal everywhere.
 */
class MediaStorageLayout(val rootDir: File?) {
    val itemsDir: File?
        get() = rootDir?.let { File(it, ITEMS_SUBDIR) }

    internal val legacyThumbnailsDir: File?
        get() = rootDir?.let { File(it, LEGACY_THUMBNAILS_SUBDIR) }

    fun allowedAudioDirs(): List<File> = listOfNotNull(itemsDir)

    internal fun itemDir(itemId: String, create: Boolean = false): File? = runCatching {
        val itemsRoot = itemsDir ?: return null
        if (create) {
            itemsRoot.mkdirs()
        } else if (!itemsRoot.exists()) {
            return null
        }
        val dir = resolveSafeChildFile(itemsRoot, itemId)
        if (create) {
            dir.mkdirs()
        }
        dir
    }
        .getOrNull()

    internal fun strictItemDir(itemId: String, create: Boolean = false): File? {
        val trimmed = itemId.trim()
        if (trimmed.isEmpty()) return null
        val safeId = runCatching { sanitizeCacheFileName(trimmed) }.getOrNull() ?: return null
        if (safeId != trimmed) return null
        return itemDir(safeId, create = create)
    }

    internal fun itemMediaFile(
        itemId: String,
        fileName: String,
        createParent: Boolean = false,
    ): File? = runCatching {
        val dir = itemDir(itemId, create = createParent) ?: return null
        resolveSafeChildFile(dir, fileName)
    }
        .getOrNull()

    internal fun itemImagesDir(itemId: String, create: Boolean = false): File? = runCatching {
        val dir = itemDir(itemId, create = create) ?: return null
        val imagesDir = File(dir, ITEM_IMAGES_SUBDIR)
        if (create) {
            imagesDir.mkdirs()
        } else if (!imagesDir.exists()) {
            return null
        }
        imagesDir
    }
        .getOrNull()

    internal fun itemImageFile(
        itemId: String,
        fileKey: String,
        createParent: Boolean = false,
    ): File? = runCatching {
        val dir = itemImagesDir(itemId, create = createParent) ?: return null
        resolveSafeChildFile(dir, fileKey)
    }
        .getOrNull()

    internal fun stagingItemImageFile(itemId: String, fileKey: String): File? {
        val targetFile = itemImageFile(itemId, fileKey, createParent = true) ?: return null
        return File(
            targetFile.parentFile,
            "${targetFile.name}.${System.nanoTime()}$MEDIA_TMP_SUFFIX",
        )
    }

    internal fun audioEnclosureFile(itemId: String, createParent: Boolean = false): File? =
        itemMediaFile(
            itemId = itemId,
            fileName = AUDIO_ENCLOSURE_FILE_NAME,
            createParent = createParent,
        )

    internal fun sharedPdfFile(itemId: String, createParent: Boolean = false): File? = runCatching {
        val dir = strictItemDir(itemId, create = createParent) ?: return null
        val target = File(dir, SHARED_PDF_FILENAME).canonicalFile
        check(target.parentFile == dir.canonicalFile) {
            "Resolved PDF path escapes item directory"
        }
        target
    }
        .getOrNull()
}

/**
 * Deletes the legacy pre-Coil custom thumbnail disk cache directory (`offline_media/thumbnails/`)
 * so upgrading users do not retain orphaned disk files while preserving `offline_media/items/`.
 */
internal fun cleanupLegacyThumbnailCacheDir(offlineCacheRoot: File?): Boolean {
    val legacyDir = MediaStorageLayout(offlineCacheRoot).legacyThumbnailsDir ?: return false
    if (!legacyDir.exists()) return false
    return runCatching { legacyDir.deleteRecursively() }.getOrDefault(false)
}

/** Reference-counted per-key coroutine mutex map that evicts idle entries automatically. */
internal class KeyedMutexMap {
    private val guard = Any()
    private val locks = HashMap<String, Entry>()

    private class Entry {
        val mutex = Mutex()
        var waiters: Int = 0
    }

    internal suspend fun <T> withKeyLock(key: String, block: suspend () -> T): T {
        val entry =
            synchronized(guard) {
                val existing = locks.getOrPut(key) { Entry() }
                existing.waiters++
                existing
            }
        return try {
            entry.mutex.withLock { block() }
        } finally {
            synchronized(guard) {
                entry.waiters--
                if (entry.waiters == 0) {
                    locks.remove(key, entry)
                }
            }
        }
    }
}
