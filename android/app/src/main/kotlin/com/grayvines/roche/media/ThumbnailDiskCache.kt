package com.grayvines.roche.media

import com.grayvines.roche.core.moveFileAtomically
import com.grayvines.roche.core.resolveSafeChildFile
import com.grayvines.roche.core.runCatchingIgnoring
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ThumbnailDiskCache(
    internal val cacheDir: File?,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val maxFiles: Int = MAX_DISK_CACHED_FILES,
    private val maxBytes: Long = MAX_DISK_CACHE_BYTES,
) {
    private val layout = MediaStorageLayout(cacheDir)
    private val keyLocks = KeyedMutexMap()
    private val diskWriteLock = Any()
    private var estimatedDiskFileCount: Int = -1
    private var writesSinceLastPrune: Int = 0

    internal suspend fun <T> withKeyLock(lockKey: String, block: suspend () -> T): T =
        keyLocks.withKeyLock(lockKey, block)

    internal fun findCachedFile(mediaId: String): File? =
        findDiskCachedThumbnailFile(cacheDir, mediaId)

    internal fun createStagingFile(fileKey: String): File? = layout.stagingThumbnailFile(fileKey)

    internal fun commitStagedFile(
        fileKey: String,
        tmpFile: File,
        timestampMs: Long = clockMs(),
    ): File? {
        val thumbsDir = layout.resolveOrCreateThumbnailsDir() ?: return null
        return commitStagedFileLocked(thumbsDir, fileKey, tmpFile, timestampMs)
    }

    internal suspend fun writeBytes(
        mediaOrUrl: String,
        bytes: ByteArray,
    ): File? {
        if (cacheDir == null || bytes.isEmpty() || bytes.size > MAX_THUMBNAIL_BYTES) return null
        val fileKey = diskCacheKey(mediaOrUrl)
        return withKeyLock(fileKey) {
            withContext(Dispatchers.IO) {
                writeStagedAndCommit(fileKey) { tmpFile -> tmpFile.writeBytes(bytes) }
            }
        }
    }

    internal suspend fun copyFromFile(
        mediaOrUrl: String,
        sourceFile: File,
    ): File? {
        if (
            cacheDir == null || !sourceFile.isFile || sourceFile.length() !in 1..MAX_THUMBNAIL_BYTES
        ) {
            return null
        }
        val fileKey = diskCacheKey(mediaOrUrl)
        return withKeyLock(fileKey) {
            withContext(Dispatchers.IO) {
                writeStagedAndCommit(fileKey) { tmpFile ->
                    sourceFile.copyTo(tmpFile, overwrite = true)
                }
            }
        }
    }

    internal fun touchFile(file: File, timestampMs: Long = clockMs()) {
        runCatchingIgnoring { file.setLastModified(timestampMs) }
    }

    internal fun deleteCorruptFile(file: File) {
        synchronized(diskWriteLock) {
            val deleted = file.exists() && runCatching { file.delete() }.getOrDefault(false)
            if (deleted && estimatedDiskFileCount > 0) {
                estimatedDiskFileCount--
            }
        }
    }

    private fun writeStagedAndCommit(fileKey: String, populateTmp: (File) -> Unit): File? {
        val tmpFile = createStagingFile(fileKey) ?: return null
        return try {
            populateTmp(tmpFile)
            if (tmpFile.isFile && tmpFile.length() in 1..MAX_THUMBNAIL_BYTES) {
                commitStagedFile(fileKey, tmpFile)
            } else {
                null
            }
        } finally {
            if (tmpFile.exists()) {
                runCatchingIgnoring { tmpFile.delete() }
            }
        }
    }

    private fun commitStagedFileLocked(
        thumbsDir: File,
        fileKey: String,
        tmpFile: File,
        timestampMs: Long,
    ): File? =
        synchronized(diskWriteLock) {
            val targetFile = resolveSafeChildFile(thumbsDir, fileKey)
            val existedBefore = targetFile.isFile
            try {
                runCatching { moveFileAtomically(tmpFile, targetFile) }
                    .onFailure { tmpFile.copyTo(targetFile, overwrite = true) }
            } finally {
                if (tmpFile.exists()) {
                    runCatchingIgnoring { tmpFile.delete() }
                }
            }
            targetFile.setLastModified(timestampMs)
            updateCountsAndPruneLocked(thumbsDir, existedBefore)
            targetFile.takeIf { it.isFile && it.length() in 1..MAX_THUMBNAIL_BYTES }
        }

    private fun updateCountsAndPruneLocked(thumbsDir: File, existedBefore: Boolean) {
        if (estimatedDiskFileCount < 0) {
            estimatedDiskFileCount =
                thumbsDir.listFiles()?.count { it.isFile && !it.name.endsWith(MEDIA_TMP_SUFFIX) }
                    ?: 1
        } else if (!existedBefore) {
            estimatedDiskFileCount++
        }
        writesSinceLastPrune++
        if (estimatedDiskFileCount > maxFiles || writesSinceLastPrune >= PRUNE_WRITE_INTERVAL) {
            estimatedDiskFileCount = pruneThumbnailDiskCacheFiles(thumbsDir, maxFiles, maxBytes)
            writesSinceLastPrune = 0
        }
    }

    internal companion object {
        internal const val MAX_DISK_CACHED_FILES = 512
        internal const val MAX_DISK_CACHE_BYTES = 64L * 1024L * 1024L
        internal const val MAX_THUMBNAIL_BYTES = 10L * 1024L * 1024L
        private const val PRUNE_WRITE_INTERVAL = 32
    }
}

internal fun findDiskCachedThumbnailFile(cacheDir: File?, mediaId: String): File? =
    MediaStorageLayout(cacheDir).thumbnailFile(diskCacheKey(mediaId))?.takeIf {
        it.isFile && it.length() in 1..ThumbnailDiskCache.MAX_THUMBNAIL_BYTES
    }

internal fun pruneThumbnailDiskCacheFiles(
    thumbsDir: File,
    maxFiles: Int = ThumbnailDiskCache.MAX_DISK_CACHED_FILES,
    maxBytes: Long = ThumbnailDiskCache.MAX_DISK_CACHE_BYTES,
): Int {
    val files =
        thumbsDir.listFiles()?.filter { it.isFile && !it.name.endsWith(MEDIA_TMP_SUFFIX) }
            ?: return 0
    var remainingCount = files.size
    var totalBytes = files.sumOf { it.length() }
    if (remainingCount <= maxFiles && totalBytes <= maxBytes) return remainingCount

    val sortedOldestFirst =
        files.sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
    for (file in sortedOldestFirst) {
        if (remainingCount <= maxFiles && totalBytes <= maxBytes) break
        val fileLen = file.length()
        if (file.delete() || !file.exists()) {
            remainingCount--
            totalBytes = (totalBytes - fileLen).coerceAtLeast(0L)
        }
    }
    return remainingCount
}
