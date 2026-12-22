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
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.SettingsRepository
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.first

private const val HTTP_NOT_FOUND = 404
private const val HTTP_METHOD_NOT_ALLOWED = 405

internal data class CatalogEnrichOutcome(
    val enriched: Boolean,
    val shouldRetryAutoEnrich: Boolean = false,
)

private enum class ServerEnrichAttempt {
    COMPLETED,
    SKIPPED_LOCAL_ONLY,
    UNREACHABLE_OR_BACKOFF,
}

private data class ServerEnrichResult(
    val enriched: Boolean,
    val attempt: ServerEnrichAttempt,
    val failure: Throwable? = null,
)

private fun isHttpNotFound(error: Throwable): Boolean =
    when (error) {
        is ProblemDetailsException -> error.statusCode == HTTP_NOT_FOUND
        is HttpStatusException -> error.statusCode == HTTP_NOT_FOUND
        else -> false
    }

private fun isMissingEndpointFailure(error: Throwable): Boolean =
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

private suspend fun handleOpmlServerFailure(syncManager: SyncManager, err: Throwable) {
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

private suspend fun importOpmlLocally(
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
    forceRefresh: Boolean = false,
): CatalogEnrichOutcome {
    val currentSettings = settings.settings.first()
    val localEntry = dao.getEntryById(cleanId)
    val isLocalOnlyPdf = localEntry?.url?.let(::isLocalPdfUrl) == true
    val serverResult =
        runServerCatalogEnrichmentStep(
            currentSettings = currentSettings,
            isLocalOnlyPdf = isLocalOnlyPdf,
            syncManager = syncManager,
            serverApi = serverApi,
            cleanId = cleanId,
            forceRefresh = forceRefresh,
        )
    var enriched = serverResult.enriched
    val deviceEnriched =
        enrichDocumentEntryOnDevice(
            dao = dao,
            publicWebFetcher = publicWebFetcher,
            entryId = cleanId,
            cacheDir = cacheDir,
            forceRefresh = forceRefresh,
            nodeId = syncManager.currentLocalPeerId(),
            writeLock = writeLock,
        )
    if (deviceEnriched) {
        enriched = true
        mutationNotifier.notifyLocalMutation()
    }
    if (forceRefresh && !enriched && serverResult.failure != null) {
        throw serverResult.failure
    }
    val shouldRetryAuto =
        !forceRefresh &&
            !enriched &&
            serverResult.attempt == ServerEnrichAttempt.UNREACHABLE_OR_BACKOFF
    return CatalogEnrichOutcome(enriched = enriched, shouldRetryAutoEnrich = shouldRetryAuto)
}

private suspend fun runServerCatalogEnrichmentStep(
    currentSettings: Settings,
    isLocalOnlyPdf: Boolean,
    syncManager: SyncManager,
    serverApi: RocheServerApi,
    cleanId: String,
    forceRefresh: Boolean,
): ServerEnrichResult {
    if (isLocalOnlyPdf) {
        return ServerEnrichResult(
            enriched = false,
            attempt = ServerEnrichAttempt.SKIPPED_LOCAL_ONLY,
        )
    }
    if (forceRefresh) {
        syncManager.resetServerBackoff()
    }
    val canCallServer = forceRefresh || syncManager.canAttemptServerAutoRequest(currentSettings)
    val endpoint = if (canCallServer) syncManager.resolveAuthorizedServer(currentSettings) else null
    val configuredButUnreachable =
        forceRefresh &&
            currentSettings.serverUrl.isNotBlank() &&
            currentSettings.bearerToken.isNotBlank()
    return if (endpoint != null) {
        tryServerCatalogEnrichment(
            syncManager = syncManager,
            serverApi = serverApi,
            endpoint = endpoint,
            cleanId = cleanId,
            forceRefresh = forceRefresh,
        )
    } else {
        ServerEnrichResult(
            enriched = false,
            attempt = ServerEnrichAttempt.UNREACHABLE_OR_BACKOFF,
            failure =
                if (configuredButUnreachable) {
                    IOException("Server unreachable (VPN required)")
                } else {
                    null
                },
        )
    }
}

private suspend fun tryServerCatalogEnrichment(
    syncManager: SyncManager,
    serverApi: RocheServerApi,
    endpoint: AuthorizedServerEndpoint,
    cleanId: String,
    forceRefresh: Boolean,
): ServerEnrichResult =
    executeServerEnrichmentWithRecovery(
            syncManager = syncManager,
            serverApi = serverApi,
            endpoint = endpoint,
            cleanId = cleanId,
            forceRefresh = forceRefresh,
        )
        .fold(
            onSuccess = {
                val syncResult = syncManager.syncWithServer()
                ServerEnrichResult(
                    enriched = syncResult.isSuccess,
                    attempt =
                        if (syncResult.isSuccess) {
                            ServerEnrichAttempt.COMPLETED
                        } else {
                            ServerEnrichAttempt.UNREACHABLE_OR_BACKOFF
                        },
                    failure = syncResult.exceptionOrNull(),
                )
            },
            onFailure = { err -> handleServerEnrichmentFailure(syncManager, err) },
        )

private suspend fun executeServerEnrichmentWithRecovery(
    syncManager: SyncManager,
    serverApi: RocheServerApi,
    endpoint: AuthorizedServerEndpoint,
    cleanId: String,
    forceRefresh: Boolean,
): Result<Unit> {
    var attempt = invokeServerEnrichment(serverApi, endpoint, cleanId, forceRefresh)
    val firstError = attempt.exceptionOrNull()
    if (firstError != null && isHttpNotFound(firstError)) {
        val pushed = syncManager.syncWithServer()
        if (pushed.isSuccess) {
            attempt = invokeServerEnrichment(serverApi, endpoint, cleanId, forceRefresh)
        }
    }
    val recoveredError = attempt.exceptionOrNull()
    if (forceRefresh && recoveredError != null && isMissingEndpointFailure(recoveredError)) {
        attempt = invokeServerEnrichment(serverApi, endpoint, cleanId, forceRefresh = false)
    }
    return attempt
}

private suspend fun invokeServerEnrichment(
    serverApi: RocheServerApi,
    endpoint: AuthorizedServerEndpoint,
    cleanId: String,
    forceRefresh: Boolean,
): Result<Unit> = runSuspendCatching {
    if (forceRefresh) {
        serverApi.refreshCatalogEntryMetadata(
            serverUrl = endpoint.serverUrl,
            token = endpoint.bearerToken,
            entryId = cleanId,
        )
    } else {
        serverApi.enrichCatalogEntry(
            serverUrl = endpoint.serverUrl,
            token = endpoint.bearerToken,
            entryId = cleanId,
        )
    }
}

private suspend fun handleServerEnrichmentFailure(
    syncManager: SyncManager,
    err: Throwable,
): ServerEnrichResult {
    val authFailed = isAuthFailure(err)
    val unreachable = isServerUnreachableFailure(err)
    if (authFailed) {
        syncManager.recordServerAuthFailure(err)
    } else if (unreachable) {
        syncManager.recordServerTransportFailure()
    }
    return ServerEnrichResult(
        enriched = false,
        attempt =
            if (authFailed || unreachable) {
                ServerEnrichAttempt.UNREACHABLE_OR_BACKOFF
            } else {
                ServerEnrichAttempt.COMPLETED
            },
        failure = err,
    )
}
