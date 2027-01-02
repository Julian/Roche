package com.grayvines.roche.media

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.classifyArticleFetchError
import com.grayvines.roche.core.createUnextractableFetchError
import com.grayvines.roche.core.extractArxivIdentifier
import com.grayvines.roche.core.extractPlainTextFromHtml
import com.grayvines.roche.core.formatArticleFetchFailureMessage
import com.grayvines.roche.core.hasFullPaperReaderHtml
import com.grayvines.roche.core.isDirectAudioUrl
import com.grayvines.roche.core.isLocalDocumentUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.isYoutubeUrl
import com.grayvines.roche.core.moveFileAtomically
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.feeds.ArxivHtml5FetchOutcome
import com.grayvines.roche.data.feeds.ExtractedWebPageSnapshot
import com.grayvines.roche.data.feeds.extractWebPageSnapshot
import com.grayvines.roche.data.feeds.fetchArxivHtml5Outcome
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.DbWritePriority
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.MAX_SQLITE_TEXT_CHARS
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.recordEntryFetchError
import com.grayvines.roche.data.local.saveFetchedArticleInTx
import com.grayvines.roche.data.remote.MAX_EPUB_MEDIA_BYTES
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.StreamProgressListener
import com.grayvines.roche.data.remote.StreamToFileResult
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import uniffi.roche_core.ArticleFetchError as CoreArticleFetchError
import uniffi.roche_core_ffi.urlParse

internal fun isExtractableArticleUrl(rawUrl: String, contentType: String): Boolean {
    val url = rawUrl.trim()
    if (url.isEmpty() || isLocalDocumentUrl(url) || !isSyncablePublicUrl(url)) return false
    val normalizedType = contentType.trim().lowercase(Locale.ROOT)
    if (normalizedType in NON_ARTICLE_CONTENT_TYPES) return false
    val isDirectMediaUrl = isDirectAudioUrl(url) || isYoutubeUrl(url)
    val isDirectDocPath = isDirectPdfPath(url) || isDirectEpubPath(url)
    return !isDirectMediaUrl && !isDirectDocPath
}

internal fun isExtractableArticleForReader(item: InboxItemRow): Boolean =
    isExtractableArticleUrl(rawUrl = item.url, contentType = item.contentType)

internal fun isFetchableFullReaderUrl(rawUrl: String, contentType: String): Boolean {
    val url = rawUrl.trim()
    if (url.isEmpty() || isLocalDocumentUrl(url) || !isSyncablePublicUrl(url)) return false
    return isExtractableArticleUrl(url, contentType) || extractArxivIdentifier(url) != null
}

internal suspend fun hydrateReaderArticleOrArxivOnDevice(
    dao: RocheDao,
    writeLock: DbWriteLock,
    publicWebFetcher: PublicWebFetcher,
    item: InboxItemRow,
    shouldPersist: () -> Boolean = { true },
    writePriority: DbWritePriority = DbWritePriority.INTERACTIVE,
): InboxItemRow? {
    val isArxiv = extractArxivIdentifier(item.url) != null
    val needsHydration =
        item.contentHtml.isNullOrBlank() ||
            isArxiv && !hasFullPaperReaderHtml(item.contentHtml, item.summary)
    if (!needsHydration) return null
    return fetchFullArticleOnDevice(
        dao = dao,
        writeLock = writeLock,
        publicWebFetcher = publicWebFetcher,
        item = item,
        onlyIfBlank = !isArxiv,
        onlyIfRicher = false,
        upgradePaperStub = isArxiv,
        markDirty = false,
        nodeId = DEFAULT_LOCAL_HLC_NODE,
        shouldPersist = shouldPersist,
        writePriority = writePriority,
    )
}

internal suspend fun hydrateArticleHtmlOnDevice(
    dao: RocheDao,
    writeLock: DbWriteLock,
    publicWebFetcher: PublicWebFetcher,
    item: InboxItemRow,
    shouldPersist: () -> Boolean = { true },
    writePriority: DbWritePriority = DbWritePriority.INTERACTIVE,
): InboxItemRow? {
    if (!item.contentHtml.isNullOrBlank() || !isExtractableArticleForReader(item)) return null
    return fetchFullArticleOnDevice(
        dao = dao,
        writeLock = writeLock,
        publicWebFetcher = publicWebFetcher,
        item = item,
        onlyIfBlank = true,
        onlyIfRicher = false,
        markDirty = false,
        nodeId = DEFAULT_LOCAL_HLC_NODE,
        shouldPersist = shouldPersist,
        writePriority = writePriority,
    )
}

@Suppress("LongParameterList")
internal suspend fun fetchFullArticleOnDevice(
    dao: RocheDao,
    writeLock: DbWriteLock,
    publicWebFetcher: PublicWebFetcher,
    item: InboxItemRow,
    onlyIfBlank: Boolean = false,
    onlyIfRicher: Boolean = false,
    upgradePaperStub: Boolean = false,
    markDirty: Boolean = false,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
    throwOnFetchFailure: Boolean = false,
    shouldPersist: () -> Boolean = { true },
    afterPersistInTx: (suspend (RocheDao, InboxItemRow) -> Unit)? = null,
    writePriority: DbWritePriority = DbWritePriority.INTERACTIVE,
): InboxItemRow? {
    val url = item.url.trim()
    val arxivId = extractArxivIdentifier(url)
    return if (arxivId != null) {
        fetchArxivHtml5OnDevice(
            dao = dao,
            writeLock = writeLock,
            publicWebFetcher = publicWebFetcher,
            item = item,
            arxivId = arxivId,
            onlyIfBlank = onlyIfBlank,
            onlyIfRicher = onlyIfRicher,
            upgradePaperStub = upgradePaperStub,
            markDirty = markDirty,
            nodeId = nodeId,
            throwOnFetchFailure = throwOnFetchFailure,
            shouldPersist = shouldPersist,
            afterPersistInTx = afterPersistInTx,
            writePriority = writePriority,
        )
    } else if (isExtractableArticleForReader(item)) {
        fetchRegularArticleOnDevice(
            dao = dao,
            writeLock = writeLock,
            publicWebFetcher = publicWebFetcher,
            item = item,
            url = url,
            onlyIfBlank = onlyIfBlank,
            onlyIfRicher = onlyIfRicher,
            markDirty = markDirty,
            nodeId = nodeId,
            throwOnFetchFailure = throwOnFetchFailure,
            shouldPersist = shouldPersist,
            afterPersistInTx = afterPersistInTx,
            writePriority = writePriority,
        )
    } else {
        null
    }
}

@Suppress("LongParameterList")
private suspend fun fetchRegularArticleOnDevice(
    dao: RocheDao,
    writeLock: DbWriteLock,
    publicWebFetcher: PublicWebFetcher,
    item: InboxItemRow,
    url: String,
    onlyIfBlank: Boolean,
    onlyIfRicher: Boolean,
    markDirty: Boolean,
    nodeId: String,
    throwOnFetchFailure: Boolean,
    shouldPersist: () -> Boolean,
    afterPersistInTx: (suspend (RocheDao, InboxItemRow) -> Unit)?,
    writePriority: DbWritePriority,
): InboxItemRow? {
    val html =
        publicWebFetcher.fetchHtml(url).getOrElse { failure ->
            handleDirectArticleFetchFailure(
                dao = dao,
                writeLock = writeLock,
                item = item,
                failure = failure,
                onlyIfBlank = onlyIfBlank,
                markDirty = markDirty,
                nodeId = nodeId,
                throwOnFetchFailure = throwOnFetchFailure,
                shouldPersist = shouldPersist,
                writePriority = writePriority,
            )
            return null
        }
    val extracted = extractArticleBodyOnDevice(html = html, url = url, itemId = item.id)
    val shouldRecordUnextractable =
        extracted == null && throwOnFetchFailure && item.contentHtml.isNullOrBlank()
    if (shouldRecordUnextractable && shouldPersist()) {
        recordDirectArticleFetchError(
            dao = dao,
            writeLock = writeLock,
            itemId = item.id,
            error = createUnextractableFetchError(),
            markDirty = markDirty,
            nodeId = nodeId,
            writePriority = writePriority,
        )
    }
    val existingPlainLen =
        if (onlyIfRicher && extracted != null) {
            withContext(Dispatchers.Default) { measurePlainTextLen(item.contentHtml) }
        } else {
            null
        }
    return if (extracted != null && shouldPersist()) {
        persistOnDeviceHydratedArticle(
            dao = dao,
            writeLock = writeLock,
            itemId = item.id,
            originalHtmlSnapshot = item.contentHtml,
            originalPlainLen = existingPlainLen,
            extracted = extracted,
            onlyIfBlank = onlyIfBlank,
            onlyIfRicher = onlyIfRicher,
            markDirty = markDirty,
            nodeId = nodeId,
            shouldPersist = shouldPersist,
            afterPersistInTx = afterPersistInTx,
            writePriority = writePriority,
        )
    } else {
        null
    }
}

@Suppress("LongParameterList")
private suspend fun fetchArxivHtml5OnDevice(
    dao: RocheDao,
    writeLock: DbWriteLock,
    publicWebFetcher: PublicWebFetcher,
    item: InboxItemRow,
    arxivId: String,
    onlyIfBlank: Boolean,
    onlyIfRicher: Boolean,
    upgradePaperStub: Boolean,
    markDirty: Boolean,
    nodeId: String,
    throwOnFetchFailure: Boolean,
    shouldPersist: () -> Boolean,
    afterPersistInTx: (suspend (RocheDao, InboxItemRow) -> Unit)?,
    writePriority: DbWritePriority,
): InboxItemRow? {
    val snapshot =
        when (val outcome = fetchArxivHtml5Outcome(publicWebFetcher, arxivId)) {
            is ArxivHtml5FetchOutcome.Available -> {
                outcome.snapshot
            }
            is ArxivHtml5FetchOutcome.TransportError -> {
                if (throwOnFetchFailure) {
                    throw IOException(
                        formatArticleFetchFailureMessage(outcome.cause),
                        outcome.cause,
                    )
                }
                return null
            }
            ArxivHtml5FetchOutcome.Unavailable -> {
                if (throwOnFetchFailure) {
                    throw IOException("Official arXiv HTML is not available for this paper")
                }
                return null
            }
        }
    val bodyHtml = snapshot.contentHtml?.takeIf { it.isNotBlank() } ?: return null
    val plainText =
        withContext(Dispatchers.Default) {
            extractPlainTextFromHtml(bodyHtml)
                .takeIf { it.isNotEmpty() }
                ?.take(MAX_SQLITE_TEXT_CHARS)
        }
    val existingPlainLen =
        if (onlyIfRicher) {
            withContext(Dispatchers.Default) { measurePlainTextLen(item.contentHtml) }
        } else {
            null
        }
    if (!shouldPersist()) return null
    return persistOnDeviceHydratedArticle(
        dao = dao,
        writeLock = writeLock,
        itemId = item.id,
        originalHtmlSnapshot = item.contentHtml,
        originalPlainLen = existingPlainLen,
        extracted = snapshot to plainText,
        onlyIfBlank = onlyIfBlank,
        onlyIfRicher = onlyIfRicher,
        upgradePaperStub = upgradePaperStub,
        markDirty = markDirty,
        nodeId = nodeId,
        shouldPersist = shouldPersist,
        afterPersistInTx = afterPersistInTx,
        writePriority = writePriority,
    )
}

private suspend fun handleDirectArticleFetchFailure(
    dao: RocheDao,
    writeLock: DbWriteLock,
    item: InboxItemRow,
    failure: Throwable,
    onlyIfBlank: Boolean,
    markDirty: Boolean,
    nodeId: String,
    throwOnFetchFailure: Boolean,
    shouldPersist: () -> Boolean,
    writePriority: DbWritePriority,
) {
    if ((onlyIfBlank || item.contentHtml.isNullOrBlank()) && shouldPersist()) {
        recordDirectArticleFetchError(
            dao = dao,
            writeLock = writeLock,
            itemId = item.id,
            error = classifyArticleFetchError(failure),
            markDirty = markDirty,
            nodeId = nodeId,
            writePriority = writePriority,
        )
    }
    if (throwOnFetchFailure) {
        throw IOException(formatArticleFetchFailureMessage(failure), failure)
    }
}

private suspend fun recordDirectArticleFetchError(
    dao: RocheDao,
    writeLock: DbWriteLock,
    itemId: String,
    error: CoreArticleFetchError?,
    markDirty: Boolean,
    nodeId: String,
    writePriority: DbWritePriority,
) {
    if (error == null) return
    runSuspendCatching {
        writeLock.withLock(writePriority) {
            dao.recordEntryFetchError(
                entryId = itemId,
                error = error,
                markDirty = markDirty,
                nodeId = nodeId,
            )
        }
    }
}

private suspend fun extractArticleBodyOnDevice(
    html: String,
    url: String,
    itemId: String,
): Pair<ExtractedWebPageSnapshot, String?>? = runSuspendCatching {
    withContext(Dispatchers.Default) {
        val snapshot = extractWebPageSnapshot(html, url, includeBodyHtml = true)
        snapshot.contentHtml
            ?.takeIf { it.isNotBlank() }
            ?.let { bodyHtml ->
                val plainText =
                    extractPlainTextFromHtml(bodyHtml)
                        .takeIf { it.isNotEmpty() }
                        ?.take(MAX_SQLITE_TEXT_CHARS)
                if (plainText != null || bodyHtml.contains("<img", ignoreCase = true)) {
                    snapshot to plainText
                } else {
                    null
                }
            }
    }
}
    .onFailure { err ->
        RocheLog.warn(
            DIRECT_FALLBACK_LOG_TAG,
            "Failed to extract on-device HTML for $itemId",
            err,
        )
    }
    .getOrNull()

internal fun isDirectPdfFallbackType(normalizedType: String): Boolean =
    normalizedType == CONTENT_TYPE_PDF || normalizedType == CONTENT_TYPE_PAPER

internal fun isDirectEpubFallbackType(normalizedType: String): Boolean =
    normalizedType == CONTENT_TYPE_EPUB

internal fun resolveDirectPublicPdfUrl(rawUrl: String, contentType: String = ""): String? {
    val url = rawUrl.trim()
    if (url.isEmpty() || isLocalDocumentUrl(url) || !isSyncablePublicUrl(url)) return null
    val arxivId = extractArxivIdentifier(url)
    val path = extractLowercaseUrlPath(url)
    val isPdfType = contentType.trim().equals(CONTENT_TYPE_PDF, ignoreCase = true)
    return when {
        arxivId != null -> "$ARXIV_PDF_URL_PREFIX$arxivId$PDF_FILE_EXTENSION"
        path.endsWith(PDF_FILE_EXTENSION) || path.endsWith(PDF_PATH_SUFFIX) || isPdfType -> url
        else -> null
    }
}

internal fun resolveDirectPublicEpubUrl(rawUrl: String, contentType: String = ""): String? {
    val url = rawUrl.trim()
    if (url.isEmpty() || isLocalDocumentUrl(url) || !isSyncablePublicUrl(url)) return null
    val isEpubType = contentType.trim().equals(CONTENT_TYPE_EPUB, ignoreCase = true)
    return if (isDirectEpubPath(url) || isEpubType) url else null
}

private class DirectDocumentSpec(
    val fileName: String,
    val maxBytes: Long,
    val missingUrlReason: String,
    val invalidFileReason: String,
    val isAlreadyCached: (MediaStorageLayout, String) -> Boolean,
    val resolveUrl: (String, String) -> String?,
    val resolveTargetFile: (MediaStorageLayout, String) -> File?,
    val validateFile: (File) -> Boolean,
)

private val DIRECT_PDF_SPEC =
    DirectDocumentSpec(
        fileName = DIRECT_PDF_FILENAME,
        maxBytes = MAX_OFFLINE_MEDIA_BYTES,
        missingUrlReason = "no PDF URL",
        invalidFileReason = "not a valid PDF",
        isAlreadyCached = { layout, itemId ->
            val cacheDir = layout.rootDir
            cacheDir != null && findCachedPdfFileForEntry(cacheDir, itemId) != null
        },
        resolveUrl = ::resolveDirectPublicPdfUrl,
        resolveTargetFile = { layout, itemId ->
            layout.itemMediaFile(
                itemId = itemId,
                fileName = DIRECT_PDF_FILENAME,
                createParent = true,
            )
        },
        validateFile = ::isValidPdfFile,
    )

private val DIRECT_EPUB_SPEC =
    DirectDocumentSpec(
        fileName = DIRECT_EPUB_FILENAME,
        maxBytes = MAX_EPUB_MEDIA_BYTES.toLong(),
        missingUrlReason = "no EPUB URL",
        invalidFileReason = "not a valid EPUB",
        isAlreadyCached = ::hasCachedEpubFileForEntry,
        resolveUrl = ::resolveDirectPublicEpubUrl,
        resolveTargetFile = { layout, itemId ->
            layout.directEpubFile(itemId = itemId, createParent = true)
        },
        validateFile = ::isValidCachedEpubFile,
    )

internal suspend fun cacheDirectPublicEpubBestEffort(
    item: InboxItemRow,
    normalizedType: String,
    layout: MediaStorageLayout,
    publicWebFetcher: PublicWebFetcher,
    isFlightActive: () -> Boolean,
    onProgress: StreamProgressListener? = null,
    onFailureReason: ((String) -> Unit)? = null,
): Boolean =
    cacheDirectPublicDocumentBestEffort(
        spec = DIRECT_EPUB_SPEC,
        item = item,
        normalizedType = normalizedType,
        layout = layout,
        publicWebFetcher = publicWebFetcher,
        isFlightActive = isFlightActive,
        onProgress = onProgress,
        onFailureReason = onFailureReason,
    )

internal suspend fun cacheDirectPublicPdfBestEffort(
    item: InboxItemRow,
    normalizedType: String,
    layout: MediaStorageLayout,
    publicWebFetcher: PublicWebFetcher,
    isFlightActive: () -> Boolean,
    onProgress: StreamProgressListener? = null,
    onFailureReason: ((String) -> Unit)? = null,
): Boolean =
    cacheDirectPublicDocumentBestEffort(
        spec = DIRECT_PDF_SPEC,
        item = item,
        normalizedType = normalizedType,
        layout = layout,
        publicWebFetcher = publicWebFetcher,
        isFlightActive = isFlightActive,
        onProgress = onProgress,
        onFailureReason = onFailureReason,
    )

private suspend fun cacheDirectPublicDocumentBestEffort(
    spec: DirectDocumentSpec,
    item: InboxItemRow,
    normalizedType: String,
    layout: MediaStorageLayout,
    publicWebFetcher: PublicWebFetcher,
    isFlightActive: () -> Boolean,
    onProgress: StreamProgressListener? = null,
    onFailureReason: ((String) -> Unit)? = null,
): Boolean {
    if (layout.rootDir == null || !isFlightActive()) return false
    val alreadyCached = withContext(Dispatchers.IO) { spec.isAlreadyCached(layout, item.id) }
    return if (alreadyCached) {
        true
    } else {
        downloadDirectPublicDocument(
            spec = spec,
            item = item,
            normalizedType = normalizedType,
            layout = layout,
            publicWebFetcher = publicWebFetcher,
            isFlightActive = isFlightActive,
            onProgress = onProgress,
            onFailureReason = onFailureReason,
        )
    }
}

private suspend fun downloadDirectPublicDocument(
    spec: DirectDocumentSpec,
    item: InboxItemRow,
    normalizedType: String,
    layout: MediaStorageLayout,
    publicWebFetcher: PublicWebFetcher,
    isFlightActive: () -> Boolean,
    onProgress: StreamProgressListener? = null,
    onFailureReason: ((String) -> Unit)? = null,
): Boolean {
    val directUrl = spec.resolveUrl(item.url, normalizedType)
    val targetFile =
        if (directUrl != null && isFlightActive()) {
            withContext(Dispatchers.IO) { spec.resolveTargetFile(layout, item.id) }
        } else {
            null
        }
    return when {
        directUrl == null -> {
            if (isFlightActive()) onFailureReason?.invoke(spec.missingUrlReason)
            false
        }
        !isFlightActive() -> {
            false
        }
        targetFile == null -> {
            onFailureReason?.invoke(FAILURE_STORAGE_ERROR)
            false
        }
        else -> {
            streamAndValidateDirectDocument(
                spec = spec,
                directUrl = directUrl,
                targetFile = targetFile,
                publicWebFetcher = publicWebFetcher,
                isFlightActive = isFlightActive,
                onProgress = onProgress,
                onFailureReason = onFailureReason,
            )
        }
    }
}

@Suppress("LongParameterList")
private suspend fun persistOnDeviceHydratedArticle(
    dao: RocheDao,
    writeLock: DbWriteLock,
    itemId: String,
    originalHtmlSnapshot: String?,
    originalPlainLen: Int?,
    extracted: Pair<ExtractedWebPageSnapshot, String?>,
    onlyIfBlank: Boolean,
    onlyIfRicher: Boolean,
    upgradePaperStub: Boolean = false,
    markDirty: Boolean,
    nodeId: String,
    shouldPersist: () -> Boolean,
    afterPersistInTx: (suspend (RocheDao, InboxItemRow) -> Unit)?,
    writePriority: DbWritePriority,
): InboxItemRow? =
    writeLock.withWriteTx(dao, writePriority) {
        val snapshot = extracted.first
        val bodyHtml = snapshot.contentHtml?.takeIf { it.isNotBlank() }
        val latest = if (shouldPersist() && bodyHtml != null) dao.getItemById(itemId) else null
        val existingLen = latest?.let {
            resolveExistingPlainLen(
                latestHtml = it.contentHtml,
                originalHtmlSnapshot = originalHtmlSnapshot,
                originalPlainLen = originalPlainLen,
                onlyIfRicher = onlyIfRicher,
            )
        }
        val canApply =
            latest != null &&
                bodyHtml != null &&
                shouldApplyExtractedHtml(
                    existingHtml = latest.contentHtml,
                    existingSummary = latest.summary,
                    onlyIfBlank = onlyIfBlank,
                    onlyIfRicher = onlyIfRicher,
                    upgradePaperStub = upgradePaperStub,
                    existingPlainLen = existingLen,
                    extractedPlainText = extracted.second,
                )
        if (!canApply) {
            null
        } else {
            val persisted =
                dao.saveFetchedArticleInTx(
                    entryId = itemId,
                    bodyHtml = bodyHtml,
                    extractedText = extracted.second,
                    title = snapshot.title,
                    author = snapshot.author,
                    summary = snapshot.summary,
                    thumbnailUrl = snapshot.thumbnailUrl,
                    overwriteText = !onlyIfBlank || upgradePaperStub,
                    markDirty = markDirty,
                    nodeId = nodeId,
                )
            if (persisted != null && afterPersistInTx != null) {
                afterPersistInTx(dao, persisted)
            }
            persisted
        }
    }

private fun resolveExistingPlainLen(
    latestHtml: String?,
    originalHtmlSnapshot: String?,
    originalPlainLen: Int?,
    onlyIfRicher: Boolean,
): Int? =
    when {
        !onlyIfRicher -> null
        latestHtml == originalHtmlSnapshot && originalPlainLen != null -> originalPlainLen
        else -> measurePlainTextLen(latestHtml)
    }

private fun measurePlainTextLen(html: String?): Int {
    val clean = html?.trim().orEmpty()
    if (clean.isEmpty()) return 0
    return extractPlainTextFromHtml(clean).take(MAX_SQLITE_TEXT_CHARS).length
}

@Suppress("LongParameterList")
private fun shouldApplyExtractedHtml(
    existingHtml: String?,
    existingSummary: String?,
    onlyIfBlank: Boolean,
    onlyIfRicher: Boolean,
    upgradePaperStub: Boolean,
    existingPlainLen: Int?,
    extractedPlainText: String?,
): Boolean {
    if (upgradePaperStub && hasFullPaperReaderHtml(existingHtml, existingSummary)) return false
    if (onlyIfBlank && !existingHtml.isNullOrBlank()) return false
    if (!onlyIfRicher) return true
    val newLen = extractedPlainText?.trim()?.length ?: 0
    if (newLen == 0) return false
    val curLen = existingPlainLen ?: measurePlainTextLen(existingHtml)
    return newLen > curLen
}

private suspend fun streamAndValidateDirectDocument(
    spec: DirectDocumentSpec,
    directUrl: String,
    targetFile: File,
    publicWebFetcher: PublicWebFetcher,
    isFlightActive: () -> Boolean,
    onProgress: StreamProgressListener? = null,
    onFailureReason: ((String) -> Unit)? = null,
): Boolean {
    val stagingFile =
        File(targetFile.parentFile, "${spec.fileName}.${System.nanoTime()}$MEDIA_TMP_SUFFIX")
    return try {
        val streamResult =
            publicWebFetcher.streamBinaryToFileDetailed(
                fileUrl = directUrl,
                targetFile = stagingFile,
                maxBytes = spec.maxBytes,
                onProgress = onProgress,
                rejectMarkupPayload = true,
            )
        if (streamResult is StreamToFileResult.Failure) {
            onFailureReason?.invoke(formatStreamFailureReason(streamResult))
            false
        } else {
            val active = isFlightActive()
            val valid = active && withContext(Dispatchers.IO) { spec.validateFile(stagingFile) }
            if (active && !valid) {
                onFailureReason?.invoke(spec.invalidFileReason)
            }
            if (valid && isFlightActive()) {
                promoteStagedDirectDocument(stagingFile, targetFile, isFlightActive)
            } else {
                false
            }
        }
    } finally {
        withContext(NonCancellable + Dispatchers.IO) { runCatching { stagingFile.delete() } }
    }
}

private suspend fun promoteStagedDirectDocument(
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
            runCatchingIgnoring { targetFile.delete() }
        }
        stillActive
    }

private fun isDirectPdfPath(url: String): Boolean {
    val path = extractLowercaseUrlPath(url)
    return path.endsWith(PDF_FILE_EXTENSION) ||
        path.startsWith(PDF_PATH_PREFIX) ||
        path.endsWith(PDF_PATH_SUFFIX)
}

private fun isDirectEpubPath(url: String): Boolean =
    extractLowercaseUrlPath(url).endsWith(EPUB_FILE_EXTENSION)

private fun extractLowercaseUrlPath(url: String): String =
    urlParse(url.trim())?.path.orEmpty().lowercase(Locale.ROOT)

internal const val DIRECT_PDF_FILENAME = "direct_document.pdf"
private const val CONTENT_TYPE_PDF = "pdf"
private const val CONTENT_TYPE_PAPER = "paper"
private const val PDF_FILE_EXTENSION = ".pdf"
private const val EPUB_FILE_EXTENSION = ".epub"
private const val PDF_PATH_PREFIX = "/pdf/"
private const val PDF_PATH_SUFFIX = "/pdf"
private const val ARXIV_PDF_URL_PREFIX = "https://arxiv.org/pdf/"
private const val DIRECT_FALLBACK_LOG_TAG = "OfflineDirectFallbacks"
private const val FAILURE_STORAGE_ERROR = "storage error"
private val NON_ARTICLE_CONTENT_TYPES =
    setOf("audio", "podcast", "video", CONTENT_TYPE_PDF, CONTENT_TYPE_PAPER, CONTENT_TYPE_EPUB)
