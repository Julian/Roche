package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.RocheDao
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

internal const val MAX_TOTAL_SHARED_PDF_BYTES = MAX_TOTAL_SHARED_DOCUMENT_BYTES

/**
 * PDF-only facade over [SharedDocumentCacheStore] sharing one [Mutex] and combined document
 * staging/quota pipeline so concurrent PDF and EPUB imports serialize through a single write
 * barrier without duplicated magic-byte, streaming, or quota logic.
 */
internal class SharedPdfCacheStore(
    private val cacheDir: File?,
    writeMutex: Mutex = Mutex(),
    private val documentStore: SharedDocumentCacheStore =
        SharedDocumentCacheStore(cacheDir = cacheDir, writeMutex = writeMutex),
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
    ): Boolean {
        if (cacheDir == null) {
            runCatchingIgnoring { stream.close() }
            return false
        }
        val staged =
            documentStore
                .stageStream(input = stream, hintedFormat = LocalDocumentFormat.PDF)
                .getOrNull()
        return staged != null &&
            commitAndCleanupStagedPdf(
                staged = staged,
                itemId = itemId,
                allowOverwriteExisting = allowOverwriteExisting,
                maxTotalPdfBytes = maxTotalPdfBytes,
            )
    }

    private suspend fun commitAndCleanupStagedPdf(
        staged: StagedLocalDocument,
        itemId: String,
        allowOverwriteExisting: Boolean,
        maxTotalPdfBytes: Long,
    ): Boolean =
        try {
            staged.format == LocalDocumentFormat.PDF &&
                documentStore.commitStagedToItemDir(
                    staged = staged,
                    itemId = itemId,
                    allowOverwriteExisting = allowOverwriteExisting,
                    maxTotalBytes = maxTotalPdfBytes,
                ) != null
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatchingIgnoring {
                    if (staged.tempFile.exists()) {
                        staged.tempFile.delete()
                    }
                }
            }
        }
}
