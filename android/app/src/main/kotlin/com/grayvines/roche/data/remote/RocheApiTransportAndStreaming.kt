package com.grayvines.roche.data.remote

import com.grayvines.roche.core.detectBotChallengeProvider
import com.grayvines.roche.core.isHttpOrHttpsUrl
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.writeBytesAtomicallyToFile
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class HttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
    val expectBinary: Boolean = false,
    val requirePublicIp: Boolean = false,
    val maxResponseBytes: Int? = null,
    val requireImageContentType: Boolean = false,
    val rejectMarkupContentType: Boolean = false,
    val truncateToMaxResponseBytes: Boolean = false,
    val htmlHeadPrefixOnly: Boolean = false,
    val readTimeoutMs: Long? = null,
    val writeTimeoutMs: Long? = null,
    val callTimeoutMs: Long? = null,
    val compressBodyGzip: Boolean = false,
)

@Suppress("ArrayInDataClass")
data class HttpResponse(
    val statusCode: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
    val bodyBytes: ByteArray? = null,
    val finalUrl: String? = null,
    val permanentRedirectUrl: String? = null,
)

fun interface StreamProgressListener {
    fun onProgress(bytesDownloaded: Long, totalBytes: Long?)
}

enum class StreamFailureReason {
    INVALID_URL,
    HOST_OR_IP_BLOCKED,
    TOO_MANY_REDIRECTS,
    HTTP_ERROR,
    FILE_TOO_LARGE,
    INVALID_CONTENT_TYPE,
    EMPTY_RESPONSE,
    TIMEOUT,
    NETWORK_ERROR,
    STORAGE_ERROR,
    UNKNOWN,
}

sealed interface StreamToFileResult {
    data class Success(val bytesWritten: Long) : StreamToFileResult

    data class Failure(
        val reason: StreamFailureReason,
        val httpStatusCode: Int? = null,
        val detail: String? = null,
    ) : StreamToFileResult
}

fun interface HttpTransport {
    suspend fun execute(request: HttpRequest): HttpResponse

    suspend fun streamToFile(
        request: HttpRequest,
        targetFile: File,
        maxBytes: Long,
    ): Boolean =
        streamTransportResponseToFile(
            transport = this,
            request = request,
            targetFile = targetFile,
            maxBytes = maxBytes,
        )

    suspend fun streamToFileDetailed(
        request: HttpRequest,
        targetFile: File,
        maxBytes: Long,
        onProgress: StreamProgressListener? = null,
    ): StreamToFileResult =
        if (streamToFile(request, targetFile, maxBytes)) {
            val size =
                withContext(Dispatchers.IO) { runCatching { targetFile.length() }.getOrDefault(0L) }
            if (size > 0L) {
                onProgress?.onProgress(size, size)
                StreamToFileResult.Success(size)
            } else {
                StreamToFileResult.Failure(StreamFailureReason.EMPTY_RESPONSE)
            }
        } else {
            StreamToFileResult.Failure(StreamFailureReason.UNKNOWN)
        }
}

fun interface VpnTransportCheck {
    fun isActive(): Boolean
}

internal fun exceedsByteBudget(bytesWritten: Long, incoming: Long, maxBytes: Long): Boolean =
    maxBytes <= 0L || incoming > maxBytes - bytesWritten

internal fun openPartFileChannel(targetFile: File): Pair<File, FileChannel>? = runCatching {
    (targetFile.parentFile ?: targetFile.absoluteFile.parentFile)?.let { parent ->
        Files.createDirectories(parent.toPath())
        val partPath = Files.createTempFile(parent.toPath(), "${targetFile.name}.", ".part")
        val channel = runCatching {
            FileChannel.open(
                partPath,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE,
            )
        }
            .getOrElse { error ->
                runCatchingIgnoring { Files.deleteIfExists(partPath) }
                throw error
            }
        partPath.toFile() to channel
    }
}
    .getOrNull()

internal fun shouldRewriteRedirectToGet(method: String, statusCode: Int): Boolean =
    when (statusCode) {
        HTTP_MOVED_PERMANENTLY,
        HTTP_FOUND -> method.equals(METHOD_POST, ignoreCase = true)
        HTTP_SEE_OTHER ->
            !method.equals(METHOD_GET, ignoreCase = true) &&
                !method.equals(METHOD_HEAD, ignoreCase = true)
        else -> false
    }

internal fun buildRedirectedRequest(
    currentRequest: HttpRequest,
    statusCode: Int,
    nextUrl: String,
    canonicalNextUrl: String = nextUrl,
): HttpRequest {
    val switchToGet = shouldRewriteRedirectToGet(currentRequest.method, statusCode)
    val sameOrigin =
        isSameOriginHost(currentRequest.url, nextUrl) &&
            isSameOriginHost(currentRequest.url, canonicalNextUrl)
    val nextHeaders =
        filterRedirectHeaders(
            headers = currentRequest.headers,
            sameOrigin = sameOrigin,
            dropPayloadHeaders = switchToGet,
        )
    return currentRequest.copy(
        method = if (switchToGet) METHOD_GET else currentRequest.method,
        url = canonicalNextUrl,
        headers = nextHeaders,
        body = if (switchToGet) null else currentRequest.body,
        requirePublicIp = currentRequest.requirePublicIp || !sameOrigin,
        readTimeoutMs = if (sameOrigin) currentRequest.readTimeoutMs else null,
        writeTimeoutMs = if (sameOrigin) currentRequest.writeTimeoutMs else null,
        callTimeoutMs = if (sameOrigin) currentRequest.callTimeoutMs else null,
        compressBodyGzip = currentRequest.compressBodyGzip && !switchToGet && sameOrigin,
    )
}

internal fun shouldRetainRedirectHeader(
    name: String,
    sameOrigin: Boolean,
    dropPayloadHeaders: Boolean,
): Boolean {
    if (
        name.equals(HEADER_HOST, ignoreCase = true) ||
            CONDITIONAL_REQUEST_HEADERS.any { it.equals(name, ignoreCase = true) }
    ) {
        return false
    }
    val allowedOrigin =
        sameOrigin || CROSS_ORIGIN_SENSITIVE_HEADERS.none { it.equals(name, ignoreCase = true) }
    val allowedPayload =
        !dropPayloadHeaders || PAYLOAD_HEADERS.none { it.equals(name, ignoreCase = true) }
    return allowedOrigin && allowedPayload
}

internal fun filterRedirectHeaders(
    headers: Map<String, String>,
    sameOrigin: Boolean,
    dropPayloadHeaders: Boolean,
): Map<String, String> = headers.filterKeys { key ->
    shouldRetainRedirectHeader(key, sameOrigin, dropPayloadHeaders)
}

internal fun resolveRedirectUrl(baseUrl: String, location: String): String? = runCatching {
    val cleanBase = encodeNonAuthorityHttpUrlChars(baseUrl)
    val baseUri = ensureNonEmptyPathForResolve(URI.create(cleanBase))
    val trimmedLoc = trimUrlSpacesRejectControlChars(location)
    val cleanLoc =
        if (hasUrlAuthorityPrefix(trimmedLoc)) {
            encodeNonAuthorityHttpUrlChars(trimmedLoc)
        } else {
            encodeUrlTailChars(trimmedLoc)
        }
    val resolved =
        if (cleanLoc.startsWith("?")) {
            val baseWithoutQuery = baseUri.toString().substringBefore('#').substringBefore('?')
            URI.create("$baseWithoutQuery$cleanLoc").toString()
        } else {
            baseUri.resolve(cleanLoc).toString()
        }
    resolved.takeIf(::isHttpOrHttpsUrl)
}
    .getOrNull()

private fun ensureNonEmptyPathForResolve(uri: URI): URI {
    val rawPath = uri.rawPath
    if (!rawPath.isNullOrEmpty() || uri.rawAuthority.isNullOrEmpty()) return uri
    val queryPart = uri.rawQuery?.let { "?$it" }.orEmpty()
    val fragmentPart = uri.rawFragment?.let { "#$it" }.orEmpty()
    return URI.create("${uri.scheme}://${uri.rawAuthority}/$queryPart$fragmentPart")
}

internal fun isSameOriginHost(firstUrl: String, secondUrl: String): Boolean = runCatching {
    val origin = URI.create(encodeNonAuthorityHttpUrlChars(firstUrl)).toURL()
    val target = URI.create(encodeNonAuthorityHttpUrlChars(secondUrl)).toURL()
    val originHost = origin.host
    val targetHost = target.host
    val sameProtocol = origin.protocol.equals(target.protocol, ignoreCase = true)
    val originPort = origin.port.takeIf { it != -1 } ?: origin.defaultPort
    val targetPort = target.port.takeIf { it != -1 } ?: target.defaultPort
    originHost.isNotBlank() &&
        originHost.equals(targetHost, ignoreCase = true) &&
        sameProtocol &&
        originPort != -1 &&
        originPort == targetPort
}
    .getOrDefault(false)

internal suspend fun streamTransportResponseToFile(
    transport: HttpTransport,
    request: HttpRequest,
    targetFile: File,
    maxBytes: Long,
): Boolean {
    val response =
        transport.execute(
            HttpRequest(
                method = METHOD_GET,
                url = request.url,
                headers = request.headers,
                expectBinary = true,
                requirePublicIp = request.requirePublicIp,
                requireImageContentType = request.requireImageContentType,
            )
        )
    val contentTypeAllowed =
        !request.requireImageContentType ||
            isAllowedImageContentType(response.headerValue(HEADER_CONTENT_TYPE))
    val bytes = response.bodyBytes ?: response.body.toByteArray(Charsets.UTF_8)
    val valid =
        response.statusCode in HTTP_OK_START..HTTP_OK_END &&
            contentTypeAllowed &&
            bytes.isNotEmpty() &&
            bytes.size <= maxBytes
    return if (!valid) {
        false
    } else {
        withContext(Dispatchers.IO) {
            writeBytesAtomicallyToFile(bytes, targetFile)
        }
    }
}

internal fun encodePathSegment(raw: String): String =
    URLEncoder.encode(raw, Charsets.UTF_8).replace("+", "%20")

internal fun authHeaders(token: String): Map<String, String> =
    if (token.isBlank()) {
        emptyMap()
    } else {
        mapOf(HEADER_AUTHORIZATION to "Bearer $token")
    }

internal fun ensureSuccess(response: HttpResponse) {
    if (response.statusCode in HTTP_OK_START..HTTP_OK_END) return
    val problem = parseProblemDetails(response.body, response.statusCode, response.headers)
    throw ProblemDetailsException(
        statusCode = response.statusCode,
        title = problem.title,
        detail = problem.detail,
        problemType = problem.problemType,
        retryAfterSeconds = problem.retryAfterSeconds,
        maxBytes = problem.maxBytes,
        candidates = problem.candidates,
    )
}

internal fun ensureExternalSuccess(response: HttpResponse) {
    if (response.statusCode !in HTTP_OK_START..HTTP_OK_END) {
        val challengeProvider = detectBotChallengeProvider(response.statusCode, response.headers)
        if (challengeProvider != null) {
            throw BotChallengeException(
                statusCode = response.statusCode,
                provider = challengeProvider,
            )
        }
        throw HttpStatusException(response.statusCode)
    }
}

internal const val METHOD_GET = "GET"
private const val METHOD_POST = "POST"
private const val METHOD_HEAD = "HEAD"
private const val HTTP_MOVED_PERMANENTLY = 301
private const val HTTP_FOUND = 302
private const val HTTP_SEE_OTHER = 303
private const val HTTP_PERMANENT_REDIRECT = 308
internal val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
internal val PERMANENT_REDIRECT_STATUS_CODES =
    setOf(HTTP_MOVED_PERMANENTLY, HTTP_PERMANENT_REDIRECT)
internal const val INTERNAL_PERMANENT_REDIRECT_HEADER = "X-Roche-Internal-Permanent-Redirect-Url"
internal const val HEADER_IF_NONE_MATCH = "If-None-Match"
internal const val HEADER_IF_MODIFIED_SINCE = "If-Modified-Since"
private val CONDITIONAL_REQUEST_HEADERS = listOf(HEADER_IF_NONE_MATCH, HEADER_IF_MODIFIED_SINCE)
internal const val REDIRECT_MISSING_LOCATION_MESSAGE = "Redirect missing Location header"
internal const val TOO_MANY_REDIRECTS_MESSAGE = "Too many redirects"
internal const val INVALID_REDIRECT_TARGET_MESSAGE = "Invalid redirect target"
internal const val HEADER_HOST = "Host"
internal const val HEADER_LOCATION = "Location"
internal const val HEADER_USER_AGENT = "User-Agent"
internal const val HEADER_ACCEPT = "Accept"
internal const val HEADER_ACCEPT_ENCODING = "Accept-Encoding"
internal const val HEADER_AUTHORIZATION = "Authorization"
private const val HEADER_COOKIE = "Cookie"
private const val HEADER_PROXY_AUTHORIZATION = "Proxy-Authorization"
internal const val HEADER_CONTENT_TYPE = "Content-Type"
private const val HEADER_CONTENT_LENGTH = "Content-Length"
private const val HEADER_TRANSFER_ENCODING = "Transfer-Encoding"
internal const val HEADER_CONTENT_ENCODING = "Content-Encoding"
internal const val HEADER_RETRY_AFTER = "Retry-After"
internal const val CONTENT_TYPE_JSON = "application/json"
private const val HEADER_YOUTUBE_LOUNGE_TOKEN = "X-YouTube-LoungeId-Token"
private val CROSS_ORIGIN_SENSITIVE_HEADERS =
    listOf(
        HEADER_AUTHORIZATION,
        HEADER_COOKIE,
        HEADER_PROXY_AUTHORIZATION,
        HEADER_YOUTUBE_LOUNGE_TOKEN,
    )
private val PAYLOAD_HEADERS =
    listOf(
        HEADER_CONTENT_TYPE,
        HEADER_CONTENT_LENGTH,
        HEADER_TRANSFER_ENCODING,
        HEADER_CONTENT_ENCODING,
    )
internal const val HTTP_OK_START = 200
internal const val HTTP_OK_END = 299
internal const val READ_BUFFER_CHARS = 8_192
internal const val MAX_RESPONSE_CHARS = 64 * 1024 * 1024
internal const val MAX_MEDIA_BYTES = 50 * 1024 * 1024
internal const val MAX_EPUB_MEDIA_BYTES = 100 * 1024 * 1024
private const val MEDIA_TYPE_EPUB = "epub"

internal fun maxMediaBytesForType(mediaType: String?): Long =
    if (mediaType.equals(MEDIA_TYPE_EPUB, ignoreCase = true)) {
        MAX_EPUB_MEDIA_BYTES.toLong()
    } else {
        MAX_MEDIA_BYTES.toLong()
    }

internal const val MAX_AUDIO_ENCLOSURE_BYTES = 500L * 1024L * 1024L
internal const val MAX_REDIRECTS = 5
internal const val STREAM_MAX_REDIRECTS = 15
internal const val AUDIO_MAX_REDIRECTS = 15
internal const val CONNECT_TIMEOUT_MS = 10_000L
internal const val READ_TIMEOUT_MS = 15_000L
internal const val ENRICH_READ_TIMEOUT_MS = 35_000L
internal const val SYNC_READ_TIMEOUT_MS = 120_000L
internal const val SYNC_WRITE_TIMEOUT_MS = 60_000L
internal const val SYNC_CALL_TIMEOUT_MS = 180_000L
internal const val STREAM_CONNECT_TIMEOUT_MS = 15_000L
internal const val STREAM_READ_TIMEOUT_MS = 60_000L
