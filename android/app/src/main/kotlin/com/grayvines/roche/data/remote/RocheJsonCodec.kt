package com.grayvines.roche.data.remote

import com.grayvines.roche.core.coreJson
import com.grayvines.roche.core.formatDurationSecondsLabel
import com.grayvines.roche.data.settings.validateCanonicalDiscoveryUrl
import java.io.InputStream
import java.io.OutputStream
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream

internal val rocheJson: Json = coreJson

internal const val DEFAULT_ERROR_TITLE = "HTTP Error"
internal const val DEFAULT_CONTENT_TYPE = "article"
internal const val DEFAULT_ITEM_STATUS = "unread"
internal const val ARCHIVED_ITEM_STATUS = "archived"
internal const val DEFAULT_MEDIA_TYPE = "thumbnail"
internal const val EPOCH_ISO_TIMESTAMP = "1970-01-01T00:00:00Z"
private const val PEER_SYNC_PATH = "/api/v1/sync/peer"
private const val MEMBERSHIPS_SNAPSHOT_PATH = "/api/v1/sync/collection-memberships"
private const val MEMBERSHIP_REPAIR_PATH = "/api/v1/sync/collection-memberships/repair"

@Serializable
internal data class PairDeviceWireRequest(
    @SerialName("pairing_code") val pairingCode: String,
    @SerialName("device_name") val deviceName: String,
)

@Serializable internal data class PairDeviceWireResponse(val token: String? = null)

@Serializable internal data class ImportOpmlWireRequest(val opml: String)

@Serializable
internal data class ImportOpmlWireResponse(
    @SerialName("imported_count") val importedCount: Int? = null,
    val imported: Int = 0,
)

@Serializable
internal data class SimulcastScanWireRequest(
    @SerialName("dry_run") val dryRun: Boolean = false,
    @SerialName("feed_id") val feedId: String? = null,
)

@Serializable
internal data class SimulcastScanReportDto(
    @SerialName("dry_run") val dryRun: Boolean = false,
    @SerialName("feeds_scanned") val feedsScanned: Int = 0,
    @SerialName("feed_links_created") val feedLinksCreated: Int = 0,
    @SerialName("entry_links_created") val entryLinksCreated: Int = 0,
    @SerialName("suggested_feed_links") val suggestedFeedLinks: List<JsonElement> = emptyList(),
)

@Serializable
internal data class RebroadcastScanWireRequest(
    @SerialName("dry_run") val dryRun: Boolean = false,
    @SerialName("feed_id") val feedId: String? = null,
    @SerialName("all_feeds") val allFeeds: Boolean = false,
)

@Serializable
internal data class RebroadcastScanSummaryDto(
    @SerialName("dry_run") val dryRun: Boolean = false,
    @SerialName("feeds_scanned") val feedsScanned: Int = 0,
    @SerialName("entries_scanned") val entriesScanned: Int = 0,
    @SerialName("matches_found") val matchesFound: Int = 0,
    @SerialName("chains_found") val chainsFound: Int = 0,
    @SerialName("standalone_found") val standaloneFound: Int = 0,
    @SerialName("links_created") val linksCreated: Int = 0,
    @SerialName("links_updated") val linksUpdated: Int = 0,
    @SerialName("cues_created") val cuesCreated: Int = 0,
    @SerialName("queue_swapped") val queueSwapped: Int = 0,
    @SerialName("queue_pruned") val queuePruned: Int = 0,
)

@Serializable
internal data class WireItemDto(
    val id: String = "",
    @SerialName("feed_id") val feedId: String? = null,
    @SerialName("feed_title") val feedTitle: String? = null,
    val title: String = "",
    val url: String = "",
    val author: String? = null,
    val summary: String? = null,
    @SerialName("content_text") val contentText: String? = null,
    @SerialName("content_html") val contentHtml: String? = null,
    @SerialName("content_type") val contentType: String? = null,
    val status: String? = null,
    @SerialName("is_favorite") val isFavorite: Boolean = false,
    @SerialName("is_read") val isRead: Boolean = false,
    @SerialName("published_at") val publishedAt: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
    @SerialName("read_progress") val readProgress: Double = 0.0,
    @SerialName("thumbnail_media_id") val thumbnailMediaId: String? = null,
    val duration: JsonPrimitive? = null,
    @SerialName("tag_names") val tagNames: List<String?> = emptyList(),
    val tags: List<JsonElement> = emptyList(),
    @SerialName("read_at") val readAt: String? = null,
    @SerialName("thumbnail_url") val thumbnailUrl: String? = null,
    @SerialName("feed_url") val feedUrl: String? = null,
    @SerialName("interaction_updated_at") val interactionUpdatedAt: String? = null,
    @SerialName("audio_url") val audioUrl: String? = null,
    @SerialName("video_url") val videoUrl: String? = null,
) {
    fun toRemoteItemDto(): RemoteItemDto {
        val cleanPublishedAt = publishedAt.nullIfBlank()
        val cleanCreatedAt = createdAt.nullIfBlank() ?: cleanPublishedAt.orEmpty()
        val cleanStatus = status.nullIfBlank() ?: DEFAULT_ITEM_STATUS
        return RemoteItemDto(
            id = id.nullIfBlank().orEmpty(),
            feedId = feedId.nullIfBlank(),
            feedTitle = feedTitle.nullIfBlank(),
            title = title.nullIfBlank().orEmpty(),
            url = url.nullIfBlank().orEmpty(),
            author = author.nullIfBlank(),
            summary = summary.nullIfBlank(),
            contentText = contentText.nullIfBlank(),
            contentHtml = contentHtml.nullIfBlank(),
            contentType = contentType.nullIfBlank() ?: DEFAULT_CONTENT_TYPE,
            status = cleanStatus,
            isFavorite = isFavorite,
            publishedAt = cleanPublishedAt,
            createdAt = cleanCreatedAt,
            readProgress = readProgress,
            thumbnailMediaId = thumbnailMediaId.nullIfBlank(),
            duration = formatWireDuration(duration),
            tagNames = resolveWireItemTags(),
            readAt = resolveWireItemReadAt(cleanStatus, cleanPublishedAt),
            thumbnailUrl = thumbnailUrl.nullIfBlank(),
            feedUrl = feedUrl.nullIfBlank(),
            interactionUpdatedAt = interactionUpdatedAt.nullIfBlank(),
            audioUrl = audioUrl.nullIfBlank(),
            videoUrl = videoUrl.nullIfBlank(),
        )
    }
}

internal fun WireItemDto.resolveWireItemReadAt(
    cleanStatus: String,
    cleanPublishedAt: String?,
): String? =
    readAt.nullIfBlank()
        ?: if (isRead || cleanStatus == ARCHIVED_ITEM_STATUS) {
            updatedAt.nullIfBlank()
                ?: createdAt.nullIfBlank()
                ?: cleanPublishedAt
                ?: EPOCH_ISO_TIMESTAMP
        } else {
            null
        }

internal fun WireItemDto.resolveWireItemTags(): List<String> {
    val directNames = tagNames.mapNotNull { it?.trim()?.lowercase()?.nullIfBlank() }
    if (directNames.isNotEmpty()) return directNames
    return tags.mapNotNull { elem ->
        when (elem) {
            is JsonPrimitive -> elem.contentOrNull?.trim()?.lowercase()?.nullIfBlank()
            is JsonObject ->
                (elem["name"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()?.nullIfBlank()
            else -> null
        }
    }
}

@Serializable
internal data class MediaEnvelopeWireResponse(val media: List<RemoteMediaDto> = emptyList())

@Serializable
internal data class ProblemDetailsWireResponse(
    val type: String? = null,
    val title: String? = null,
    val detail: String? = null,
    val status: Int? = null,
    @SerialName("retry_after_seconds") val retryAfterSeconds: Long? = null,
    @SerialName("max_bytes") val maxBytes: Long? = null,
    val candidates: List<String>? = null,
)

internal data class ParsedProblemDetails(
    val problemType: String,
    val title: String,
    val detail: String,
    val retryAfterSeconds: Long? = null,
    val maxBytes: Long? = null,
    val candidates: List<String> = emptyList(),
)

@Serializable
internal data class HealthDiscoveryWireResponse(
    val status: String = "",
    val service: String? = null,
    @SerialName("canonical_url") val canonicalUrl: String? = null,
    val version: String? = null,
)

@Serializable
internal data class UploadedDocumentItemWire(
    val id: String? = null,
    val title: String? = null,
    @SerialName("content_type") val contentType: String? = null,
)

@Serializable
internal data class UploadedDocumentWireResponse(
    val status: String? = null,
    val id: String? = null,
    val title: String? = null,
    @SerialName("content_type") val contentType: String? = null,
    @SerialName("was_newly_inserted") val wasNewlyInserted: Boolean? = null,
    val item: UploadedDocumentItemWire? = null,
)

internal fun buildPairDevicePayload(code: String, deviceName: String): String =
    rocheJson.encodeToString(
        PairDeviceWireRequest.serializer(),
        PairDeviceWireRequest(pairingCode = code, deviceName = deviceName),
    )

internal fun extractTokenFromPairResponse(raw: String): String =
    rocheJson
        .decodeFromString(PairDeviceWireResponse.serializer(), raw)
        .token
        .nullIfBlank()
        .orEmpty()

internal fun buildImportOpmlPayload(opmlXml: String): String =
    rocheJson.encodeToString(
        ImportOpmlWireRequest.serializer(),
        ImportOpmlWireRequest(opml = opmlXml),
    )

internal fun parseImportedCountJson(raw: String): Int {
    val parsed = rocheJson.decodeFromString(ImportOpmlWireResponse.serializer(), raw)
    return parsed.importedCount ?: parsed.imported
}

internal fun buildSimulcastScanPayload(dryRun: Boolean = false, feedId: String? = null): String =
    rocheJson.encodeToString(
        SimulcastScanWireRequest.serializer(),
        SimulcastScanWireRequest(dryRun = dryRun, feedId = feedId.nullIfBlank()),
    )

internal fun parseSimulcastScanReportJson(raw: String): SimulcastScanReportDto =
    rocheJson.decodeFromString(SimulcastScanReportDto.serializer(), raw)

internal fun buildRebroadcastScanPayload(
    dryRun: Boolean = false,
    feedId: String? = null,
    allFeeds: Boolean = false,
): String =
    rocheJson.encodeToString(
        RebroadcastScanWireRequest.serializer(),
        RebroadcastScanWireRequest(
            dryRun = dryRun,
            feedId = feedId.nullIfBlank(),
            allFeeds = allFeeds,
        ),
    )

internal fun parseRebroadcastScanSummaryJson(raw: String): RebroadcastScanSummaryDto =
    rocheJson.decodeFromString(RebroadcastScanSummaryDto.serializer(), raw)

internal fun parseItemJson(raw: String): RemoteItemDto =
    rocheJson.decodeFromString(WireItemDto.serializer(), raw).toRemoteItemDto()

internal fun normalizePeerSyncRequest(request: PeerSyncRequestDto): PeerSyncRequestDto =
    request.copy(
        deviceName = request.deviceName.nullIfBlank(),
        clientHlc = request.clientHlc.nullIfBlank(),
    )

internal fun buildPeerSyncRequestPayload(request: PeerSyncRequestDto): String =
    rocheJson.encodeToString(
        PeerSyncRequestDto.serializer(),
        normalizePeerSyncRequest(request),
    )

@OptIn(ExperimentalSerializationApi::class)
internal fun encodePeerSyncRequestToStream(request: PeerSyncRequestDto, output: OutputStream) {
    rocheJson.encodeToStream(
        PeerSyncRequestDto.serializer(),
        normalizePeerSyncRequest(request),
        output,
    )
}

internal fun parsePeerSyncResponseJson(raw: String): PeerSyncResponseDto {
    val decoded =
        decodeSyncJsonString(
            serializer = PeerSyncResponseDto.serializer(),
            raw = raw,
            path = PEER_SYNC_PATH,
        )
    return normalizePeerSyncResponse(decoded)
}

internal fun parsePeerSyncResponseStream(stream: InputStream): PeerSyncResponseDto {
    val decoded =
        decodeSyncJsonStream(
            serializer = PeerSyncResponseDto.serializer(),
            stream = stream,
            path = PEER_SYNC_PATH,
        )
    return normalizePeerSyncResponse(decoded)
}

private fun normalizePeerSyncResponse(decoded: PeerSyncResponseDto): PeerSyncResponseDto {
    val serverPeerId =
        decoded.serverPeerId.nullIfBlank()
            ?: throw ApiProtocolException("Missing server_peer_id in $PEER_SYNC_PATH response")
    return decoded.copy(
        serverPeerId = serverPeerId,
        serverHlc = decoded.serverHlc.nullIfBlank().orEmpty(),
        syncTimestamp = decoded.syncTimestamp.nullIfBlank().orEmpty(),
        activePeers = decoded.activePeers.map { it.normalized() }.filter { it.peerId.isNotBlank() },
        tombstones =
            decoded.tombstones.filter {
                it.entityType.isNotBlank() && it.naturalKey.isNotBlank()
            },
        collectionMembershipsDigest = decoded.collectionMembershipsDigest.nullIfBlank(),
    )
}

private val SHA256_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")

internal fun parseMemberSnapshotJson(raw: String): SyncCollectionMembershipsSnapshotDto {
    val decoded =
        decodeSyncJsonString(
            serializer = SyncCollectionMembershipsSnapshotDto.serializer(),
            raw = raw,
            path = MEMBERSHIPS_SNAPSHOT_PATH,
        )
    return normalizeMemberSnapshot(decoded)
}

internal fun parseMemberSnapshotStream(stream: InputStream): SyncCollectionMembershipsSnapshotDto {
    val decoded =
        decodeSyncJsonStream(
            serializer = SyncCollectionMembershipsSnapshotDto.serializer(),
            stream = stream,
            path = MEMBERSHIPS_SNAPSHOT_PATH,
        )
    return normalizeMemberSnapshot(decoded)
}

private fun normalizeMemberSnapshot(
    decoded: SyncCollectionMembershipsSnapshotDto
): SyncCollectionMembershipsSnapshotDto {
    val cleanDigest = decoded.digest.trim()
    if (decoded.syncSeq < 0L || !SHA256_HEX_REGEX.matches(cleanDigest)) {
        throw ApiProtocolException(
            "Invalid or missing digest/sync_seq in $MEMBERSHIPS_SNAPSHOT_PATH response"
        )
    }
    return decoded.copy(
        digest = cleanDigest,
        collections =
            decoded.collections.mapNotNull { group ->
                val colId = group.collectionId.trim()
                if (colId.isEmpty()) {
                    null
                } else {
                    SyncCollectionMembershipGroupDto(
                        collectionId = colId,
                        entryIds = group.entryIds.map { it.trim() }.filter { it.isNotEmpty() },
                    )
                }
            },
    )
}

internal fun buildMembershipRepairRequestPayload(request: SyncMembershipRepairRequestDto): String =
    rocheJson.encodeToString(SyncMembershipRepairRequestDto.serializer(), request)

@OptIn(ExperimentalSerializationApi::class)
internal fun encodeMembershipRepairRequestToStream(
    request: SyncMembershipRepairRequestDto,
    output: OutputStream,
) {
    rocheJson.encodeToStream(SyncMembershipRepairRequestDto.serializer(), request, output)
}

internal fun parseMembershipRepairResponseJson(raw: String): SyncMembershipRepairResponseDto {
    val decoded =
        decodeSyncJsonString(
            serializer = SyncMembershipRepairResponseDto.serializer(),
            raw = raw,
            path = MEMBERSHIP_REPAIR_PATH,
        )
    return normalizeMembershipRepairResponse(decoded)
}

internal fun parseMembershipRepairResponseStream(
    stream: InputStream
): SyncMembershipRepairResponseDto {
    val decoded =
        decodeSyncJsonStream(
            serializer = SyncMembershipRepairResponseDto.serializer(),
            stream = stream,
            path = MEMBERSHIP_REPAIR_PATH,
        )
    return normalizeMembershipRepairResponse(decoded)
}

private fun normalizeMembershipRepairResponse(
    decoded: SyncMembershipRepairResponseDto
): SyncMembershipRepairResponseDto {
    val serverPeerId = decoded.serverPeerId.nullIfBlank()
    if (serverPeerId == null || decoded.syncSeq < 0L) {
        throw ApiProtocolException(
            "Missing server_peer_id or invalid sync_seq in $MEMBERSHIP_REPAIR_PATH response"
        )
    }
    return decoded.copy(
        serverPeerId = serverPeerId,
        serverHlc = decoded.serverHlc.nullIfBlank().orEmpty(),
        syncTimestamp = decoded.syncTimestamp.nullIfBlank().orEmpty(),
        tombstones =
            decoded.tombstones.filter {
                it.entityType.isNotBlank() && it.naturalKey.isNotBlank()
            },
    )
}

private fun <T> decodeSyncJsonString(
    serializer: DeserializationStrategy<T>,
    raw: String,
    path: String,
): T =
    try {
        rocheJson.decodeFromString(serializer, raw)
    } catch (err: SerializationException) {
        throw ApiProtocolException(
            message = err.message ?: "Malformed JSON in $path response",
            cause = err,
        )
    }

@OptIn(ExperimentalSerializationApi::class)
private fun <T> decodeSyncJsonStream(
    serializer: DeserializationStrategy<T>,
    stream: InputStream,
    path: String,
): T =
    try {
        rocheJson.decodeFromStream(serializer, stream)
    } catch (err: SerializationException) {
        throw ApiProtocolException(
            message = err.message ?: "Malformed JSON in $path response",
            cause = err,
        )
    }

internal fun parseMediaJsonArray(raw: String): List<RemoteMediaDto> {
    val trimmed = raw.trimStart()
    val wireMedia =
        when {
            trimmed.startsWith('[') ->
                rocheJson.decodeFromString(ListSerializer(RemoteMediaDto.serializer()), raw)
            trimmed.startsWith('{') ->
                rocheJson.decodeFromString(MediaEnvelopeWireResponse.serializer(), raw).media
            else -> emptyList()
        }
    return wireMedia.map { it.normalized() }.filter { it.id.isNotBlank() }
}

internal fun parseRetryAfterHeader(headers: Map<String, String>): Long? =
    headers.entries
        .firstOrNull { (name, _) -> name.equals(HEADER_RETRY_AFTER, ignoreCase = true) }
        ?.value
        ?.trim()
        ?.toLongOrNull()
        ?.takeIf { it >= 0L }

internal fun parseProblemDetails(
    raw: String,
    statusCode: Int,
    headers: Map<String, String> = emptyMap(),
): ParsedProblemDetails {
    val headerRetryAfter = parseRetryAfterHeader(headers)
    return runCatching {
        val parsed = rocheJson.decodeFromString(ProblemDetailsWireResponse.serializer(), raw)
        val parsedType = parsed.type.nullIfBlank() ?: RocheProblemTypes.BLANK
        val parsedTitle = parsed.title.nullIfBlank() ?: DEFAULT_ERROR_TITLE
        val parsedDetail = parsed.detail.nullIfBlank() ?: raw.ifBlank { "Request failed" }
        val parsedRetryAfter = parsed.retryAfterSeconds ?: headerRetryAfter
        ParsedProblemDetails(
            problemType = parsedType,
            title = parsedTitle,
            detail = parsedDetail,
            retryAfterSeconds = parsedRetryAfter,
            maxBytes = parsed.maxBytes,
            candidates = parsed.candidates.orEmpty().filter { it.isNotBlank() },
        )
    }
        .getOrElse {
            ParsedProblemDetails(
                problemType = RocheProblemTypes.BLANK,
                title = DEFAULT_ERROR_TITLE,
                detail = raw.ifBlank { "Status $statusCode" },
                retryAfterSeconds = headerRetryAfter,
            )
        }
}

internal fun parseHealthDiscoveryJson(
    raw: String,
    probedBaseUrl: String,
): DiscoveredServerDto? = runCatching {
    val parsed = rocheJson.decodeFromString(HealthDiscoveryWireResponse.serializer(), raw)
    if (parsed.status != "ok" || parsed.service.nullIfBlank() != "roche") {
        null
    } else {
        val cleanProbed = probedBaseUrl.trim().trimEnd('/')
        val validatedCanonical =
            parsed.canonicalUrl.nullIfBlank()?.let { rawCanonical ->
                validateCanonicalDiscoveryUrl(rawCanonical, cleanProbed)
            }
        DiscoveredServerDto(
            probedUrl = cleanProbed,
            canonicalUrl = validatedCanonical,
            version = parsed.version.nullIfBlank(),
        )
    }
}
    .getOrNull()

internal fun formatWireDuration(duration: JsonPrimitive?): String? {
    val raw = duration?.contentOrNull?.nullIfBlank() ?: return null
    val seconds = raw.toLongOrNull() ?: return raw
    return formatDurationSecondsLabel(seconds)
}

internal fun parseUploadedDocumentJson(
    raw: String,
    statusCode: Int = HTTP_OK_START,
): UploadedDocumentDto {
    val parsed = rocheJson.decodeFromString(UploadedDocumentWireResponse.serializer(), raw)
    val entryId =
        parsed.item?.id.nullIfBlank()
            ?: parsed.id.nullIfBlank()
            ?: throw ApiProtocolException("Missing entry id in document upload response")
    val title = parsed.item?.title.nullIfBlank() ?: parsed.title.nullIfBlank()
    val contentType = parsed.item?.contentType.nullIfBlank() ?: parsed.contentType.nullIfBlank()
    val inferredCreated = parsed.wasNewlyInserted ?: (statusCode == HTTP_CREATED_CODE)
    val status =
        parsed.status.nullIfBlank()
            ?: if (inferredCreated) UPLOAD_STATUS_CREATED else UPLOAD_STATUS_EXISTING
    return UploadedDocumentDto(
        status = status,
        entryId = entryId,
        title = title,
        contentType = contentType,
    )
}

private const val HTTP_CREATED_CODE = 201
private const val UPLOAD_STATUS_CREATED = "created"
private const val UPLOAD_STATUS_EXISTING = "existing"

internal fun String?.nullIfBlank(): String? = this?.takeIf { it.isNotBlank() }
