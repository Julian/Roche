package com.grayvines.roche.data.remote

import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.settings.tailscaleDiscoveryUrls
import java.io.File
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Authenticated RPC client for the user's self-hosted Roche server over Tailnet/loopback.
 *
 * Strictly fail-closed: [vpnCheck] defaults to inactive so callers must explicitly wire live VPN
 * state before Tailnet CGNAT / MagicDNS endpoints are permitted. Public-internet traffic never
 * passes through this client; use [PublicWebFetcher] instead.
 */
class RocheServerApi(
    private val vpnCheck: VpnTransportCheck = VpnTransportCheck { false },
    private val transport: HttpTransport,
) {
    private val gzipSupportedOrigins = ConcurrentHashMap<String, Boolean>()

    private suspend fun executeServerRequest(
        serverUrl: String,
        request: HttpRequest,
    ): HttpResponse {
        PublicUrlValidator.ensureSafeServerEndpoint(serverUrl, vpnCheck::isActive)
        return transport.execute(request)
    }

    private suspend fun serverJson(
        serverUrl: String,
        method: String,
        path: String,
        token: String,
        body: String? = null,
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
                    ),
            )
        ensureSuccess(response)
        return response.body
    }

    internal suspend fun probeServerHealth(candidateUrl: String): DiscoveredServerDto? =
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
        for (candidate in candidates) {
            val discovered = probeServerHealth(candidate)
            if (discovered != null) return discovered
        }
        return null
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
        bytes.takeIf { it.size in 1..MAX_MEDIA_BYTES }
    }
        .getOrNull()

    internal suspend fun streamMediaToFile(
        serverUrl: String,
        token: String,
        mediaId: String,
        targetFile: File,
        maxBytes: Long = MAX_MEDIA_BYTES.toLong(),
    ): Boolean = runSuspendCatching {
        PublicUrlValidator.ensureSafeServerEndpoint(serverUrl, vpnCheck::isActive)
        val mediaUrl = "${serverUrl.trimEnd('/')}/api/v1/media/${encodePathSegment(mediaId)}"
        val validScheme =
            mediaUrl.startsWith(HTTP_SCHEME_HTTPS, ignoreCase = true) ||
                mediaUrl.startsWith(HTTP_SCHEME_HTTP, ignoreCase = true)
        if (!validScheme) {
            false
        } else {
            transport.streamToFile(
                request =
                    HttpRequest(
                        method = METHOD_GET,
                        url = mediaUrl,
                        headers = authHeaders(token),
                        expectBinary = true,
                        requirePublicIp = false,
                    ),
                targetFile = targetFile,
                maxBytes = maxBytes,
            )
        }
    }
        .getOrDefault(false)

    internal suspend fun syncPeer(
        serverUrl: String,
        token: String,
        request: PeerSyncRequestDto,
    ): PeerSyncResponseDto? {
        val payload = buildPeerSyncRequestPayload(request)
        val originKey = normalizeOriginKey(serverUrl)
        val useGzip =
            gzipSupportedOrigins[originKey] == true && payload.length >= GZIP_MIN_PAYLOAD_BYTES
        var response =
            executeServerRequest(
                serverUrl = serverUrl,
                request = buildSyncPeerHttpRequest(serverUrl, token, payload, useGzip),
            )
        var retriedWithoutGzip = false
        if (useGzip && response.statusCode == HTTP_UNSUPPORTED_MEDIA_TYPE_CODE) {
            gzipSupportedOrigins[originKey] = false
            retriedWithoutGzip = true
            response =
                executeServerRequest(
                    serverUrl = serverUrl,
                    request = buildSyncPeerHttpRequest(serverUrl, token, payload, false),
                )
        }
        if (
            response.statusCode == HTTP_NOT_FOUND_CODE ||
                response.statusCode == HTTP_METHOD_NOT_ALLOWED_CODE
        ) {
            return null
        }
        ensureSuccess(response)
        val parsed = parsePeerSyncResponseJson(response.body)
        recordGzipCapability(originKey, parsed.acceptsGzipRequests, retriedWithoutGzip)
        return parsed
    }

    internal suspend fun fetchMembershipSnapshot(
        serverUrl: String,
        token: String,
    ): SyncCollectionMembershipsSnapshotDto? {
        val response =
            executeServerRequest(
                serverUrl = serverUrl,
                request =
                    HttpRequest(
                        method = METHOD_GET,
                        url = "${serverUrl.trimEnd('/')}/api/v1/sync/collection-memberships",
                        headers = authHeaders(token),
                        readTimeoutMs = SYNC_READ_TIMEOUT_MS,
                        writeTimeoutMs = SYNC_WRITE_TIMEOUT_MS,
                        callTimeoutMs = SYNC_CALL_TIMEOUT_MS,
                    ),
            )
        if (
            response.statusCode == HTTP_NOT_FOUND_CODE ||
                response.statusCode == HTTP_METHOD_NOT_ALLOWED_CODE
        ) {
            return null
        }
        ensureSuccess(response)
        return parseMemberSnapshotJson(response.body)
    }

    internal suspend fun repairMembershipSnapshot(
        serverUrl: String,
        token: String,
        request: SyncMembershipRepairRequestDto,
    ): SyncMembershipRepairResponseDto? {
        val response =
            executeServerRequest(
                serverUrl = serverUrl,
                request =
                    HttpRequest(
                        method = METHOD_POST,
                        url = "${serverUrl.trimEnd('/')}/api/v1/sync/collection-memberships/repair",
                        headers = authHeaders(token),
                        body = buildMembershipRepairRequestPayload(request),
                        readTimeoutMs = SYNC_READ_TIMEOUT_MS,
                        writeTimeoutMs = SYNC_WRITE_TIMEOUT_MS,
                        callTimeoutMs = SYNC_CALL_TIMEOUT_MS,
                    ),
            )
        if (
            response.statusCode == HTTP_NOT_FOUND_CODE ||
                response.statusCode == HTTP_METHOD_NOT_ALLOWED_CODE
        ) {
            return null
        }
        ensureSuccess(response)
        return parseMembershipRepairResponseJson(response.body)
    }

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

    private fun buildSyncPeerHttpRequest(
        serverUrl: String,
        token: String,
        payload: String,
        compressBodyGzip: Boolean,
    ): HttpRequest =
        HttpRequest(
            method = METHOD_POST,
            url = "${serverUrl.trimEnd('/')}/api/v1/sync/peer",
            headers = authHeaders(token),
            body = payload,
            readTimeoutMs = SYNC_READ_TIMEOUT_MS,
            writeTimeoutMs = SYNC_WRITE_TIMEOUT_MS,
            callTimeoutMs = SYNC_CALL_TIMEOUT_MS,
            compressBodyGzip = compressBodyGzip,
        )

    private fun recordGzipCapability(
        originKey: String,
        acceptsGzip: Boolean?,
        retriedWithoutGzip: Boolean,
    ) {
        if (acceptsGzip == false) {
            gzipSupportedOrigins[originKey] = false
        } else if (acceptsGzip == true && !retriedWithoutGzip) {
            gzipSupportedOrigins.putIfAbsent(originKey, true)
        }
    }

    private fun normalizeOriginKey(serverUrl: String): String {
        val parsedOrigin = runCatching {
            val url = URI.create(serverUrl.trim().replace(" ", "%20")).toURL()
            val scheme = url.protocol.lowercase(Locale.ROOT)
            val host = url.host.lowercase(Locale.ROOT)
            val port = url.port.takeIf { it != UNSPECIFIED_PORT } ?: url.defaultPort
            if (host.isNotBlank() && port != UNSPECIFIED_PORT) {
                "$scheme://$host:$port"
            } else {
                null
            }
        }
            .getOrNull()
        return parsedOrigin ?: serverUrl.trim().trimEnd('/').lowercase(Locale.ROOT)
    }

    private fun itemPath(itemId: String): String = "$ITEMS_PATH/${encodePathSegment(itemId)}"

    private companion object {
        private const val ITEMS_PATH = "/api/v1/items"
        private const val METHOD_GET = "GET"
        private const val METHOD_POST = "POST"
        private const val HTTP_NOT_FOUND_CODE = 404
        private const val HTTP_METHOD_NOT_ALLOWED_CODE = 405
        private const val HTTP_UNSUPPORTED_MEDIA_TYPE_CODE = 415
        private const val UNSPECIFIED_PORT = -1
        private const val GZIP_MIN_PAYLOAD_BYTES = 4_096
    }
}
