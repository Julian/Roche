package com.grayvines.roche.media

import com.grayvines.roche.core.PDF_MAGIC_BYTES
import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.extractArxivIdentifier
import com.grayvines.roche.core.hasPdfMagicHeader
import com.grayvines.roche.core.isDirectAudioUrl
import com.grayvines.roche.core.isLocalPdfUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.isYoutubeUrl
import com.grayvines.roche.core.moveFileAtomically
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.splitHierarchicalUrl
import com.grayvines.roche.data.feeds.ExtractedWebPageSnapshot
import com.grayvines.roche.data.feeds.extractWebPageSnapshot
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.MAX_SQLITE_HTML_CHARS
import com.grayvines.roche.data.local.MAX_SQLITE_SUMMARY_CHARS
import com.grayvines.roche.data.local.MAX_SQLITE_TEXT_CHARS
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.PublicWebFetcher
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup

internal fun isExtractableArticleForReader(item: InboxItemRow): Boolean {
    val url = item.url.trim()
    if (url.isEmpty() || isLocalPdfUrl(url) || !isSyncablePublicUrl(url)) return false
    val normalizedType = item.contentType.trim().lowercase(Locale.ROOT)
    return normalizedType !in NON_ARTICLE_CONTENT_TYPES &&
        !isDirectAudioUrl(url) &&
        !isYoutubeUrl(url) &&
        !isDirectPdfPath(url)
}

internal suspend fun hydrateArticleHtmlOnDevice(
    dao: RocheDao,
    writeLock: DbWriteLock,
    publicWebFetcher: PublicWebFetcher,
    item: InboxItemRow,
    shouldPersist: () -> Boolean = { true },
): InboxItemRow? {
    if (!item.contentHtml.isNullOrBlank() || !isExtractableArticleForReader(item)) return null
    val url = item.url.trim()
    val html = publicWebFetcher.fetchHtml(url).getOrNull() ?: return null
    val extracted = runSuspendCatching {
        withContext(Dispatchers.Default) {
            val snapshot = extractWebPageSnapshot(html, url, includeBodyHtml = true)
            snapshot.contentHtml
                ?.takeIf { it.isNotBlank() }
                ?.let { bodyHtml ->
                    val plainText =
                        Jsoup.parse(bodyHtml)
                            .text()
                            .trim()
                            .takeIf { it.isNotEmpty() }
                            ?.take(MAX_SQLITE_TEXT_CHARS)
                    snapshot to plainText
                }
        }
    }
        .onFailure { err ->
            RocheLog.warn(
                DIRECT_FALLBACK_LOG_TAG,
                "Failed to extract on-device HTML for ${item.id}",
                err,
            )
        }
        .getOrNull()
    return if (extracted != null && shouldPersist()) {
        persistOnDeviceHydratedArticle(
            dao = dao,
            writeLock = writeLock,
            itemId = item.id,
            extracted = extracted,
            shouldPersist = shouldPersist,
        )
    } else {
        null
    }
}

internal fun isDirectPdfFallbackType(normalizedType: String): Boolean =
    normalizedType == CONTENT_TYPE_PDF || normalizedType == CONTENT_TYPE_PAPER

internal fun resolveDirectPublicPdfUrl(rawUrl: String, contentType: String = ""): String? {
    val url = rawUrl.trim()
    if (url.isEmpty() || isLocalPdfUrl(url) || !isSyncablePublicUrl(url)) return null
    val arxivId = extractArxivIdentifier(url)
    val path = extractLowercaseUrlPath(url)
    val isPdfType = contentType.trim().equals(CONTENT_TYPE_PDF, ignoreCase = true)
    return when {
        arxivId != null -> "$ARXIV_PDF_URL_PREFIX$arxivId$PDF_FILE_EXTENSION"
        path.endsWith(PDF_FILE_EXTENSION) || path.endsWith(PDF_PATH_SUFFIX) || isPdfType -> url
        else -> null
    }
}

internal suspend fun cacheDirectPublicPdfBestEffort(
    item: InboxItemRow,
    normalizedType: String,
    layout: MediaStorageLayout,
    publicWebFetcher: PublicWebFetcher,
    isFlightActive: () -> Boolean,
): Boolean {
    val cacheDir = layout.rootDir ?: return false
    if (!isFlightActive()) return false
    val alreadyCached =
        withContext(Dispatchers.IO) { findCachedPdfFileForEntry(cacheDir, item.id) != null }
    return if (alreadyCached) {
        true
    } else {
        downloadDirectPublicPdf(
            item = item,
            normalizedType = normalizedType,
            layout = layout,
            publicWebFetcher = publicWebFetcher,
            isFlightActive = isFlightActive,
        )
    }
}

private suspend fun downloadDirectPublicPdf(
    item: InboxItemRow,
    normalizedType: String,
    layout: MediaStorageLayout,
    publicWebFetcher: PublicWebFetcher,
    isFlightActive: () -> Boolean,
): Boolean {
    val directPdfUrl = resolveDirectPublicPdfUrl(item.url, normalizedType)
    val targetFile =
        if (directPdfUrl != null && isFlightActive()) {
            withContext(Dispatchers.IO) {
                layout.itemMediaFile(
                    itemId = item.id,
                    fileName = DIRECT_PDF_FILENAME,
                    createParent = true,
                )
            }
        } else {
            null
        }
    return if (directPdfUrl != null && targetFile != null) {
        streamAndValidateDirectPdf(
            directPdfUrl = directPdfUrl,
            targetFile = targetFile,
            publicWebFetcher = publicWebFetcher,
            isFlightActive = isFlightActive,
        )
    } else {
        false
    }
}

internal fun isStreamedPdfValid(targetFile: File): Boolean {
    if (!targetFile.isFile || targetFile.length() < PDF_MAGIC_BYTES.size) return false
    return runCatching {
            targetFile.inputStream().use { stream ->
                val head = ByteArray(PDF_MAGIC_BYTES.size)
                val read = stream.read(head)
                hasPdfMagicHeader(head, read)
            }
        }
        .getOrDefault(false)
}

private suspend fun persistOnDeviceHydratedArticle(
    dao: RocheDao,
    writeLock: DbWriteLock,
    itemId: String,
    extracted: Pair<ExtractedWebPageSnapshot, String?>,
    shouldPersist: () -> Boolean,
): InboxItemRow? =
    writeLock.withWriteTx(dao) {
        if (!shouldPersist()) {
            null
        } else {
            val latest = dao.getItemById(itemId)
            val snapshot = extracted.first
            val bodyHtml = snapshot.contentHtml?.takeIf { it.isNotBlank() }
            if (latest != null && latest.contentHtml.isNullOrBlank() && bodyHtml != null) {
                val merged =
                    mergeOnDeviceArticleSnapshot(latest, snapshot, bodyHtml, extracted.second)
                dao.upsertItem(merged, markDirty = false)
                merged
            } else {
                null
            }
        }
    }

private fun mergeOnDeviceArticleSnapshot(
    latest: InboxItemRow,
    snapshot: ExtractedWebPageSnapshot,
    bodyHtml: String,
    extractedText: String?,
): InboxItemRow =
    latest.copy(
        title = latest.title.ifBlank { snapshot.title.orEmpty() },
        contentHtml = bodyHtml.take(MAX_SQLITE_HTML_CHARS),
        contentText =
            latest.contentText?.takeIf { it.isNotBlank() && it != latest.summary }
                ?: extractedText
                ?: latest.contentText?.takeIf { it.isNotBlank() },
        summary =
            latest.summary?.takeIf { it.isNotBlank() }
                ?: snapshot.summary?.takeIf { it.isNotBlank() }?.take(MAX_SQLITE_SUMMARY_CHARS),
        author =
            latest.author?.takeIf { it.isNotBlank() }
                ?: snapshot.author?.takeIf { it.isNotBlank() },
        thumbnailUrl =
            latest.thumbnailUrl?.takeIf { it.isNotBlank() }
                ?: snapshot.thumbnailUrl?.takeIf { it.isNotBlank() },
    )

private suspend fun streamAndValidateDirectPdf(
    directPdfUrl: String,
    targetFile: File,
    publicWebFetcher: PublicWebFetcher,
    isFlightActive: () -> Boolean,
): Boolean {
    val stagingFile =
        File(targetFile.parentFile, "$DIRECT_PDF_FILENAME.${System.nanoTime()}$MEDIA_TMP_SUFFIX")
    return try {
        val streamed =
            publicWebFetcher.streamBinaryToFile(
                fileUrl = directPdfUrl,
                targetFile = stagingFile,
                maxBytes = MAX_OFFLINE_MEDIA_BYTES,
            )
        val valid =
            streamed &&
                isFlightActive() &&
                withContext(Dispatchers.IO) { isStreamedPdfValid(stagingFile) }
        if (valid && isFlightActive()) {
            promoteStagedDirectPdf(stagingFile, targetFile, isFlightActive)
        } else {
            false
        }
    } finally {
        withContext(NonCancellable + Dispatchers.IO) { runCatching { stagingFile.delete() } }
    }
}

private suspend fun promoteStagedDirectPdf(
    stagingFile: File,
    targetFile: File,
    isFlightActive: () -> Boolean,
): Boolean =
    withContext(NonCancellable + Dispatchers.IO) {
        val moved =
            isFlightActive() &&
                runCatching { moveFileAtomically(stagingFile, targetFile) }.isSuccess
        val stillActive = moved && isFlightActive()
        if (moved && !stillActive) {
            runCatching { targetFile.delete() }
        }
        stillActive
    }

private fun isDirectPdfPath(url: String): Boolean {
    val path = extractLowercaseUrlPath(url)
    return path.endsWith(PDF_FILE_EXTENSION) ||
        path.startsWith(PDF_PATH_PREFIX) ||
        path.endsWith(PDF_PATH_SUFFIX)
}

private fun extractLowercaseUrlPath(url: String): String =
    splitHierarchicalUrl(url.trim())?.rawPath.orEmpty().lowercase(Locale.ROOT)

internal const val DIRECT_PDF_FILENAME = "direct_document.pdf"
private const val CONTENT_TYPE_PDF = "pdf"
private const val CONTENT_TYPE_PAPER = "paper"
private const val PDF_FILE_EXTENSION = ".pdf"
private const val PDF_PATH_PREFIX = "/pdf/"
private const val PDF_PATH_SUFFIX = "/pdf"
private const val ARXIV_PDF_URL_PREFIX = "https://arxiv.org/pdf/"
private const val DIRECT_FALLBACK_LOG_TAG = "OfflineDirectFallbacks"
private val NON_ARTICLE_CONTENT_TYPES =
    setOf("audio", "podcast", "video", CONTENT_TYPE_PDF, CONTENT_TYPE_PAPER)
