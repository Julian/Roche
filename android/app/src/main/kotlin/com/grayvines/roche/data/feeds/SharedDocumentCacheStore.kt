package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.hasPdfMagicHeader
import com.grayvines.roche.core.moveFileAtomically
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.remote.MAX_EPUB_MEDIA_BYTES
import com.grayvines.roche.media.MEDIA_TMP_SUFFIX
import com.grayvines.roche.media.MediaStorageLayout
import com.grayvines.roche.media.SHARED_EPUB_FILENAME
import com.grayvines.roche.media.SHARED_PDF_FILENAME
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import uniffi.roche_core_ffi.epubIsValidFile

internal const val MIME_TYPE_PDF = "application/pdf"
internal const val MIME_TYPE_EPUB = "application/epub+zip"
internal const val MAX_TOTAL_SHARED_DOCUMENT_BYTES = 512L * 1024L * 1024L
internal const val STALE_STAGING_MAX_AGE_MS = 60L * 60L * 1_000L
private const val MAX_SHARED_PDF_DOCUMENT_BYTES = 50L * 1024L * 1024L
private const val MAX_CONCURRENT_STAGINGS = 2
private const val CONTENT_TYPE_WIRE_PDF = "pdf"
private const val CONTENT_TYPE_WIRE_EPUB = "epub"
private const val MAGIC_PROBE_BYTES = 5
private const val ZIP_MAGIC_LEN = 4
private const val STREAM_BUFFER_BYTES = 16 * 1024
private const val BYTES_PER_MIB = 1024L * 1024L
private const val SHA256_ALGORITHM = "SHA-256"
private const val STAGING_FILE_PREFIX = "stage_doc_"
private val ZIP_LOCAL_FILE_HEADER_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04)

enum class LocalDocumentFormat(
    val fileName: String,
    val extension: String,
    val mimeType: String,
    val maxFileBytes: Long,
    val contentTypeWire: String,
) {
    PDF(
        fileName = SHARED_PDF_FILENAME,
        extension = ".pdf",
        mimeType = MIME_TYPE_PDF,
        maxFileBytes = MAX_SHARED_PDF_DOCUMENT_BYTES,
        contentTypeWire = CONTENT_TYPE_WIRE_PDF,
    ),
    EPUB(
        fileName = SHARED_EPUB_FILENAME,
        extension = ".epub",
        mimeType = MIME_TYPE_EPUB,
        maxFileBytes = MAX_EPUB_MEDIA_BYTES.toLong(),
        contentTypeWire = CONTENT_TYPE_WIRE_EPUB,
    ),
}

data class StagedLocalDocument(
    val tempFile: File,
    val format: LocalDocumentFormat,
    val sha256: String,
    val byteCount: Long,
)

/**
 * Single-pass staging, magic-byte validation, SHA-256 hashing, and atomic quota-enforced commit
 * store for imported PDF and EPUB documents.
 */
class SharedDocumentCacheStore(
    private val cacheDir: File?,
    internal val writeMutex: Mutex = Mutex(),
    private val maxTotalDocumentBytes: Long = MAX_TOTAL_SHARED_DOCUMENT_BYTES,
) {
    private val stagingSemaphore = Semaphore(permits = MAX_CONCURRENT_STAGINGS)

    suspend fun stageStream(
        input: InputStream,
        hintedFormat: LocalDocumentFormat? = null,
    ): Result<StagedLocalDocument> =
        withContext(Dispatchers.IO) {
            runSuspendCatching {
                input.use { stream ->
                    val rootDir =
                        requireNotNull(cacheDir) { "Offline document storage is unavailable" }
                    val coroutineContext = currentCoroutineContext()
                    stagingSemaphore.withPermit {
                        coroutineContext.ensureActive()
                        stageStreamToTempFile(
                            rootDir = rootDir,
                            stream = stream,
                            hintedFormat = hintedFormat,
                            ensureActive = { coroutineContext.ensureActive() },
                        )
                    }
                }
            }
        }

    suspend fun commitStagedToItemDir(
        staged: StagedLocalDocument,
        itemId: String,
        allowOverwriteExisting: Boolean = false,
        maxTotalBytes: Long = maxTotalDocumentBytes,
    ): File? =
        withContext(Dispatchers.IO) {
            runSuspendCatching {
                cacheDir?.let { rootDir ->
                    writeMutex.withLock {
                        commitStagedLocked(
                            rootDir = rootDir,
                            staged = staged,
                            itemId = itemId,
                            allowOverwriteExisting = allowOverwriteExisting,
                            maxTotalBytes = maxTotalBytes,
                        )
                    }
                }
            }
                .getOrNull()
        }

    internal fun sweepStaleStagingFiles(
        maxAgeMs: Long = STALE_STAGING_MAX_AGE_MS,
        nowMs: Long = System.currentTimeMillis(),
    ): Int {
        val rootDir = MediaStorageLayout(cacheDir).rootDir
        if (rootDir == null || !rootDir.isDirectory) return 0
        val cutoff = nowMs - maxAgeMs.coerceAtLeast(0L)
        var deleted = 0
        rootDir.listFiles().orEmpty().forEach { file ->
            val isStaleTemp =
                file.isFile &&
                    file.name.startsWith(STAGING_FILE_PREFIX) &&
                    file.name.endsWith(MEDIA_TMP_SUFFIX) &&
                    file.lastModified() < cutoff
            if (isStaleTemp && runCatching { file.delete() }.getOrDefault(false)) {
                deleted++
            }
        }
        return deleted
    }

    private fun stageStreamToTempFile(
        rootDir: File,
        stream: InputStream,
        hintedFormat: LocalDocumentFormat?,
        ensureActive: () -> Unit,
    ): StagedLocalDocument {
        ensureActive()
        val header = ByteArray(MAGIC_PROBE_BYTES)
        val headerRead = readMagicHeader(stream, header)
        ensureActive()
        val format = sniffDocumentFormat(header, headerRead, hintedFormat)
        val maxFileBytes = format.maxFileBytes
        require(maxFileBytes >= headerRead.toLong()) { buildFileSizeLimitMessage(format) }
        rootDir.mkdirs()
        val tempFile =
            File(
                rootDir,
                "$STAGING_FILE_PREFIX${System.nanoTime()}_${UUID.randomUUID()}$MEDIA_TMP_SUFFIX",
            )
        return writeAndValidateStagedFile(
            tempFile = tempFile,
            format = format,
            header = header,
            headerRead = headerRead,
            stream = stream,
            maxFileBytes = maxFileBytes,
            ensureActive = ensureActive,
        )
    }

    private fun writeAndValidateStagedFile(
        tempFile: File,
        format: LocalDocumentFormat,
        header: ByteArray,
        headerRead: Int,
        stream: InputStream,
        maxFileBytes: Long,
        ensureActive: () -> Unit,
    ): StagedLocalDocument {
        var succeeded = false
        try {
            val (sha256, totalBytes) =
                copyAndHashBounded(
                    tempFile = tempFile,
                    header = header,
                    headerRead = headerRead,
                    stream = stream,
                    maxFileBytes = maxFileBytes,
                    limitMessage = buildFileSizeLimitMessage(format),
                    ensureActive = ensureActive,
                )
            ensureActive()
            if (format == LocalDocumentFormat.EPUB) {
                require(epubIsValidFile(tempFile.absolutePath)) { "Invalid EPUB archive" }
            }
            ensureActive()
            val staged =
                StagedLocalDocument(
                    tempFile = tempFile,
                    format = format,
                    sha256 = sha256,
                    byteCount = totalBytes,
                )
            succeeded = true
            return staged
        } finally {
            if (!succeeded && tempFile.exists()) {
                runCatchingIgnoring { tempFile.delete() }
            }
        }
    }

    private fun copyAndHashBounded(
        tempFile: File,
        header: ByteArray,
        headerRead: Int,
        stream: InputStream,
        maxFileBytes: Long,
        limitMessage: String,
        ensureActive: () -> Unit,
    ): Pair<String, Long> {
        val digest = MessageDigest.getInstance(SHA256_ALGORITHM)
        var totalBytes = headerRead.toLong()
        tempFile.outputStream().use { output ->
            output.write(header, 0, headerRead)
            digest.update(header, 0, headerRead)
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            var read = stream.read(buffer)
            while (read != -1) {
                ensureActive()
                if (read > 0) {
                    require(read.toLong() <= maxFileBytes - totalBytes) { limitMessage }
                    output.write(buffer, 0, read)
                    digest.update(buffer, 0, read)
                    totalBytes += read
                }
                read = stream.read(buffer)
            }
        }
        return digest.digest().toHexString() to totalBytes
    }

    private fun commitStagedLocked(
        rootDir: File,
        staged: StagedLocalDocument,
        itemId: String,
        allowOverwriteExisting: Boolean,
        maxTotalBytes: Long,
    ): File? {
        if (!staged.tempFile.isFile) return null
        val layout = MediaStorageLayout(rootDir)
        val canCommit =
            canCommitStagedTarget(layout, staged, itemId, allowOverwriteExisting, maxTotalBytes)
        val targetFile =
            if (canCommit) {
                layout.sharedDocumentFile(
                    itemId = itemId,
                    fileName = staged.format.fileName,
                    createParent = true,
                )
            } else {
                null
            }
        if (targetFile != null) {
            moveFileAtomically(staged.tempFile, targetFile)
        }
        return targetFile
    }

    private fun canCommitStagedTarget(
        layout: MediaStorageLayout,
        staged: StagedLocalDocument,
        itemId: String,
        allowOverwriteExisting: Boolean,
        maxTotalBytes: Long,
    ): Boolean {
        val probeTarget =
            if (layout.itemsDir?.exists() == true) {
                layout.sharedDocumentFile(
                    itemId = itemId,
                    fileName = staged.format.fileName,
                    createParent = false,
                ) ?: return false
            } else {
                null
            }
        val canWriteTarget = allowOverwriteExisting || probeTarget?.exists() != true
        return canWriteTarget && fitsDocumentQuota(layout, staged, probeTarget, maxTotalBytes)
    }

    private fun fitsDocumentQuota(
        layout: MediaStorageLayout,
        staged: StagedLocalDocument,
        targetFile: File?,
        maxTotalBytes: Long,
    ): Boolean {
        val remainingQuota = remainingDocumentQuotaBytes(layout, targetFile, maxTotalBytes)
        val fileBytes = staged.tempFile.length().coerceAtLeast(staged.byteCount)
        return fileBytes <= remainingQuota
    }

    private fun remainingDocumentQuotaBytes(
        layout: MediaStorageLayout,
        excludeFile: File?,
        maxTotalBytes: Long,
    ): Long {
        val existingBytes = totalCachedDocumentBytes(layout.itemsDir, excludeFile)
        return (maxTotalBytes - existingBytes).coerceAtLeast(0L)
    }

    private fun buildFileSizeLimitMessage(format: LocalDocumentFormat): String =
        "${format.name} exceeds maximum size of ${format.maxFileBytes / BYTES_PER_MIB} MiB"
}

internal fun readMagicHeader(stream: InputStream, header: ByteArray): Int {
    var totalRead = 0
    while (totalRead < header.size) {
        val read = stream.read(header, totalRead, header.size - totalRead)
        if (read == -1) break
        if (read > 0) {
            totalRead += read
        }
    }
    return totalRead
}

internal fun sniffDocumentFormat(
    header: ByteArray,
    headerRead: Int,
    hintedFormat: LocalDocumentFormat?,
): LocalDocumentFormat =
    when {
        hasPdfMagicHeader(header, headerRead) -> {
            LocalDocumentFormat.PDF
        }
        hasZipMagicHeader(header, headerRead) -> {
            LocalDocumentFormat.EPUB
        }
        else -> {
            val expected = hintedFormat?.name ?: "EPUB or PDF"
            throw IllegalArgumentException(
                "Unsupported document format: expected a valid $expected file"
            )
        }
    }

private fun hasZipMagicHeader(bytes: ByteArray, length: Int): Boolean {
    if (length < ZIP_MAGIC_LEN || bytes.size < ZIP_MAGIC_LEN) return false
    return (0..<ZIP_MAGIC_LEN).all { idx -> bytes[idx] == ZIP_LOCAL_FILE_HEADER_MAGIC[idx] }
}

internal fun totalCachedDocumentBytes(itemsRoot: File?, excludeFile: File?): Long {
    if (itemsRoot == null || !itemsRoot.isDirectory) return 0L
    val excludedCanonical = excludeFile?.let { runCatching { it.canonicalPath }.getOrNull() }
    return itemsRoot.listFiles().orEmpty().filter(File::isDirectory).sumOf { itemDir ->
        sumItemDirDocumentBytes(itemDir, excludedCanonical)
    }
}

private fun sumItemDirDocumentBytes(itemDir: File, excludedCanonical: String?): Long =
    itemDir
        .listFiles()
        .orEmpty()
        .filter { file -> isCountedDocumentFile(file, excludedCanonical) }
        .sumOf { file -> file.length().coerceAtLeast(0L) }

private fun isCountedDocumentFile(file: File, excludedCanonical: String?): Boolean {
    val isDocFile =
        file.isFile &&
            (file.name.endsWith(LocalDocumentFormat.PDF.extension, ignoreCase = true) ||
                file.name.endsWith(LocalDocumentFormat.EPUB.extension, ignoreCase = true))
    if (!isDocFile) return false
    val canonical = runCatching { file.canonicalPath }.getOrNull()
    return canonical != excludedCanonical
}
