package com.grayvines.roche.data

import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.isLocalPdfUrl
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.feeds.MAX_OPML_INPUT_CHARS
import com.grayvines.roche.data.feeds.buildLocalOpmlXml
import com.grayvines.roche.data.feeds.enrichDocumentEntryOnDevice
import com.grayvines.roche.data.feeds.importOpmlOutlinesInDao
import com.grayvines.roche.data.feeds.parseOpmlDocument
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.ProblemDetailsException
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.settings.SettingsRepository
import java.io.File
import kotlinx.coroutines.flow.first

internal const val FEED_LOG_TAG = "FeedRepository"
private const val HTTP_NOT_FOUND = 404
private const val HTTP_METHOD_NOT_ALLOWED = 405

internal fun isMissingEndpointFailure(error: Throwable): Boolean =
    when (error) {
        is ProblemDetailsException ->
            error.statusCode == HTTP_NOT_FOUND || error.statusCode == HTTP_METHOD_NOT_ALLOWED
        is HttpStatusException ->
            error.statusCode == HTTP_NOT_FOUND || error.statusCode == HTTP_METHOD_NOT_ALLOWED
        else -> false
    }

internal suspend fun exportOpmlCore(
    dao: RocheDao,
    settings: SettingsRepository,
    syncManager: SyncManager,
    serverApi: RocheServerApi,
): String {
    val currentSettings = settings.settings.first()
    val endpoint =
        if (syncManager.canAttemptServerAutoRequest(currentSettings)) {
            syncManager.resolveAuthorizedServer(currentSettings)
        } else {
            null
        }
    return if (endpoint != null) {
        runSuspendCatching {
            serverApi.exportOpml(
                serverUrl = endpoint.serverUrl,
                token = endpoint.bearerToken,
            )
        }
            .onFailure { err ->
                RocheLog.warn(
                    FEED_LOG_TAG,
                    "Server OPML export failed; falling back to local",
                    err,
                )
                if (isServerUnreachableFailure(err)) {
                    syncManager.recordServerTransportFailure()
                }
            }
            .getOrElse { buildLocalOpmlXml(dao.getAllFeeds()) }
    } else {
        buildLocalOpmlXml(dao.getAllFeeds())
    }
}

internal suspend fun importOpmlCore(
    database: RocheDatabase,
    settings: SettingsRepository,
    syncManager: SyncManager,
    serverApi: RocheServerApi,
    mutationNotifier: LocalMutationNotifier,
    opmlXml: String,
): Int {
    val trimmed = opmlXml.trim()
    check(trimmed.isNotBlank()) { "OPML file is empty" }
    check(trimmed.length <= MAX_OPML_INPUT_CHARS) { "OPML file is too large" }
    val currentSettings = settings.settings.first()
    val endpoint =
        if (syncManager.canAttemptServerAutoRequest(currentSettings)) {
            syncManager.resolveAuthorizedServer(currentSettings)
        } else {
            null
        }
    val serverImported = endpoint?.let { target ->
        runSuspendCatching {
                serverApi.importOpml(
                    serverUrl = target.serverUrl,
                    token = target.bearerToken,
                    opmlXml = trimmed,
                )
            }
            .fold(
                onSuccess = { imported ->
                    syncManager.syncWithServer()
                    imported
                },
                onFailure = { err ->
                    handleOpmlServerFailure(syncManager, err)
                    null
                },
            )
    }
    return serverImported ?: importOpmlLocally(database, syncManager, mutationNotifier, trimmed)
}

internal suspend fun handleOpmlServerFailure(syncManager: SyncManager, err: Throwable) {
    if (isAuthFailure(err)) {
        syncManager.recordServerAuthFailure(err)
        throw err
    }
    val unreachable = isServerUnreachableFailure(err)
    val canFallback = unreachable || isMissingEndpointFailure(err)
    if (!canFallback) {
        throw err
    }
    RocheLog.warn(
        FEED_LOG_TAG,
        "Server OPML import failed; falling back to local",
        err,
    )
    if (unreachable) {
        syncManager.recordServerTransportFailure()
    }
}

internal suspend fun importOpmlLocally(
    database: RocheDatabase,
    syncManager: SyncManager,
    mutationNotifier: LocalMutationNotifier,
    opmlXml: String,
): Int {
    val outlines = parseOpmlDocument(opmlXml)
    val nodeId = syncManager.currentLocalPeerId()
    val imported = database.inWriteTx { importOpmlOutlinesInDao(database.dao(), outlines, nodeId) }
    if (imported > 0) {
        mutationNotifier.notifyLocalMutation()
    }
    return imported
}

internal suspend fun enrichCatalogEntryOnlineCore(
    dao: RocheDao,
    settings: SettingsRepository,
    syncManager: SyncManager,
    serverApi: RocheServerApi,
    publicWebFetcher: PublicWebFetcher,
    mutationNotifier: LocalMutationNotifier,
    writeLock: DbWriteLock,
    cacheDir: File?,
    cleanId: String,
): Boolean {
    val currentSettings = settings.settings.first()
    val localEntry = dao.getEntryById(cleanId)
    val isLocalOnlyPdf = localEntry?.url?.let(::isLocalPdfUrl) == true
    val endpoint =
        if (!isLocalOnlyPdf && syncManager.canAttemptServerAutoRequest(currentSettings)) {
            syncManager.resolveAuthorizedServer(currentSettings)
        } else {
            null
        }
    var enriched =
        endpoint != null && tryServerCatalogEnrichment(syncManager, serverApi, endpoint, cleanId)
    val deviceEnriched =
        enrichDocumentEntryOnDevice(
            dao = dao,
            publicWebFetcher = publicWebFetcher,
            entryId = cleanId,
            cacheDir = cacheDir,
            forceRefresh = true,
            nodeId = syncManager.currentLocalPeerId(),
            writeLock = writeLock,
        )
    if (deviceEnriched) {
        enriched = true
        mutationNotifier.notifyLocalMutation()
    }
    return enriched
}

internal suspend fun tryServerCatalogEnrichment(
    syncManager: SyncManager,
    serverApi: RocheServerApi,
    endpoint: AuthorizedServerEndpoint,
    cleanId: String,
): Boolean = runSuspendCatching {
    serverApi.enrichCatalogEntry(
        serverUrl = endpoint.serverUrl,
        token = endpoint.bearerToken,
        entryId = cleanId,
    )
}
    .fold(
        onSuccess = { syncManager.syncWithServer().isSuccess },
        onFailure = { err ->
            if (isAuthFailure(err)) {
                syncManager.recordServerAuthFailure(err)
            } else if (isServerUnreachableFailure(err)) {
                syncManager.recordServerTransportFailure()
            }
            false
        },
    )
