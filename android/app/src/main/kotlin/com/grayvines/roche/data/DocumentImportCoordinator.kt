package com.grayvines.roche.data

import com.grayvines.roche.core.ENTRY_KIND_BOOK
import com.grayvines.roche.core.ENTRY_KIND_PAPER
import com.grayvines.roche.core.ExtractedDocumentMetadata
import com.grayvines.roche.core.LOCAL_EPUB_SCHEME
import com.grayvines.roche.core.LOCAL_PDF_SCHEME
import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.SCHEME_ARXIV
import com.grayvines.roche.core.SCHEME_DOC_SHA256
import com.grayvines.roche.core.SCHEME_DOI
import com.grayvines.roche.core.SCHEME_ISBN
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.canonicalizeUrlMatchKey
import com.grayvines.roche.core.encodeCreatorsJson
import com.grayvines.roche.core.extractHostTitle
import com.grayvines.roche.core.extractYearPrefix
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.sanitizePublicHttpUrl
import com.grayvines.roche.data.feeds.LocalDocumentFormat
import com.grayvines.roche.data.feeds.MIME_TYPE_EPUB
import com.grayvines.roche.data.feeds.MIME_TYPE_PDF
import com.grayvines.roche.data.feeds.SharedDocumentCacheStore
import com.grayvines.roche.data.feeds.StagedLocalDocument
import com.grayvines.roche.data.feeds.extractEpubMetadataResultOnDevice
import com.grayvines.roche.data.feeds.extractPdfMetadataOnDevice
import com.grayvines.roche.data.feeds.persistExtractedEpubCover
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.MAX_SQLITE_SUMMARY_CHARS
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.ensureWantToReadSpecExists
import com.grayvines.roche.data.local.followMergedIdInDao
import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.ProblemDetailsException
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.remote.UploadedDocumentDto
import com.grayvines.roche.data.remote.formatProblemDetailsMessage
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.media.MediaStorageLayout
import com.grayvines.roche.media.OfflineCacheManager
import com.grayvines.roche.media.findCachedEpubFileForEntry
import com.grayvines.roche.media.findCachedPdfFileForEntry
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import uniffi.roche_core_ffi.hlcResolveOrSynthesize

private const val DOC_IMPORT_LOG_TAG = "RocheDocImport"
private const val INBOX_STATE_NONE = "none"
private const val INBOX_STATE_DELETED = "deleted"
private const val IDENT_SCHEME_URL = "url"
private const val EMPTY_HLC = ""
private const val SERVER_TIME_WITNESS_NODE = "server"
private const val UPLOAD_STATUS_EXISTING = "existing"
private const val UPLOAD_STATUS_DEDUPLICATED = "deduplicated"
private const val DEFAULT_EPUB_TITLE = "Untitled Book"
private const val DEFAULT_PDF_TITLE = "Untitled Document"
private const val FALLBACK_FEED_EPUB = "EPUB"
private const val FALLBACK_FEED_PDF = "PDF"
private const val LOCAL_FALLBACK_FEED_EPUB = "Local EPUB"
private const val LOCAL_FALLBACK_FEED_PDF = "Local PDF"
private const val ERROR_IMPORT_FAILED = "Could not import document"
private const val ERROR_UPLOAD_INVALID_RESPONSE = "Server returned an invalid upload response"
private const val ERROR_LOCAL_STORAGE_LIMIT =
    "Could not save document to offline storage (storage limit reached)"
private const val HTTP_CLIENT_ERROR_MIN = 400
private const val HTTP_CLIENT_ERROR_MAX = 499
private const val HTTP_NOT_FOUND = 404
private const val HTTP_METHOD_NOT_ALLOWED = 405
private const val HTTP_TOO_MANY_REQUESTS = 429
private val FALLBACK_CLIENT_STATUS_CODES =
    setOf(HTTP_NOT_FOUND, HTTP_METHOD_NOT_ALLOWED, HTTP_TOO_MANY_REQUESTS)

sealed interface DocumentImportOutcome {
    data class Imported(
        val entryId: String,
        val title: String,
        val format: LocalDocumentFormat,
        val uploadedToServer: Boolean,
        val deduplicated: Boolean,
    ) : DocumentImportOutcome

    data class Failed(val message: String) : DocumentImportOutcome
}

private sealed interface ServerUploadAttempt {
    data class Completed(val outcome: DocumentImportOutcome) : ServerUploadAttempt

    data object FallbackLocal : ServerUploadAttempt
}

internal data class ServerUploadedStubInput(
    val entryId: String,
    val staged: StagedLocalDocument,
    val metadata: ExtractedDocumentMetadata,
    val title: String,
    val contentType: String,
    val sourceUrl: String?,
    val serverTimeMs: Long?,
    val isCachedOffline: Boolean,
    val wantToRead: Boolean,
)

/**
 * Unified import coordinator shared by `ACTION_VIEW`, `ACTION_SEND`, and SAF `OpenDocument`
 * pickers. Performs single-pass staging + SHA-256 deduplication, metadata extraction, paired server
 * upload with client-error propagation, and atomic offline local fallback with rollback.
 */
class DocumentImportCoordinator
internal constructor(
    private val database: RocheDatabase,
    private val repository: RocheRepository,
    private val serverApi: RocheServerApi,
    private val settings: SettingsRepository,
    private val sharedDocumentCacheStore: SharedDocumentCacheStore,
    private val mediaStorageLayout: MediaStorageLayout,
    private val offlineCacheManager: OfflineCacheManager = repository.offlineCacheManager,
    private val scheduleImmediateSync: () -> Unit = {},
) {
    suspend fun importDocument(
        stream: InputStream,
        displayName: String?,
        hintedMimeType: String?,
        wantToRead: Boolean = true,
        sourceUrl: String? = null,
    ): DocumentImportOutcome {
        val hintedFormat = resolveHintedDocumentFormat(hintedMimeType, displayName)
        val validatedSourceUrl = sourceUrl?.trim()?.let(::sanitizePublicHttpUrl)
        val staged =
            sharedDocumentCacheStore.stageStream(stream, hintedFormat).getOrElse { err ->
                return DocumentImportOutcome.Failed(err.message ?: ERROR_IMPORT_FAILED)
            }
        return try {
            importStagedDocument(
                staged = staged,
                displayName = displayName,
                sourceUrl = validatedSourceUrl,
                wantToRead = wantToRead,
            )
        } finally {
            deleteTempFileQuietly(staged.tempFile)
        }
    }

    private suspend fun importStagedDocument(
        staged: StagedLocalDocument,
        displayName: String?,
        sourceUrl: String?,
        wantToRead: Boolean,
    ): DocumentImportOutcome {
        val duplicate = findOrRestoreDuplicate(staged, displayName)
        if (duplicate != null) return duplicate
        return extractLocalDocumentMetadata(staged, sourceUrl)
            .fold(
                onSuccess = { (metadata, coverBytes) ->
                    uploadOrSaveLocally(
                        staged = staged,
                        metadata = metadata,
                        coverBytes = coverBytes,
                        displayName = displayName,
                        sourceUrl = sourceUrl,
                        wantToRead = wantToRead,
                    )
                },
                onFailure = { err ->
                    DocumentImportOutcome.Failed(err.message ?: ERROR_IMPORT_FAILED)
                },
            )
    }

    private suspend fun uploadOrSaveLocally(
        staged: StagedLocalDocument,
        metadata: ExtractedDocumentMetadata,
        coverBytes: ByteArray?,
        displayName: String?,
        sourceUrl: String?,
        wantToRead: Boolean,
    ): DocumentImportOutcome {
        val resolvedTitle = resolveImportTitle(metadata.title, displayName, staged.format)
        return when (
            val uploadAttempt =
                attemptServerUpload(
                    staged = staged,
                    metadata = metadata,
                    coverBytes = coverBytes,
                    displayName = displayName,
                    resolvedTitle = resolvedTitle,
                    sourceUrl = sourceUrl,
                    wantToRead = wantToRead,
                )
        ) {
            is ServerUploadAttempt.Completed -> uploadAttempt.outcome
            ServerUploadAttempt.FallbackLocal ->
                createLocalOnlyDocument(
                    staged = staged,
                    metadata = metadata,
                    coverBytes = coverBytes,
                    resolvedTitle = resolvedTitle,
                    sourceUrl = sourceUrl,
                    wantToRead = wantToRead,
                )
        }
    }

    private suspend fun findOrRestoreDuplicate(
        staged: StagedLocalDocument,
        displayName: String?,
    ): DocumentImportOutcome.Imported? {
        val dao = database.dao()
        val existingId =
            dao.findLiveEntryIdByIdentifier(SCHEME_DOC_SHA256, staged.sha256) ?: return null
        if (!hasCachedDocumentFile(existingId, staged.format)) {
            val committed =
                commitStagedUnderCacheLock(
                    entryId = existingId,
                    staged = staged,
                    allowOverwriteExisting = false,
                    coverBytes = null,
                )
            if (committed != null) {
                database.writeLock.withBackgroundLock {
                    dao.updateItemCachedOffline(existingId, true)
                }
            }
        }
        val existingTitle =
            dao.getEntryById(existingId)?.title?.trim()?.takeIf { it.isNotEmpty() }
                ?: resolveImportTitle(null, displayName, staged.format)
        return DocumentImportOutcome.Imported(
            entryId = existingId,
            title = existingTitle,
            format = staged.format,
            uploadedToServer = false,
            deduplicated = true,
        )
    }

    private suspend fun attemptServerUpload(
        staged: StagedLocalDocument,
        metadata: ExtractedDocumentMetadata,
        coverBytes: ByteArray?,
        displayName: String?,
        resolvedTitle: String,
        sourceUrl: String?,
        wantToRead: Boolean,
    ): ServerUploadAttempt {
        val currentSettings = settings.settings.first()
        val endpoint =
            repository.sync.resolveAuthorizedServer(currentSettings)
                ?: return ServerUploadAttempt.FallbackLocal
        val uploadResult = runSuspendCatching {
            serverApi.uploadDocument(
                serverUrl = endpoint.serverUrl,
                token = endpoint.bearerToken,
                file = staged.tempFile,
                contentType = staged.format.mimeType,
                filename = displayName,
                title = resolvedTitle,
                wantToRead = wantToRead,
            )
        }
        return uploadResult.fold(
            onSuccess = { dto ->
                ServerUploadAttempt.Completed(
                    finalizeServerUploadedDocument(
                        staged = staged,
                        metadata = metadata,
                        coverBytes = coverBytes,
                        resolvedTitle = resolvedTitle,
                        sourceUrl = sourceUrl,
                        wantToRead = wantToRead,
                        dto = dto,
                    )
                )
            },
            onFailure = { err -> classifyServerUploadFailure(err) },
        )
    }

    private suspend fun classifyServerUploadFailure(err: Throwable): ServerUploadAttempt =
        when {
            isAuthFailure(err) -> {
                repository.sync.recordServerAuthFailure(err)
                ServerUploadAttempt.Completed(
                    DocumentImportOutcome.Failed(formatUploadErrorMessage(err))
                )
            }
            isClientUploadRejection(err) -> {
                ServerUploadAttempt.Completed(
                    DocumentImportOutcome.Failed(formatUploadErrorMessage(err))
                )
            }
            else -> {
                if (isServerUnreachableFailure(err)) {
                    repository.sync.recordServerTransportFailure()
                }
                RocheLog.warn(
                    DOC_IMPORT_LOG_TAG,
                    "Server document upload unavailable; falling back to local storage",
                    err,
                )
                ServerUploadAttempt.FallbackLocal
            }
        }

    private suspend fun finalizeServerUploadedDocument(
        staged: StagedLocalDocument,
        metadata: ExtractedDocumentMetadata,
        coverBytes: ByteArray?,
        resolvedTitle: String,
        sourceUrl: String?,
        wantToRead: Boolean,
        dto: UploadedDocumentDto,
    ): DocumentImportOutcome {
        val rawEntryId = dto.entryId.trim()
        if (rawEntryId.isEmpty()) {
            return DocumentImportOutcome.Failed(ERROR_UPLOAD_INVALID_RESPONSE)
        }
        val entryId = followMergedIdInDao(database.dao(), rawEntryId) ?: rawEntryId
        val finalTitle = dto.title?.trim()?.takeIf { it.isNotEmpty() } ?: resolvedTitle
        val cachedFile =
            commitStagedUnderCacheLock(
                entryId = entryId,
                staged = staged,
                allowOverwriteExisting = true,
                coverBytes = coverBytes,
            )
        val contentType =
            dto.contentType?.trim()?.takeIf { it.isNotEmpty() } ?: staged.format.contentTypeWire
        val stub =
            ServerUploadedStubInput(
                entryId = entryId,
                staged = staged,
                metadata = metadata,
                title = finalTitle,
                contentType = contentType,
                sourceUrl = sourceUrl,
                serverTimeMs = dto.serverTimeMs,
                isCachedOffline = cachedFile != null,
                wantToRead = wantToRead,
            )
        val canonicalEntryId = persistServerUploadedEntryStub(stub)
        repository.sync.notifyLocalMutation()
        scheduleImmediateSync()
        return DocumentImportOutcome.Imported(
            entryId = canonicalEntryId,
            title = finalTitle,
            format = staged.format,
            uploadedToServer = true,
            deduplicated = isDeduplicatedUploadStatus(dto.status),
        )
    }

    private suspend fun persistServerUploadedEntryStub(stub: ServerUploadedStubInput): String {
        repository.catalog.ensureSystemSeeded()
        val nodeId = repository.sync.currentLocalPeerId()
        val nowIso = nowUtcIso()
        return database.inWriteTx {
            writeServerUploadedStubInTx(
                dao = database.dao(),
                stub = stub,
                nowIso = nowIso,
                nodeId = nodeId,
            )
        }
    }

    private suspend fun createLocalOnlyDocument(
        staged: StagedLocalDocument,
        metadata: ExtractedDocumentMetadata,
        coverBytes: ByteArray?,
        resolvedTitle: String,
        sourceUrl: String?,
        wantToRead: Boolean,
    ): DocumentImportOutcome {
        val entryId = UUID.randomUUID().toString()
        val entryUrl = sourceUrl ?: buildLocalDocumentUrl(entryId, staged.format)
        val cachedFile =
            commitStagedUnderCacheLock(
                entryId = entryId,
                staged = staged,
                allowOverwriteExisting = false,
                coverBytes = coverBytes,
            ) ?: return DocumentImportOutcome.Failed(ERROR_LOCAL_STORAGE_LIMIT)
        val persisted =
            try {
                runSuspendCatching {
                    persistLocalOnlyEntry(
                        entryId = entryId,
                        entryUrl = entryUrl,
                        hasPublicSourceUrl = sourceUrl != null,
                        staged = staged,
                        metadata = metadata,
                        title = resolvedTitle,
                        wantToRead = wantToRead,
                    )
                }
            } catch (ce: CancellationException) {
                rollbackLocalCachedItem(entryId, cachedFile)
                throw ce
            }
        return persisted.fold(
            onSuccess = {
                repository.sync.notifyLocalMutation()
                DocumentImportOutcome.Imported(
                    entryId = entryId,
                    title = resolvedTitle,
                    format = staged.format,
                    uploadedToServer = false,
                    deduplicated = false,
                )
            },
            onFailure = { err ->
                rollbackLocalCachedItem(entryId, cachedFile)
                DocumentImportOutcome.Failed(err.message ?: ERROR_IMPORT_FAILED)
            },
        )
    }

    private suspend fun persistLocalOnlyEntry(
        entryId: String,
        entryUrl: String,
        hasPublicSourceUrl: Boolean,
        staged: StagedLocalDocument,
        metadata: ExtractedDocumentMetadata,
        title: String,
        wantToRead: Boolean,
    ) {
        repository.catalog.ensureSystemSeeded()
        val nodeId = repository.sync.currentLocalPeerId()
        val nowIso = nowUtcIso()
        val isSyncable = hasPublicSourceUrl && isSyncableItemUrl(entryUrl)
        val fallbackFeedTitle =
            if (hasPublicSourceUrl) {
                extractHostTitle(entryUrl).takeIf { it.isNotBlank() }
                    ?: localFallbackFeedTitleFor(staged.format)
            } else {
                localFallbackFeedTitleFor(staged.format)
            }
        database.inWriteTx {
            val dao = database.dao()
            val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
            dao.upsertEntry(
                buildDocumentEntryEntity(
                    entryId = entryId,
                    format = staged.format,
                    title = title,
                    url = entryUrl,
                    metadata = metadata,
                    nowIso = nowIso,
                    hlc = hlc,
                    isLocalDirty = isSyncable,
                    urlMatchKey = if (isSyncable) canonicalizeUrlMatchKey(entryUrl) else null,
                )
            )
            dao.upsertEntryContent(
                EntryContentEntity(
                    entryId = entryId,
                    contentType = staged.format.contentTypeWire,
                    fallbackFeedTitle = fallbackFeedTitle,
                )
            )
            dao.upsertEntryState(
                EntryStateEntity(
                    entryId = entryId,
                    inboxState = INBOX_STATE_NONE,
                    updatedAt = nowIso,
                    isCachedOffline = true,
                    hlc = hlc,
                    isLocalDirty = isSyncable,
                )
            )
            insertDocumentIdentifiersInTx(dao, entryId, staged.sha256, entryUrl, metadata)
            if (wantToRead) {
                attachWantToReadMembershipInTx(
                    dao = dao,
                    entryId = entryId,
                    nowIso = nowIso,
                    hlc = hlc,
                    nodeId = nodeId,
                    markDirty = isSyncable,
                )
            }
        }
    }

    private suspend fun commitStagedUnderCacheLock(
        entryId: String,
        staged: StagedLocalDocument,
        allowOverwriteExisting: Boolean,
        coverBytes: ByteArray?,
    ): File? {
        var committedFile: File? = null
        offlineCacheManager.withItemFileWrite(entryId) {
            val file =
                sharedDocumentCacheStore.commitStagedToItemDir(
                    staged = staged,
                    itemId = entryId,
                    allowOverwriteExisting = allowOverwriteExisting,
                )
            committedFile = file
            if (file != null) {
                persistCoverBestEffort(staged.format, entryId, coverBytes)
                true
            } else {
                false
            }
        }
        return committedFile
    }

    private suspend fun persistCoverBestEffort(
        format: LocalDocumentFormat,
        entryId: String,
        coverBytes: ByteArray?,
    ) {
        if (format != LocalDocumentFormat.EPUB || coverBytes == null) return
        withContext(Dispatchers.IO) {
            runCatchingIgnoring {
                persistExtractedEpubCover(mediaStorageLayout, entryId, coverBytes)
            }
        }
    }

    private suspend fun rollbackLocalCachedItem(entryId: String, cachedFile: File) {
        withContext(NonCancellable + Dispatchers.IO) {
            runCatchingIgnoring {
                offlineCacheManager.evictCachedItemFiles(entryId)
                val itemDir = mediaStorageLayout.strictItemDir(entryId)
                if (itemDir != null && itemDir.exists()) {
                    itemDir.deleteRecursively()
                } else if (cachedFile.exists()) {
                    cachedFile.delete()
                }
            }
        }
    }

    private suspend fun hasCachedDocumentFile(
        entryId: String,
        format: LocalDocumentFormat,
    ): Boolean =
        withContext(Dispatchers.IO) {
            when (format) {
                LocalDocumentFormat.EPUB ->
                    findCachedEpubFileForEntry(mediaStorageLayout.rootDir, entryId) != null
                LocalDocumentFormat.PDF ->
                    findCachedPdfFileForEntry(mediaStorageLayout.rootDir, entryId) != null
            }
        }

    private suspend fun deleteTempFileQuietly(tempFile: File) {
        withContext(NonCancellable + Dispatchers.IO) {
            runCatchingIgnoring {
                if (tempFile.exists()) {
                    tempFile.delete()
                }
            }
        }
    }
}

internal suspend fun extractLocalDocumentMetadata(
    staged: StagedLocalDocument,
    sourceUrl: String?,
): Result<Pair<ExtractedDocumentMetadata, ByteArray?>> =
    when (staged.format) {
        LocalDocumentFormat.EPUB -> {
            extractEpubMetadataResultOnDevice(staged.tempFile).map { epub ->
                epub.metadata to epub.coverBytes
            }
        }
        LocalDocumentFormat.PDF -> {
            val pdfMeta = runSuspendCatching {
                extractPdfMetadataOnDevice(
                    pdfFile = staged.tempFile,
                    pdfBytes = null,
                    sourceUrl = sourceUrl,
                    publicWebFetcher = null,
                )
            }
                .getOrDefault(ExtractedDocumentMetadata())
            Result.success(pdfMeta to null)
        }
    }

internal suspend fun writeServerUploadedStubInTx(
    dao: RocheDao,
    stub: ServerUploadedStubInput,
    nowIso: String,
    nodeId: String,
): String {
    val canonicalId = followMergedIdInDao(dao, stub.entryId) ?: stub.entryId
    witnessServerTimeInTx(dao, stub.serverTimeMs, nodeId)
    if (dao.getEntryById(canonicalId) == null) {
        dao.upsertEntry(
            buildDocumentEntryEntity(
                entryId = canonicalId,
                format = stub.staged.format,
                title = stub.title,
                url = stub.sourceUrl,
                metadata = stub.metadata,
                nowIso = nowIso,
                hlc = EMPTY_HLC,
            )
        )
    }
    upsertServerEntryContentInTx(dao, canonicalId, stub.staged.format, stub.contentType)
    upsertServerEntryStateInTx(dao, canonicalId, stub.isCachedOffline, nowIso)
    insertDocumentIdentifiersInTx(
        dao,
        canonicalId,
        stub.staged.sha256,
        stub.sourceUrl,
        stub.metadata,
    )
    if (stub.wantToRead) {
        attachWantToReadMembershipInTx(dao, canonicalId, nowIso, EMPTY_HLC, nodeId = null)
    }
    return canonicalId
}

internal suspend fun witnessServerTimeInTx(
    dao: RocheDao,
    serverTimeMs: Long?,
    nodeId: String,
) {
    val remoteMs = serverTimeMs?.takeIf { it > 0L } ?: return
    val synthesizedHlc =
        hlcResolveOrSynthesize(
            rawHlc = null,
            fallbackMs = remoteMs,
            nowMs = remoteMs,
            peerId = SERVER_TIME_WITNESS_NODE,
        )
    PersistedHlcClock.witnessInTx(
        dao = dao,
        nodeId = nodeId,
        remoteHlcValues = listOf(synthesizedHlc),
    )
}

internal suspend fun upsertServerEntryContentInTx(
    dao: RocheDao,
    entryId: String,
    format: LocalDocumentFormat,
    contentType: String,
) {
    val existingContent = dao.getEntryContentById(entryId)
    if (existingContent == null) {
        dao.upsertEntryContent(
            EntryContentEntity(
                entryId = entryId,
                contentType = contentType,
                fallbackFeedTitle = serverFallbackFeedTitleFor(format),
            )
        )
    } else if (!existingContent.contentType.equals(contentType, ignoreCase = true)) {
        dao.upsertEntryContent(
            existingContent.copy(
                contentType = contentType,
                fallbackFeedTitle =
                    existingContent.fallbackFeedTitle ?: serverFallbackFeedTitleFor(format),
            )
        )
    }
}

internal suspend fun upsertServerEntryStateInTx(
    dao: RocheDao,
    entryId: String,
    isCachedOffline: Boolean,
    nowIso: String,
) {
    val existingState = dao.getEntryStateById(entryId)
    when {
        existingState == null -> {
            dao.upsertEntryState(
                EntryStateEntity(
                    entryId = entryId,
                    inboxState = INBOX_STATE_NONE,
                    updatedAt = nowIso,
                    isCachedOffline = isCachedOffline,
                    hlc = EMPTY_HLC,
                    isLocalDirty = false,
                )
            )
        }
        existingState.inboxState.equals(INBOX_STATE_DELETED, ignoreCase = true) -> {
            dao.upsertEntryState(
                existingState.copy(
                    inboxState = INBOX_STATE_NONE,
                    updatedAt = nowIso,
                    isCachedOffline = isCachedOffline,
                    hlc = EMPTY_HLC,
                    isLocalDirty = false,
                )
            )
        }
        isCachedOffline && !existingState.isCachedOffline -> {
            dao.updateItemCachedOffline(entryId, true)
        }
    }
}

internal suspend fun attachWantToReadMembershipInTx(
    dao: RocheDao,
    entryId: String,
    nowIso: String,
    hlc: String,
    nodeId: String?,
    markDirty: Boolean = false,
) {
    if (nodeId != null) {
        dao.ensureWantToReadSpecExists(markDirty = markDirty, nodeId = nodeId)
    } else {
        dao.ensureWantToReadSpecExists(markDirty = markDirty)
    }
    if (dao.hasCollectionMembership(WANT_TO_READ_COLLECTION_ID, entryId) == 0) {
        dao.upsertCollectionEntry(
            CollectionEntryEntity(
                collectionId = WANT_TO_READ_COLLECTION_ID,
                entryId = entryId,
                position = null,
                addedAt = nowIso,
                hlc = hlc,
                isLocalDirty = markDirty,
            )
        )
    }
}

internal fun buildDocumentEntryEntity(
    entryId: String,
    format: LocalDocumentFormat,
    title: String,
    url: String?,
    metadata: ExtractedDocumentMetadata,
    nowIso: String,
    hlc: String,
    isLocalDirty: Boolean = false,
    urlMatchKey: String? = null,
): EntryEntity =
    EntryEntity(
        id = entryId,
        kind = entryKindFor(format),
        title = title,
        creatorsJson = encodeCreatorsJson(metadata.authors),
        url = url,
        publishedAt = metadata.publishedAt,
        releaseYear = metadata.releaseYear ?: extractYearPrefix(metadata.publishedAt),
        summary = metadata.summary?.take(MAX_SQLITE_SUMMARY_CHARS),
        createdAt = nowIso,
        updatedAt = nowIso,
        hlc = hlc,
        isLocalDirty = isLocalDirty,
        urlMatchKey = urlMatchKey,
    )

internal suspend fun insertDocumentIdentifiersInTx(
    dao: RocheDao,
    entryId: String,
    sha256: String,
    entryUrl: String?,
    metadata: ExtractedDocumentMetadata,
) {
    dao.insertEntryIdentifierIgnore(EntryIdentifierEntity(SCHEME_DOC_SHA256, sha256, entryId))
    entryUrl
        ?.let(::canonicalizeSyncUrl)
        ?.takeIf { it.isNotEmpty() }
        ?.let { canon ->
            dao.insertEntryIdentifierIgnore(EntryIdentifierEntity(IDENT_SCHEME_URL, canon, entryId))
        }
    metadata.isbn?.let { isbn ->
        dao.insertEntryIdentifierIgnore(EntryIdentifierEntity(SCHEME_ISBN, isbn, entryId))
    }
    metadata.doi?.let { doi ->
        dao.insertEntryIdentifierIgnore(EntryIdentifierEntity(SCHEME_DOI, doi, entryId))
    }
    metadata.arxivId?.let { arxiv ->
        dao.insertEntryIdentifierIgnore(EntryIdentifierEntity(SCHEME_ARXIV, arxiv, entryId))
    }
}

internal fun resolveHintedDocumentFormat(
    hintedMimeType: String?,
    displayName: String?,
): LocalDocumentFormat? {
    val cleanMime = hintedMimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
    val cleanName = displayName?.trim().orEmpty()
    return when {
        cleanMime == MIME_TYPE_EPUB -> LocalDocumentFormat.EPUB
        cleanMime == MIME_TYPE_PDF -> LocalDocumentFormat.PDF
        cleanName.endsWith(LocalDocumentFormat.EPUB.extension, ignoreCase = true) ->
            LocalDocumentFormat.EPUB
        cleanName.endsWith(LocalDocumentFormat.PDF.extension, ignoreCase = true) ->
            LocalDocumentFormat.PDF
        else -> null
    }
}

internal fun stripDocumentDisplayNameExtension(displayName: String?): String? {
    val trimmed = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val ext =
        LocalDocumentFormat.entries.map(LocalDocumentFormat::extension).firstOrNull { candidate ->
            trimmed.endsWith(candidate, ignoreCase = true) && trimmed.length > candidate.length
        }
    return if (ext != null) trimmed.dropLast(ext.length).trim() else trimmed
}

internal fun resolveImportTitle(
    extractedTitle: String?,
    displayName: String?,
    format: LocalDocumentFormat,
): String =
    extractedTitle?.trim()?.takeIf { it.isNotEmpty() }
        ?: stripDocumentDisplayNameExtension(displayName)?.takeIf { it.isNotEmpty() }
        ?: defaultDocumentTitleFor(format)

private fun defaultDocumentTitleFor(format: LocalDocumentFormat): String =
    when (format) {
        LocalDocumentFormat.EPUB -> DEFAULT_EPUB_TITLE
        LocalDocumentFormat.PDF -> DEFAULT_PDF_TITLE
    }

internal fun entryKindFor(format: LocalDocumentFormat): String =
    when (format) {
        LocalDocumentFormat.EPUB -> ENTRY_KIND_BOOK
        LocalDocumentFormat.PDF -> ENTRY_KIND_PAPER
    }

internal fun serverFallbackFeedTitleFor(format: LocalDocumentFormat): String =
    when (format) {
        LocalDocumentFormat.EPUB -> FALLBACK_FEED_EPUB
        LocalDocumentFormat.PDF -> FALLBACK_FEED_PDF
    }

internal fun localFallbackFeedTitleFor(format: LocalDocumentFormat): String =
    when (format) {
        LocalDocumentFormat.EPUB -> LOCAL_FALLBACK_FEED_EPUB
        LocalDocumentFormat.PDF -> LOCAL_FALLBACK_FEED_PDF
    }

internal fun buildLocalDocumentUrl(entryId: String, format: LocalDocumentFormat): String =
    when (format) {
        LocalDocumentFormat.EPUB -> "$LOCAL_EPUB_SCHEME$entryId"
        LocalDocumentFormat.PDF -> "$LOCAL_PDF_SCHEME$entryId"
    }

internal fun isDeduplicatedUploadStatus(status: String): Boolean =
    status.equals(UPLOAD_STATUS_EXISTING, ignoreCase = true) ||
        status.equals(UPLOAD_STATUS_DEDUPLICATED, ignoreCase = true)

internal fun isClientUploadRejection(err: Throwable): Boolean {
    val statusCode =
        when (err) {
            is ProblemDetailsException -> err.statusCode
            is HttpStatusException -> err.statusCode
            else -> null
        }
    return statusCode != null &&
        statusCode in HTTP_CLIENT_ERROR_MIN..HTTP_CLIENT_ERROR_MAX &&
        statusCode !in FALLBACK_CLIENT_STATUS_CODES
}

internal fun formatUploadErrorMessage(err: Throwable): String =
    if (err is ProblemDetailsException) {
        formatProblemDetailsMessage(err)
    } else {
        err.message?.takeIf { it.isNotBlank() } ?: ERROR_IMPORT_FAILED
    }
