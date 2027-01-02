package com.grayvines.roche.data.remote

import com.grayvines.roche.core.HTTPS_URL_PREFIX
import com.grayvines.roche.core.HTTP_URL_PREFIX
import com.grayvines.roche.core.encodeQueryValue
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.settings.tailscaleDiscoveryUrls
import java.io.File
import java.io.OutputStream
import java.net.URI
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Authenticated RPC client for the user's self-hosted Roche server over Tailnet/loopback.
 *
 * Strictly fail-closed: [vpnCheck] defaults to inactive so callers must explicitly wire live VPN
 * state before Tailnet CGNAT / MagicDNS endpoints are permitted. Public-internet traffic never
 * passes through this client; use [PublicWebFetcher] instead.
 */
class RocheServerApi
internal constructor(
    private val vpnCheck: VpnTransportCheck,
    private val optimisticGzip: Boolean,
    private val discoveryStaggerMs: Long = DEFAULT_DISCOVERY_STAGGER_MS,
    private val transport: HttpTransport,
) {
    private val gzipSupportedOrigins = ConcurrentHashMap<String, Boolean>()
    private val streamingTransport: StreamingServerTransport? =
        (transport as? ServerOkHttpTransport)?.streamingTransport
            ?: transport as? StreamingServerTransport
    private val transportEnforcesEndpointPolicy: Boolean =
        streamingTransport?.enforcesEndpointPolicy(vpnCheck) == true

    constructor(
        vpnCheck: VpnTransportCheck = VpnTransportCheck { false },
        transport: HttpTransport,
    ) : this(
        vpnCheck = vpnCheck,
        optimisticGzip =
            transport is ServerOkHttpTransport || transport is StreamingServerTransport,
        discoveryStaggerMs = DEFAULT_DISCOVERY_STAGGER_MS,
        transport = transport,
    )

    private fun ensureServerEndpointIfNeeded(serverUrl: String) {
        if (!transportEnforcesEndpointPolicy) {
            PublicUrlValidator.ensureSafeServerEndpoint(serverUrl, vpnCheck::isActive)
        }
    }

    private suspend fun executeServerRequest(
        serverUrl: String,
        request: HttpRequest,
    ): HttpResponse {
        ensureServerEndpointIfNeeded(serverUrl)
        return transport.execute(request)
    }

    private suspend fun serverJson(
        serverUrl: String,
        method: String,
        path: String,
        token: String,
        body: String? = null,
        readTimeoutMs: Long? = null,
    ): String {
        val base = serverUrl.trimEnd('/')
        val response =
            executeServerRequest(
                serverUrl = base,
                request =
                    HttpRequest(
                        method = method,
                        url = "$base$path",
                        headers = authHeaders(token),
                        body = body,
                        readTimeoutMs = readTimeoutMs,
                    ),
            )
        ensureSuccess(response)
        return response.body
    }

    private suspend fun probeServerHealth(candidateUrl: String): DiscoveredServerDto? =
        runSuspendCatching {
            val base = candidateUrl.trim().trimEnd('/')
            if (base.isBlank()) return null
            val response =
                executeServerRequest(
                    serverUrl = base,
                    request = HttpRequest(method = METHOD_GET, url = "$base/health"),
                )
            if (response.statusCode !in HTTP_OK_START..HTTP_OK_END) return null
            parseHealthDiscoveryJson(raw = response.body, probedBaseUrl = base)
        }
        .getOrNull()

    suspend fun discoverServer(
        tailnetDomains: List<String> = emptyList(),
        extraCandidates: List<String> = emptyList(),
    ): DiscoveredServerDto? {
        val candidates =
            (extraCandidates + tailscaleDiscoveryUrls(tailnetDomains = tailnetDomains))
                .map { it.trim().trimEnd('/') }
                .filter { it.isNotBlank() }
                .distinct()
        return when (candidates.size) {
            0 -> null
            1 -> probeServerHealth(candidates.first())
            else -> discoverFirstHealthyCandidate(candidates)
        }
    }

    private suspend fun discoverFirstHealthyCandidate(
        candidates: List<String>
    ): DiscoveredServerDto? = coroutineScope {
        val winner = CompletableDeferred<DiscoveredServerDto?>()
        val remaining = AtomicInteger(candidates.size)
        val probeJobs = candidates.mapIndexed { index, candidate ->
            launch {
                try {
                    if (index > 0 && discoveryStaggerMs > 0L) {
                        delay(index.toLong() * discoveryStaggerMs)
                    }
                    val discovered = probeServerHealth(candidate)
                    if (discovered != null) {
                        winner.complete(discovered)
                    }
                } finally {
                    if (remaining.decrementAndGet() == 0) {
                        winner.complete(null)
                    }
                }
            }
        }
        try {
            winner.await()
        } finally {
            probeJobs.forEach(Job::cancel)
        }
    }

    suspend fun pairDevice(serverUrl: String, code: String, deviceName: String): String {
        val body =
            serverJson(
                serverUrl = serverUrl,
                method = METHOD_POST,
                path = "/auth/pair",
                token = "",
                body = buildPairDevicePayload(code = code, deviceName = deviceName),
            )
        return extractTokenFromPairResponse(body)
    }

    internal suspend fun fetchItemDetail(
        serverUrl: String,
        token: String,
        itemId: String,
    ): RemoteItemDto = parseItemJson(serverJson(serverUrl, METHOD_GET, itemPath(itemId), token))

    internal suspend fun fetchItemMedia(
        serverUrl: String,
        token: String,
        itemId: String,
    ): List<RemoteMediaDto> =
        parseMediaJsonArray(
            serverJson(
                serverUrl = serverUrl,
                method = METHOD_GET,
                path = "${itemPath(itemId)}/media",
                token = token,
            )
        )

    internal suspend fun fetchMediaBytes(
        serverUrl: String,
        token: String,
        mediaId: String,
        maxBytes: Int = MAX_MEDIA_BYTES,
    ): ByteArray? = runSuspendCatching {
        val encodedId = encodePathSegment(mediaId)
        val response =
            executeServerRequest(
                serverUrl = serverUrl,
                request =
                    HttpRequest(
                        method = METHOD_GET,
                        url = "${serverUrl.trimEnd('/')}/api/v1/media/$encodedId",
                        headers = authHeaders(token),
                        expectBinary = true,
                    ),
            )
        if (response.statusCode !in HTTP_OK_START..HTTP_OK_END) return null
        val bytes = response.bodyBytes ?: response.body.toByteArray(Charsets.UTF_8)
        bytes.takeIf { it.size in 1..maxBytes }
    }
        .getOrNull()

    suspend fun uploadDocument(
        serverUrl: String,
        token: String,
        file: File,
        contentType: String,
        filename: String? = null,
        title: String? = null,
        wantToRead: Boolean = true,
    ): UploadedDocumentDto {
        val base = serverUrl.trimEnd('/')
        val request =
            buildDocumentUploadRequest(
                baseUrl = base,
                token = token,
                contentType = contentType,
                filename = filename,
                title = title,
                wantToRead = wantToRead,
            )
        val streaming = streamingTransport
        val response =
            if (streaming != null) {
                ensureServerEndpointIfNeeded(base)
                streaming.executeFileUpload(
                    request = request,
                    file = file,
                    contentType = contentType,
                )
            } else {
                executeServerRequest(serverUrl = base, request = request)
            }
        ensureSuccess(response)
        val serverTimeMs = parseHttpDateHeaderMs(response.headerValue(HEADER_DATE))
        return parseUploadedDocumentJson(response.body, response.statusCode)
            .copy(serverTimeMs = serverTimeMs)
    }

    internal suspend fun streamMediaToFile(
        serverUrl: String,
        token: String,
        mediaId: String,
        targetFile: File,
        maxBytes: Long = MAX_MEDIA_BYTES.toLong(),
        onProgress: StreamProgressListener? = null,
    ): Boolean = runSuspendCatching {
        ensureServerEndpointIfNeeded(serverUrl)
        val mediaUrl = "${serverUrl.trimEnd('/')}/api/v1/media/${encodePathSegment(mediaId)}"
        val validScheme =
            mediaUrl.startsWith(HTTPS_URL_PREFIX, ignoreCase = true) ||
                mediaUrl.startsWith(HTTP_URL_PREFIX, ignoreCase = true)
        if (!validScheme) {
            false
        } else {
            val request =
                HttpRequest(
                    method = METHOD_GET,
                    url = mediaUrl,
                    headers = authHeaders(token),
                    expectBinary = true,
                    requirePublicIp = false,
                )
            if (onProgress != null) {
                transport.streamToFileDetailed(
                    request = request,
                    targetFile = targetFile,
                    maxBytes = maxBytes,
                    onProgress = onProgress,
                ) is StreamToFileResult.Success
            } else {
                transport.streamToFile(
                    request = request,
                    targetFile = targetFile,
                    maxBytes = maxBytes,
                )
            }
        }
    }
        .getOrDefault(false)

    internal suspend fun syncPeer(
        serverUrl: String,
        token: String,
        request: PeerSyncRequestDto,
    ): PeerSyncResponseDto? {
        val streaming = streamingTransport
        return if (streaming != null) {
            syncPeerStreaming(streaming, serverUrl, token, request)
        } else {
            syncPeerBuffered(serverUrl, token, request)
        }
    }

    private suspend fun syncPeerStreaming(
        streamingTransport: StreamingServerTransport,
        serverUrl: String,
        token: String,
        request: PeerSyncRequestDto,
    ): PeerSyncResponseDto? {
        val syncUrl = "${serverUrl.trimEnd('/')}$SYNC_PEER_PATH"
        val preValidated =
            if (transportEnforcesEndpointPolicy) {
                streamingTransport.validateServerEndpoint(syncUrl)
            } else {
                PublicUrlValidator.ensureSafeServerEndpoint(serverUrl, vpnCheck::isActive)
                null
            }
        val normalized = normalizePeerSyncRequest(request)
        val originKey = normalizeOriginKey(serverUrl)
        val encodeBody: (OutputStream) -> Unit = { out ->
            encodePeerSyncRequestToStream(normalized, out)
        }
        val prepared =
            if (shouldAttemptGzip(originKey)) {
                encodeJsonWithGzipThreshold(GZIP_MIN_PAYLOAD_BYTES, encodeBody)
            } else {
                null
            }
        val useGzip = prepared?.isGzipped == true
        var outcome =
            streamingTransport.executeStreamingJson(
                request = buildSyncPeerHttpRequest(serverUrl, token, null, useGzip),
                preparedBody = prepared,
                streamUncompressedBody = encodeBody,
                preValidatedFirstHop = preValidated,
                decodeStream = ::parsePeerSyncResponseStream,
                decodeString = ::parsePeerSyncResponseJson,
            )
        var retriedWithoutGzip = false
        if (useGzip && outcome.statusCode == HTTP_UNSUPPORTED_MEDIA_TYPE_CODE) {
            recordGzipUnsupported(originKey)
            retriedWithoutGzip = true
            outcome =
                streamingTransport.executeStreamingJson(
                    request = buildSyncPeerHttpRequest(serverUrl, token, null, false),
                    preparedBody = null,
                    streamUncompressedBody = encodeBody,
                    decodeStream = ::parsePeerSyncResponseStream,
                    decodeString = ::parsePeerSyncResponseJson,
                )
        }
        return finalizePeerSyncOutcome(originKey, outcome, retriedWithoutGzip, useGzip)
    }

    private suspend fun syncPeerBuffered(
        serverUrl: String,
        token: String,
        request: PeerSyncRequestDto,
    ): PeerSyncResponseDto? {
        val payload = buildPeerSyncRequestPayload(request)
        val originKey = normalizeOriginKey(serverUrl)
        val useGzip = shouldAttemptGzip(originKey) && payload.length >= GZIP_MIN_PAYLOAD_BYTES
        var response =
            executeServerRequest(
                serverUrl = serverUrl,
                request = buildSyncPeerHttpRequest(serverUrl, token, payload, useGzip),
            )
        var retriedWithoutGzip = false
        if (useGzip && response.statusCode == HTTP_UNSUPPORTED_MEDIA_TYPE_CODE) {
            recordGzipUnsupported(originKey)
            retriedWithoutGzip = true
            response =
                executeServerRequest(
                    serverUrl = serverUrl,
                    request = buildSyncPeerHttpRequest(serverUrl, token, payload, false),
                )
        }
        if (isSyncEndpointUnsupported(response.statusCode)) return null
        ensureSuccess(response)
        val parsed = parsePeerSyncResponseJson(response.body)
        recordGzipCapability(originKey, parsed.acceptsGzipRequests, retriedWithoutGzip, useGzip)
        return parsed
    }

    private fun finalizePeerSyncOutcome(
        originKey: String,
        outcome: StreamingJsonOutcome<PeerSyncResponseDto>,
        retriedWithoutGzip: Boolean,
        usedGzip: Boolean,
    ): PeerSyncResponseDto? {
        if (isSyncEndpointUnsupported(outcome.statusCode)) return null
        ensureStreamingSuccess(outcome)
        val parsed =
            outcome.parsedBody
                ?: throw ApiProtocolException("Missing body in $SYNC_PEER_PATH response")
        recordGzipCapability(originKey, parsed.acceptsGzipRequests, retriedWithoutGzip, usedGzip)
        return parsed
    }

    internal suspend fun fetchMembershipSnapshot(
        serverUrl: String,
        token: String,
    ): SyncCollectionMembershipsSnapshotDto? {
        val request =
            HttpRequest(
                method = METHOD_GET,
                url = "${serverUrl.trimEnd('/')}$MEMBERSHIPS_PATH",
                headers = authHeaders(token),
                readTimeoutMs = SYNC_READ_TIMEOUT_MS,
                writeTimeoutMs = SYNC_WRITE_TIMEOUT_MS,
                callTimeoutMs = SYNC_CALL_TIMEOUT_MS,
            )
        val streaming = streamingTransport
        return if (streaming != null) {
            ensureServerEndpointIfNeeded(serverUrl)
            val outcome =
                streaming.executeStreamingJson(
                    request = request,
                    decodeStream = ::parseMemberSnapshotStream,
                    decodeString = ::parseMemberSnapshotJson,
                )
            finalizeStreamingSyncOutcome(outcome, MEMBERSHIPS_PATH)
        } else {
            val response = executeServerRequest(serverUrl = serverUrl, request = request)
            if (isSyncEndpointUnsupported(response.statusCode)) {
                null
            } else {
                ensureSuccess(response)
                parseMemberSnapshotJson(response.body)
            }
        }
    }

    internal suspend fun repairMembershipSnapshot(
        serverUrl: String,
        token: String,
        request: SyncMembershipRepairRequestDto,
    ): SyncMembershipRepairResponseDto? {
        val url = "${serverUrl.trimEnd('/')}$MEMBERSHIP_REPAIR_PATH"
        val streaming = streamingTransport
        return if (streaming != null) {
            ensureServerEndpointIfNeeded(serverUrl)
            val outcome =
                streaming.executeStreamingJson(
                    request =
                        HttpRequest(
                            method = METHOD_POST,
                            url = url,
                            headers = authHeaders(token),
                            readTimeoutMs = SYNC_READ_TIMEOUT_MS,
                            writeTimeoutMs = SYNC_WRITE_TIMEOUT_MS,
                            callTimeoutMs = SYNC_CALL_TIMEOUT_MS,
                        ),
                    streamUncompressedBody = { out ->
                        encodeMembershipRepairRequestToStream(request, out)
                    },
                    decodeStream = ::parseMembershipRepairResponseStream,
                    decodeString = ::parseMembershipRepairResponseJson,
                )
            finalizeStreamingSyncOutcome(outcome, MEMBERSHIP_REPAIR_PATH)
        } else {
            val response =
                executeServerRequest(
                    serverUrl = serverUrl,
                    request =
                        HttpRequest(
                            method = METHOD_POST,
                            url = url,
                            headers = authHeaders(token),
                            body = buildMembershipRepairRequestPayload(request),
                            readTimeoutMs = SYNC_READ_TIMEOUT_MS,
                            writeTimeoutMs = SYNC_WRITE_TIMEOUT_MS,
                            callTimeoutMs = SYNC_CALL_TIMEOUT_MS,
                        ),
                )
            if (isSyncEndpointUnsupported(response.statusCode)) {
                null
            } else {
                ensureSuccess(response)
                parseMembershipRepairResponseJson(response.body)
            }
        }
    }

    private fun <T> finalizeStreamingSyncOutcome(
        outcome: StreamingJsonOutcome<T>,
        path: String,
    ): T? {
        if (isSyncEndpointUnsupported(outcome.statusCode)) return null
        ensureStreamingSuccess(outcome)
        return outcome.parsedBody ?: throw ApiProtocolException("Missing body in $path response")
    }

    private fun ensureStreamingSuccess(outcome: StreamingJsonOutcome<*>) {
        if (outcome.statusCode !in HTTP_OK_START..HTTP_OK_END) {
            ensureSuccess(
                HttpResponse(
                    statusCode = outcome.statusCode,
                    body = outcome.errorBody,
                    headers = outcome.headers,
                )
            )
        }
    }

    private fun isSyncEndpointUnsupported(statusCode: Int): Boolean =
        statusCode == HTTP_NOT_FOUND_CODE || statusCode == HTTP_METHOD_NOT_ALLOWED_CODE

    internal suspend fun enrichCatalogEntry(
        serverUrl: String,
        token: String,
        entryId: String,
    ) {
        serverJson(
            serverUrl = serverUrl,
            method = METHOD_POST,
            path = "/api/v1/catalog/entries/${encodePathSegment(entryId)}/enrich",
            token = token,
            readTimeoutMs = ENRICH_READ_TIMEOUT_MS,
        )
    }

    internal suspend fun refreshCatalogEntryMetadata(
        serverUrl: String,
        token: String,
        entryId: String,
    ) {
        serverJson(
            serverUrl = serverUrl,
            method = METHOD_POST,
            path = "/api/v1/catalog/entries/${encodePathSegment(entryId)}/refresh-metadata",
            token = token,
            readTimeoutMs = ENRICH_READ_TIMEOUT_MS,
        )
    }

    internal suspend fun importOpml(
        serverUrl: String,
        token: String,
        opmlXml: String,
    ): Int =
        parseImportedCountJson(
            serverJson(
                serverUrl = serverUrl,
                method = METHOD_POST,
                path = "/api/v1/import/opml",
                token = token,
                body = buildImportOpmlPayload(opmlXml),
            )
        )

    internal suspend fun exportOpml(serverUrl: String, token: String): String =
        serverJson(serverUrl, METHOD_GET, "/api/v1/export/feeds", token)

    internal suspend fun scanSimulcasts(
        serverUrl: String,
        token: String,
        dryRun: Boolean = false,
        feedId: String? = null,
    ): SimulcastScanReportDto? {
        val base = serverUrl.trimEnd('/')
        val response =
            executeServerRequest(
                serverUrl = base,
                request = buildSimulcastScanHttpRequest(base, token, dryRun, feedId),
            )
        if (isSyncEndpointUnsupported(response.statusCode)) return null
        ensureSuccess(response)
        return parseSimulcastScanReportJson(response.body)
    }

    internal suspend fun scanRebroadcasts(
        serverUrl: String,
        token: String,
        dryRun: Boolean = false,
        feedId: String? = null,
        allFeeds: Boolean = false,
    ): RebroadcastScanSummaryDto? {
        val base = serverUrl.trimEnd('/')
        val response =
            executeServerRequest(
                serverUrl = base,
                request = buildRebroadcastScanHttpRequest(base, token, dryRun, feedId, allFeeds),
            )
        if (isSyncEndpointUnsupported(response.statusCode)) return null
        ensureSuccess(response)
        return parseRebroadcastScanSummaryJson(response.body)
    }

    private fun shouldAttemptGzip(originKey: String): Boolean =
        gzipSupportedOrigins[originKey] ?: optimisticGzip

    private fun recordGzipUnsupported(originKey: String) {
        gzipSupportedOrigins[originKey] = false
    }

    private fun recordGzipCapability(
        originKey: String,
        acceptsGzip: Boolean?,
        retriedWithoutGzip: Boolean,
        usedGzip: Boolean,
    ) {
        if (acceptsGzip == false) {
            gzipSupportedOrigins[originKey] = false
        } else if (!retriedWithoutGzip && (acceptsGzip == true || usedGzip)) {
            gzipSupportedOrigins.putIfAbsent(originKey, true)
        }
    }

    private fun itemPath(itemId: String): String = "$ITEMS_PATH/${encodePathSegment(itemId)}"

    private companion object {
        private const val ITEMS_PATH = "/api/v1/items"
        private const val MEMBERSHIPS_PATH = "/api/v1/sync/collection-memberships"
        private const val MEMBERSHIP_REPAIR_PATH = "/api/v1/sync/collection-memberships/repair"
        private const val HEADER_DATE = "Date"
        private const val METHOD_GET = "GET"
        private const val HTTP_NOT_FOUND_CODE = 404
        private const val HTTP_METHOD_NOT_ALLOWED_CODE = 405
        private const val HTTP_UNSUPPORTED_MEDIA_TYPE_CODE = 415
        private const val GZIP_MIN_PAYLOAD_BYTES = 4_096
    }
}

internal fun buildSyncPeerHttpRequest(
    serverUrl: String,
    token: String,
    payload: String?,
    compressBodyGzip: Boolean,
): HttpRequest =
    HttpRequest(
        method = METHOD_POST,
        url = "${serverUrl.trimEnd('/')}$SYNC_PEER_PATH",
        headers = authHeaders(token),
        body = payload,
        readTimeoutMs = SYNC_READ_TIMEOUT_MS,
        writeTimeoutMs = SYNC_WRITE_TIMEOUT_MS,
        callTimeoutMs = SYNC_CALL_TIMEOUT_MS,
        compressBodyGzip = compressBodyGzip,
    )

internal fun buildSimulcastScanHttpRequest(
    baseUrl: String,
    token: String,
    dryRun: Boolean,
    feedId: String?,
): HttpRequest =
    HttpRequest(
        method = METHOD_POST,
        url = "$baseUrl/api/v1/simulcast/scan",
        headers = authHeaders(token),
        body = buildSimulcastScanPayload(dryRun = dryRun, feedId = feedId),
        readTimeoutMs = SYNC_READ_TIMEOUT_MS,
        writeTimeoutMs = SYNC_WRITE_TIMEOUT_MS,
        callTimeoutMs = SYNC_CALL_TIMEOUT_MS,
    )

internal fun buildRebroadcastScanHttpRequest(
    baseUrl: String,
    token: String,
    dryRun: Boolean,
    feedId: String?,
    allFeeds: Boolean,
): HttpRequest =
    HttpRequest(
        method = METHOD_POST,
        url = "$baseUrl/api/v1/rebroadcast/scan",
        headers = authHeaders(token),
        body = buildRebroadcastScanPayload(dryRun = dryRun, feedId = feedId, allFeeds = allFeeds),
        readTimeoutMs = SYNC_READ_TIMEOUT_MS,
        writeTimeoutMs = SYNC_WRITE_TIMEOUT_MS,
        callTimeoutMs = SYNC_CALL_TIMEOUT_MS,
    )

internal fun buildDocumentUploadRequest(
    baseUrl: String,
    token: String,
    contentType: String,
    filename: String?,
    title: String?,
    wantToRead: Boolean,
): HttpRequest =
    HttpRequest(
        method = METHOD_POST,
        url = buildDocumentUploadUrl(baseUrl, filename, title, wantToRead),
        headers = authHeaders(token) + (HEADER_CONTENT_TYPE to contentType),
        readTimeoutMs = SYNC_READ_TIMEOUT_MS,
        writeTimeoutMs = SYNC_WRITE_TIMEOUT_MS,
        callTimeoutMs = SYNC_CALL_TIMEOUT_MS,
    )

private fun buildDocumentUploadUrl(
    baseUrl: String,
    filename: String?,
    title: String?,
    wantToRead: Boolean,
): String {
    val queryParams = buildList {
        filename
            ?.trim()
            ?.take(MAX_UPLOAD_FILENAME_CHARS)
            ?.takeIf { it.isNotEmpty() }
            ?.let { add("filename=${encodeQueryValue(it)}") }
        title
            ?.trim()
            ?.take(MAX_UPLOAD_TITLE_CHARS)
            ?.takeIf { it.isNotEmpty() }
            ?.let { add("title=${encodeQueryValue(it)}") }
        add("want_to_read=$wantToRead")
    }
    return "$baseUrl$DOCUMENTS_UPLOAD_PATH?${queryParams.joinToString("&")}"
}

internal fun parseHttpDateHeaderMs(rawDate: String?): Long? {
    val clean = rawDate?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return runCatching {
        ZonedDateTime.parse(clean, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    }
        .getOrNull()
}

internal fun normalizeOriginKey(serverUrl: String): String {
    val parsedOrigin = runCatching {
        val url = URI.create(serverUrl.trim().replace(" ", "%20")).toURL()
        val scheme = url.protocol.lowercase(Locale.ROOT)
        val host = url.host.lowercase(Locale.ROOT)
        val port = url.port.takeIf { it != UNSPECIFIED_ORIGIN_PORT } ?: url.defaultPort
        if (host.isNotBlank() && port != UNSPECIFIED_ORIGIN_PORT) {
            "$scheme://$host:$port"
        } else {
            null
        }
    }
        .getOrNull()
    return parsedOrigin ?: serverUrl.trim().trimEnd('/').lowercase(Locale.ROOT)
}

private const val SYNC_PEER_PATH = "/api/v1/sync/peer"
private const val DOCUMENTS_UPLOAD_PATH = "/api/v1/documents/upload"
private const val METHOD_POST = "POST"
private const val MAX_UPLOAD_FILENAME_CHARS = 255
private const val MAX_UPLOAD_TITLE_CHARS = 512
private const val UNSPECIFIED_ORIGIN_PORT = -1
internal const val DEFAULT_DISCOVERY_STAGGER_MS = 150L
