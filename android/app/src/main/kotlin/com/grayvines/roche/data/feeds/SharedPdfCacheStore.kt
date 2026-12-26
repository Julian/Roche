package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.PDF_MAGIC_BYTES
import com.grayvines.roche.core.copyStreamBounded
import com.grayvines.roche.core.hasPdfMagicHeader
import com.grayvines.roche.core.moveFileAtomically
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.media.MEDIA_TMP_SUFFIX
import com.grayvines.roche.media.MediaStorageLayout
import com.grayvines.roche.media.SHARED_PDF_FILENAME
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val MAX_SHARED_PDF_BYTES = 50L * 1024L * 1024L
internal const val MAX_TOTAL_SHARED_PDF_BYTES = 250L * 1024L * 1024L

/**
 * Serializes shared-PDF staging, validation, and disk-quota enforcement under an instance-owned
 * [Mutex] so concurrent share intents share one write barrier without silent per-call locks.
 */
internal class SharedPdfCacheStore(
    private val cacheDir: File?,
    private val writeMutex: Mutex = Mutex(),
) {
    internal suspend fun copyStreamToCache(
        dao: RocheDao,
        writeLock: DbWriteLock,
        itemId: String,
        stream: InputStream,
        allowOverwriteExisting: Boolean = false,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val copied =
                if (cacheDir == null) {
                    runCatchingIgnoring { stream.close() }
                    false
                } else {
                    writeToItemDir(
                        itemId = itemId,
                        stream = stream,
                        allowOverwriteExisting = allowOverwriteExisting,
                    )
                }
            if (copied) {
                writeLock.withBackgroundLock { dao.updateItemCachedOffline(itemId, true) }
            }
            copied
        }

    internal suspend fun writeToItemDir(
        itemId: String,
        stream: InputStream,
        allowOverwriteExisting: Boolean = false,
        maxTotalPdfBytes: Long = MAX_TOTAL_SHARED_PDF_BYTES,
    ): Boolean = runSuspendCatching {
        val rootDir = cacheDir
        if (rootDir == null) {
            runCatchingIgnoring { stream.close() }
            false
        } else {
            stream.use { input ->
                writeMutex.withLock {
                    writeSharedPdfStreamLocked(
                        rootDir = rootDir,
                        itemId = itemId,
                        input = input,
                        allowOverwriteExisting = allowOverwriteExisting,
                        maxTotalPdfBytes = maxTotalPdfBytes,
                    )
                }
            }
        }
    }
        .getOrDefault(false)

    private fun writeSharedPdfStreamLocked(
        rootDir: File,
        itemId: String,
        input: InputStream,
        allowOverwriteExisting: Boolean,
        maxTotalPdfBytes: Long,
    ): Boolean {
        val layout = MediaStorageLayout(rootDir)
        val targetFile = layout.sharedPdfFile(itemId, createParent = true) ?: return false
        val itemDir = targetFile.parentFile ?: return false
        val itemsRoot = layout.itemsDir ?: return false
        if (!allowOverwriteExisting && targetFile.exists()) return false
        val existingBytes = totalCachedPdfBytes(itemsRoot, excludeFile = targetFile)
        val remainingQuota = (maxTotalPdfBytes - existingBytes).coerceAtLeast(0L)
        val effectiveMaxBytes = minOf(MAX_SHARED_PDF_BYTES, remainingQuota)
        return effectiveMaxBytes > 0L &&
            writeBoundedTempPdfAndMove(input, itemDir, targetFile, effectiveMaxBytes)
    }

    private fun writeBoundedTempPdfAndMove(
        input: InputStream,
        itemDir: File,
        targetFile: File,
        maxBytes: Long,
    ): Boolean {
        val header = readAndValidatePdfHeader(input, maxBytes)
        val tempFile = File(itemDir, "$SHARED_PDF_FILENAME.${System.nanoTime()}$MEDIA_TMP_SUFFIX")
        return try {
            tempFile.outputStream().use { output ->
                output.write(header)
                val remainingBytes = copyStreamBounded(input, output, maxBytes - header.size)
                checkNotNull(remainingBytes) { "Shared PDF exceeds storage limit" }
            }
            moveFileAtomically(tempFile, targetFile)
            true
        } finally {
            if (tempFile.exists()) {
                tempFile.delete()
            }
        }
    }

    private fun totalCachedPdfBytes(itemsRoot: File, excludeFile: File? = null): Long {
        val excludedCanonical = excludeFile?.canonicalPath
        var total = 0L
        itemsRoot.listFiles().orEmpty().forEach { itemDir ->
            if (itemDir.isDirectory) {
                itemDir.listFiles().orEmpty().forEach { file ->
                    val isPdf = file.isFile && file.name.endsWith(".pdf", ignoreCase = true)
                    if (isPdf && file.canonicalPath != excludedCanonical) {
                        total += file.length().coerceAtLeast(0L)
                    }
                }
            }
        }
        return total
    }

    private fun readAndValidatePdfHeader(input: InputStream, maxBytes: Long): ByteArray {
        check(maxBytes >= PDF_MAGIC_BYTES.size.toLong()) { "Shared PDF exceeds storage limit" }
        val header = ByteArray(PDF_MAGIC_BYTES.size)
        var headerRead = 0
        while (headerRead < header.size) {
            val read = input.read(header, headerRead, header.size - headerRead)
            if (read == -1) break
            if (read > 0) {
                headerRead += read
            }
        }
        check(hasPdfMagicHeader(header, headerRead)) {
            "Shared stream is not a valid PDF document"
        }
        return header
    }
}

internal suspend fun writeSharedPdfToItemDir(
    rootDir: File,
    itemId: String,
    stream: InputStream,
    allowOverwriteExisting: Boolean = false,
    maxTotalPdfBytes: Long = MAX_TOTAL_SHARED_PDF_BYTES,
): Boolean =
    SharedPdfCacheStore(cacheDir = rootDir)
        .writeToItemDir(
            itemId = itemId,
            stream = stream,
            allowOverwriteExisting = allowOverwriteExisting,
            maxTotalPdfBytes = maxTotalPdfBytes,
        )
