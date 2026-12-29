package com.grayvines.roche.data

import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.decodeCreatorsJson
import com.grayvines.roche.core.isLocalPdfUrl
import com.grayvines.roche.core.parseMetadataJsonObject
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.feeds.MAX_OPML_INPUT_CHARS
import com.grayvines.roche.data.feeds.buildLocalOpmlXml
import com.grayvines.roche.data.feeds.enrichDocumentEntryOnDevice
import com.grayvines.roche.data.feeds.importOpmlOutlinesInDao
import com.grayvines.roche.data.feeds.parseOpmlDocument
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.buildSqlContainsPattern
import com.grayvines.roche.data.local.followMergedIdInDao
import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.ProblemDetailsException
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.hasValidArtworkUrl
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonElement

private const val HTTP_NOT_FOUND = 404
private const val HTTP_METHOD_NOT_ALLOWED = 405
private const val MAX_BATCH_ENRICH_CONCURRENCY = 4
private const val METADATA_KEY_MEDIA_ART_ATTEMPTED_AT = "media_art_attempted_at"
private val CONTENT_SNAPSHOT_KINDS =
    setOf(
        EntryKind.ARTICLE,
        EntryKind.PAPER,
        EntryKind.BOOK,
        EntryKind.VIDEO,
        EntryKind.PODCAST_EPISODE,
    )

private data class EntryMetadataDiffSnapshot(
    val resolvedId: String,
    val title: String,
    val creatorsJson: String,
    val url: String?,
    val publishedAt: String?,
    val releaseYear: Int?,
    val summary: String?,
    val thumbnailUrl: String?,
    val metadataMap: Map<String, JsonElement>?,
    val rawMetadataJson: String,
    val identifiers: Set<Pair<String, String>>,
    val contentDigest: String?,
    val artistChildAlbumThumbs: Map<String, String?>,
)

internal data class CatalogEnrichOutcome(
    val enriched: Boolean,
    val shouldRetryAutoEnrich: Boolean = false,
)

private enum class ServerEnrichAttempt {
    COMPLETED,
    SKIPPED_LOCAL_ONLY,
    UNCONFIGURED_STANDALONE,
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
    val beforeSnapshot = captureEntryMetadataSnapshot(dao, cleanId)
    val isLocalOnlyPdf = beforeSnapshot?.url?.let(::isLocalPdfUrl) == true
    val serverResult =
        runServerCatalogEnrichmentStep(
            currentSettings = currentSettings,
            isLocalOnlyPdf = isLocalOnlyPdf,
            syncManager = syncManager,
            serverApi = serverApi,
            cleanId = cleanId,
            forceRefresh = forceRefresh,
        )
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
        mutationNotifier.notifyLocalMutation()
    }
    val enriched =
        deviceEnriched || hasServerMetadataChanges(dao, cleanId, beforeSnapshot, serverResult)
    if (forceRefresh && !enriched && serverResult.failure != null) {
        throw serverResult.failure
    }
    val shouldRetryAuto =
        !forceRefresh &&
            !enriched &&
            serverResult.attempt == ServerEnrichAttempt.UNREACHABLE_OR_BACKOFF
    return CatalogEnrichOutcome(enriched = enriched, shouldRetryAutoEnrich = shouldRetryAuto)
}

private suspend fun hasServerMetadataChanges(
    dao: RocheDao,
    cleanId: String,
    beforeSnapshot: EntryMetadataDiffSnapshot?,
    serverResult: ServerEnrichResult,
): Boolean {
    if (!serverResult.enriched) return false
    val afterSnapshot = captureEntryMetadataSnapshot(dao, cleanId)
    return afterSnapshot != null && afterSnapshot != beforeSnapshot
}

private suspend fun captureEntryMetadataSnapshot(
    dao: RocheDao,
    entryId: String,
): EntryMetadataDiffSnapshot? {
    val resolvedId = followMergedIdInDao(dao, entryId) ?: entryId
    val entity = dao.getEntryById(resolvedId) ?: return null
    val kind = EntryKind.fromWireValue(entity.kind)
    val identifiers =
        dao.getIdentifiersForEntry(entity.id).mapTo(HashSet()) { it.scheme to it.value }
    val normalizedMetaMap = normalizeMetadataForDiff(entity.metadataJson)
    return EntryMetadataDiffSnapshot(
        resolvedId = entity.id,
        title = entity.title,
        creatorsJson = entity.creatorsJson,
        url = entity.url,
        publishedAt = entity.publishedAt,
        releaseYear = entity.releaseYear,
        summary = entity.summary,
        thumbnailUrl = entity.thumbnailUrl,
        metadataMap = normalizedMetaMap,
        rawMetadataJson = if (normalizedMetaMap == null) entity.metadataJson else "",
        identifiers = identifiers,
        contentDigest = captureContentDigest(dao, entity.id, kind),
        artistChildAlbumThumbs = captureArtistChildAlbumThumbs(dao, entity, kind),
    )
}

private fun normalizeMetadataForDiff(metadataJson: String): Map<String, JsonElement>? {
    val trimmed = metadataJson.trim()
    return if (trimmed.isEmpty() || trimmed == "{}") {
        emptyMap()
    } else {
        parseMetadataJsonObject(trimmed)?.filterKeys { it != METADATA_KEY_MEDIA_ART_ATTEMPTED_AT }
    }
}

private suspend fun captureContentDigest(
    dao: RocheDao,
    entryId: String,
    kind: EntryKind,
): String? {
    if (kind !in CONTENT_SNAPSHOT_KINDS) return null
    val content = dao.getEntryContentById(entryId) ?: return null
    val digest = MessageDigest.getInstance("SHA-256")
    val htmlBytes = content.contentHtml?.toByteArray() ?: ByteArray(0)
    val textBytes = content.contentText?.toByteArray() ?: ByteArray(0)
    digest.update(htmlBytes)
    digest.update(0)
    digest.update(textBytes)
    val digestB64 = Base64.getEncoder().encodeToString(digest.digest())
    return "${htmlBytes.size}:${textBytes.size}:$digestB64"
}

private suspend fun captureArtistChildAlbumThumbs(
    dao: RocheDao,
    entity: EntryEntity,
    kind: EntryKind,
): Map<String, String?> {
    if (kind != EntryKind.ARTIST) return emptyMap()
    val thumbs = LinkedHashMap<String, String?>()
    for (album in dao.getArtistChildAlbums(entity.id)) {
        thumbs[album.id] = album.thumbnailUrl
    }
    val cleanTitle = entity.title.trim()
    if (cleanTitle.isNotEmpty()) {
        val pattern = buildSqlContainsPattern(cleanTitle)
        for (album in dao.getActiveAlbumsByCreatorLike(pattern)) {
            val exactCreator =
                decodeCreatorsJson(album.creatorsJson).any {
                    it.trim().equals(cleanTitle, ignoreCase = true)
                }
            if (exactCreator) {
                thumbs.putIfAbsent(album.id, album.thumbnailUrl)
            }
        }
    }
    return thumbs
}

/**
 * Enriches a small batch of catalog entries (such as a ranking cluster) concurrently against the
 * server, running a single follow-up sync when any server enrichment succeeds, plus on-device
 * document enrichment for applicable entries.
 */
internal suspend fun enrichCatalogEntriesBatchCore(
    dao: RocheDao,
    settings: SettingsRepository,
    syncManager: SyncManager,
    serverApi: RocheServerApi,
    publicWebFetcher: PublicWebFetcher,
    mutationNotifier: LocalMutationNotifier,
    writeLock: DbWriteLock,
    cacheDir: File?,
    entryIds: List<String>,
): Map<String, CatalogEnrichOutcome> {
    val cleanIds = entryIds.map(String::trim).filter(String::isNotEmpty).distinct()
    if (cleanIds.isEmpty()) return emptyMap()

    val currentSettings = settings.settings.first()
    val localById = dao.getEntriesByIds(cleanIds).associateBy { it.id }
    val serverConfigured =
        currentSettings.serverUrl.isNotBlank() && currentSettings.bearerToken.isNotBlank()
    val endpoint =
        if (serverConfigured && syncManager.canAttemptServerAutoRequest(currentSettings)) {
            syncManager.resolveAuthorizedServer(currentSettings)
        } else {
            null
        }
    val serverResults =
        runBatchServerEnrichmentSteps(
            cleanIds = cleanIds,
            localById = localById,
            serverConfigured = serverConfigured,
            endpoint = endpoint,
            syncManager = syncManager,
            serverApi = serverApi,
        )

    val nodeId = syncManager.currentLocalPeerId()
    val deviceEnrichedIds =
        runBatchOnDeviceDocumentEnrichment(
            cleanIds = cleanIds,
            serverResults = serverResults,
            dao = dao,
            publicWebFetcher = publicWebFetcher,
            cacheDir = cacheDir,
            nodeId = nodeId,
            writeLock = writeLock,
        )
    if (deviceEnrichedIds.isNotEmpty()) {
        mutationNotifier.notifyLocalMutation()
    }

    return cleanIds.associateWith { id ->
        val srv = serverResults[id]
        val enriched = srv?.enriched == true || id in deviceEnrichedIds
        val shouldRetry = !enriched && srv?.attempt == ServerEnrichAttempt.UNREACHABLE_OR_BACKOFF
        CatalogEnrichOutcome(enriched = enriched, shouldRetryAutoEnrich = shouldRetry)
    }
}

private suspend fun runBatchOnDeviceDocumentEnrichment(
    cleanIds: List<String>,
    serverResults: Map<String, ServerEnrichResult>,
    dao: RocheDao,
    publicWebFetcher: PublicWebFetcher,
    cacheDir: File?,
    nodeId: String,
    writeLock: DbWriteLock,
): Set<String> {
    val deviceEnrichedIds = HashSet<String>()
    val postSyncById = dao.getEntriesByIds(cleanIds).associateBy { it.id }
    for (id in cleanIds) {
        val srv = serverResults[id]
        val entity = postSyncById[id]
        val hasUsableThumb = entity != null && hasValidArtworkUrl(entity.thumbnailUrl)
        val alreadyPopulatedAfterServer =
            srv?.enriched == true &&
                entity != null &&
                if (entity.kind == EntryKind.ARTICLE.wireValue) {
                    !entity.summary.isNullOrBlank() || hasUsableThumb
                } else {
                    !entity.summary.isNullOrBlank() &&
                        !entity.creatorsJson.isBlank() &&
                        entity.creatorsJson != "[]"
                }
        if (alreadyPopulatedAfterServer) continue
        val deviceOk =
            enrichDocumentEntryOnDevice(
                dao = dao,
                publicWebFetcher = publicWebFetcher,
                entryId = id,
                cacheDir = cacheDir,
                forceRefresh = false,
                nodeId = nodeId,
                writeLock = writeLock,
            )
        if (deviceOk) {
            deviceEnrichedIds.add(id)
        }
    }
    return deviceEnrichedIds
}

private suspend fun runBatchServerEnrichmentSteps(
    cleanIds: List<String>,
    localById: Map<String, com.grayvines.roche.data.local.EntryEntity>,
    serverConfigured: Boolean,
    endpoint: AuthorizedServerEndpoint?,
    syncManager: SyncManager,
    serverApi: RocheServerApi,
): Map<String, ServerEnrichResult> {
    val results = HashMap<String, ServerEnrichResult>(cleanIds.size)
    val serverEligible = ArrayList<String>(cleanIds.size)
    for (id in cleanIds) {
        if (localById[id]?.url?.let(::isLocalPdfUrl) == true) {
            results[id] =
                ServerEnrichResult(
                    enriched = false,
                    attempt = ServerEnrichAttempt.SKIPPED_LOCAL_ONLY,
                )
        } else if (!serverConfigured) {
            results[id] =
                ServerEnrichResult(
                    enriched = false,
                    attempt = ServerEnrichAttempt.UNCONFIGURED_STANDALONE,
                )
        } else if (endpoint == null) {
            results[id] =
                ServerEnrichResult(
                    enriched = false,
                    attempt = ServerEnrichAttempt.UNREACHABLE_OR_BACKOFF,
                )
        } else {
            serverEligible.add(id)
        }
    }
    if (endpoint == null || serverEligible.isEmpty()) return results

    val firstPass = invokeServerEnrichmentBatchChunked(serverApi, endpoint, serverEligible)
    val succeededIds = ArrayList<String>(firstPass.size)
    val notFoundIds = ArrayList<String>()
    for ((id, res) in firstPass) {
        val err = res.exceptionOrNull()
        when {
            err == null -> succeededIds.add(id)
            isHttpNotFound(err) -> notFoundIds.add(id)
            else -> results[id] = handleServerEnrichmentFailure(syncManager, err)
        }
    }
    if (notFoundIds.isNotEmpty()) {
        retryBatchNotFoundEnrichments(
            notFoundIds = notFoundIds,
            syncManager = syncManager,
            serverApi = serverApi,
            endpoint = endpoint,
            succeededIds = succeededIds,
            results = results,
        )
    }
    if (succeededIds.isNotEmpty()) {
        applyBatchServerSyncOutcomes(syncManager, succeededIds, results)
    }
    return results
}

private suspend fun invokeServerEnrichmentBatchChunked(
    serverApi: RocheServerApi,
    endpoint: AuthorizedServerEndpoint,
    ids: List<String>,
): List<Pair<String, Result<Unit>>> {
    val out = ArrayList<Pair<String, Result<Unit>>>(ids.size)
    for (chunk in ids.chunked(MAX_BATCH_ENRICH_CONCURRENCY)) {
        val chunkOutcomes = coroutineScope {
            chunk
                .map { id ->
                    async {
                        id to
                            invokeServerEnrichment(
                                serverApi = serverApi,
                                endpoint = endpoint,
                                cleanId = id,
                                forceRefresh = false,
                            )
                    }
                }
                .awaitAll()
        }
        out.addAll(chunkOutcomes)
    }
    return out
}

private suspend fun retryBatchNotFoundEnrichments(
    notFoundIds: List<String>,
    syncManager: SyncManager,
    serverApi: RocheServerApi,
    endpoint: AuthorizedServerEndpoint,
    succeededIds: MutableList<String>,
    results: MutableMap<String, ServerEnrichResult>,
) {
    val pushed = syncManager.syncPeerStateOnly()
    if (!pushed.isSuccess) {
        val err = pushed.exceptionOrNull() ?: IOException("Sync failed before enrichment retry")
        val failedResult = handleServerEnrichmentFailure(syncManager, err)
        for (id in notFoundIds) {
            results[id] = failedResult
        }
        return
    }
    val retried = invokeServerEnrichmentBatchChunked(serverApi, endpoint, notFoundIds)
    for ((id, res) in retried) {
        val err = res.exceptionOrNull()
        if (err == null) {
            succeededIds.add(id)
        } else {
            results[id] = handleServerEnrichmentFailure(syncManager, err)
        }
    }
}

private suspend fun applyBatchServerSyncOutcomes(
    syncManager: SyncManager,
    succeededIds: List<String>,
    results: MutableMap<String, ServerEnrichResult>,
) {
    val syncResult = syncManager.syncPeerStateOnly()
    val syncOk = syncResult.isSuccess
    val attempt =
        if (syncOk) {
            ServerEnrichAttempt.COMPLETED
        } else {
            ServerEnrichAttempt.UNREACHABLE_OR_BACKOFF
        }
    val failure = syncResult.exceptionOrNull()
    for (id in succeededIds) {
        results[id] = ServerEnrichResult(enriched = syncOk, attempt = attempt, failure = failure)
    }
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
    val serverConfigured =
        currentSettings.serverUrl.isNotBlank() && currentSettings.bearerToken.isNotBlank()
    val canCallServer = forceRefresh || syncManager.canAttemptServerAutoRequest(currentSettings)
    val endpoint =
        if (serverConfigured && canCallServer) {
            syncManager.resolveAuthorizedServer(currentSettings)
        } else {
            null
        }
    return when {
        !serverConfigured ->
            ServerEnrichResult(
                enriched = false,
                attempt = ServerEnrichAttempt.UNCONFIGURED_STANDALONE,
            )
        endpoint != null ->
            tryServerCatalogEnrichment(
                syncManager = syncManager,
                serverApi = serverApi,
                endpoint = endpoint,
                cleanId = cleanId,
                forceRefresh = forceRefresh,
            )
        else ->
            ServerEnrichResult(
                enriched = false,
                attempt = ServerEnrichAttempt.UNREACHABLE_OR_BACKOFF,
                failure =
                    if (forceRefresh) {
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
                val syncResult = syncManager.syncPeerStateOnly()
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
        val pushed = syncManager.syncPeerStateOnly()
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
    val isReadTimeout = err is SocketTimeoutException
    val unreachable = isServerUnreachableFailure(err)
    if (authFailed) {
        syncManager.recordServerAuthFailure(err)
    } else if (unreachable && !isReadTimeout) {
        syncManager.recordServerTransportFailure()
    }
    return ServerEnrichResult(
        enriched = false,
        attempt =
            if (authFailed || unreachable || isReadTimeout) {
                ServerEnrichAttempt.UNREACHABLE_OR_BACKOFF
            } else {
                ServerEnrichAttempt.COMPLETED
            },
        failure = err,
    )
}
