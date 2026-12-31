package com.grayvines.roche.data.remote

import com.grayvines.roche.core.EXTERNAL_BROWSER_USER_AGENT
import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.SYNC_MAX_URL_LEN
import com.grayvines.roche.core.YOUTUBE_DESKTOP_USER_AGENT
import com.grayvines.roche.core.canonicalizeYoutubeWebUrl
import com.grayvines.roche.core.hasPdfMagicHeader
import com.grayvines.roche.core.isValidRasterFaviconResponse
import com.grayvines.roche.core.isYoutubeFeedUrl
import com.grayvines.roche.core.isYoutubeUrl
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.runSuspendCatching
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Dedicated client for all untrusted public-internet requests (RSS/Atom feeds, article HTML,
 * external thumbnails/favicons, podcast enclosures, and public catalog metadata).
 *
 * Uses [PinnedPublicHttpTransport] (OkHttp with [PublicPinnedDns] and
 * [PublicUrlRedirectInterceptor]) by default so every hop validates DNS and pins the socket
 * directly to validated public IPs without ever sharing the Tailnet server [ServerOkHttpTransport]
 * path.
 */
internal data class FetchedFeedPayload(
    val body: String,
    val finalUrl: String? = null,
    val permanentRedirectUrl: String? = null,
)

class PublicWebFetcher(internal val transport: HttpTransport = PinnedPublicHttpTransport()) {
    internal suspend fun fetchFeedPayload(feedUrl: String): Result<FetchedFeedPayload> =
        runSuspendCatching {
            val (trimmed, isYoutubeWeb) = resolvePublicFetchTarget(feedUrl)
            val headers = buildMap {
                put(
                    HEADER_USER_AGENT,
                    if (isYoutubeWeb) YOUTUBE_DESKTOP_USER_AGENT else EXTERNAL_BROWSER_USER_AGENT,
                )
                put(HEADER_ACCEPT, PUBLIC_FEED_ACCEPT)
                if (isYoutubeWeb) {
                    put(HEADER_ACCEPT_LANGUAGE, YOUTUBE_ACCEPT_LANGUAGE)
                    put(HEADER_COOKIE, YOUTUBE_CONSENT_COOKIE)
                }
            }
            val response =
                transport.execute(
                    HttpRequest(
                        method = METHOD_GET_PUBLIC,
                        url = trimmed,
                        headers = headers,
                        requirePublicIp = true,
                        maxResponseBytes = MAX_PUBLIC_FEED_BYTES,
                    )
                )
            ensureExternalSuccess(response)
            FetchedFeedPayload(
                body = response.body,
                finalUrl = response.finalUrl,
                permanentRedirectUrl = response.permanentRedirectUrl,
            )
        }

    internal suspend fun fetchFeedXml(feedUrl: String): Result<String> =
        fetchFeedPayload(feedUrl).map { it.body }

    internal suspend fun fetchHtml(pageUrl: String): Result<String> = runSuspendCatching {
        val (trimmed, isYoutubeWeb) = resolvePublicFetchTarget(pageUrl)
        val headers = buildMap {
            put(
                HEADER_USER_AGENT,
                if (isYoutubeWeb) YOUTUBE_DESKTOP_USER_AGENT else EXTERNAL_BROWSER_USER_AGENT,
            )
            put(HEADER_ACCEPT, PUBLIC_HTML_ACCEPT)
            if (isYoutubeWeb) {
                put(HEADER_ACCEPT_LANGUAGE, YOUTUBE_ACCEPT_LANGUAGE)
                put(HEADER_COOKIE, YOUTUBE_CONSENT_COOKIE)
            }
        }
        val response =
            transport.execute(
                HttpRequest(
                    method = METHOD_GET_PUBLIC,
                    url = trimmed,
                    headers = headers,
                    requirePublicIp = true,
                    maxResponseBytes = MAX_PUBLIC_HTML_BYTES,
                )
            )
        ensureExternalSuccess(response)
        response.body
    }

    internal suspend fun fetchHtmlHeadPrefix(
        url: String,
        maxBytes: Int = DEFAULT_HTML_HEAD_PREFIX_BYTES,
    ): Result<HtmlHeadPrefix?> = runSuspendCatching {
        val rawTrimmed = url.trim()
        require(rawTrimmed.length <= SYNC_MAX_URL_LEN) {
            "Preview URL exceeds maximum length ($SYNC_MAX_URL_LEN)"
        }
        val (trimmed, isYoutubeWeb) = resolvePublicFetchTarget(rawTrimmed)
        require(trimmed.length <= SYNC_MAX_URL_LEN) {
            "Preview URL exceeds maximum length ($SYNC_MAX_URL_LEN)"
        }
        val boundedMax = maxBytes.coerceIn(1, MAX_PUBLIC_HTML_BYTES)
        val headers = buildMap {
            put(
                HEADER_USER_AGENT,
                if (isYoutubeWeb) YOUTUBE_DESKTOP_USER_AGENT else EXTERNAL_BROWSER_USER_AGENT,
            )
            put(HEADER_ACCEPT, PUBLIC_HTML_HEAD_PREFIX_ACCEPT)
            put(HEADER_ACCEPT_ENCODING, ENCODING_IDENTITY)
            if (isYoutubeWeb) {
                put(HEADER_ACCEPT_LANGUAGE, YOUTUBE_ACCEPT_LANGUAGE)
                put(HEADER_COOKIE, YOUTUBE_CONSENT_COOKIE)
            }
        }
        val response =
            transport.execute(
                HttpRequest(
                    method = METHOD_GET_PUBLIC,
                    url = trimmed,
                    headers = headers,
                    requirePublicIp = true,
                    maxResponseBytes = boundedMax,
                    truncateToMaxResponseBytes = true,
                    htmlHeadPrefixOnly = true,
                )
            )
        ensureExternalSuccess(response)
        val contentType = response.headerValue(HEADER_CONTENT_TYPE_PUBLIC)
        val rawBodyBytes = response.bodyBytes
        val body = response.body
        val rejected =
            !isAllowedHtmlHeadContentType(contentType) ||
                rawBodyBytes != null && looksLikeBinaryPrefix(rawBodyBytes) ||
                looksLikeBinaryDecodedHtml(body)
        if (rejected) {
            null
        } else {
            HtmlHeadPrefix(
                html = body,
                finalUrl = response.finalUrl?.takeIf { it.isNotBlank() } ?: trimmed,
            )
        }
    }

    private fun resolvePublicFetchTarget(rawUrl: String): Pair<String, Boolean> {
        val rawTrimmed = rawUrl.trim()
        PublicUrlValidator.ensurePublicUrlSyntax(rawTrimmed)
        val isYoutubeWeb = isYoutubeUrl(rawTrimmed) && !isYoutubeFeedUrl(rawTrimmed)
        val effectiveUrl = if (isYoutubeWeb) canonicalizeYoutubeWebUrl(rawTrimmed) else rawTrimmed
        if (effectiveUrl != rawTrimmed) {
            PublicUrlValidator.ensurePublicUrlSyntax(effectiveUrl)
        }
        return effectiveUrl to isYoutubeWeb
    }

    internal suspend fun fetchJson(
        url: String,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Int = MAX_PUBLIC_JSON_BYTES,
    ): Result<String> = runSuspendCatching {
        val trimmed = url.trim()
        PublicUrlValidator.ensurePublicUrlSyntax(trimmed)
        val boundedMax = maxBytes.coerceIn(1, MAX_PUBLIC_JSON_BYTES)
        val mergedHeaders = buildMap {
            put(HEADER_USER_AGENT, EXTERNAL_BROWSER_USER_AGENT)
            put(HEADER_ACCEPT, PUBLIC_JSON_ACCEPT)
            putAll(headers)
        }
        val response =
            transport.execute(
                HttpRequest(
                    method = METHOD_GET_PUBLIC,
                    url = trimmed,
                    headers = mergedHeaders,
                    requirePublicIp = true,
                    maxResponseBytes = boundedMax,
                )
            )
        ensureExternalSuccess(response)
        response.body
    }

    internal suspend fun postYoutubeJson(url: String, jsonBody: String): String {
        val trimmed = url.trim()
        PublicUrlValidator.ensurePublicUrlSyntax(trimmed)
        val uri = runCatching { URI(trimmed) }.getOrNull()
        val host = uri?.host?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.').orEmpty()
        val validPort = uri != null && (uri.port == -1 || uri.port == YOUTUBE_HTTPS_PORT)
        val validTarget =
            uri != null &&
                uri.scheme.equals("https", ignoreCase = true) &&
                host == YOUTUBE_PRIMARY_HOST &&
                validPort &&
                uri.path == YOUTUBE_BROWSE_PATH
        require(validTarget) {
            "YouTube browse POST must target https://www.youtube.com/youtubei/v1/browse"
        }
        val headers =
            mapOf(
                HEADER_USER_AGENT to YOUTUBE_DESKTOP_USER_AGENT,
                HEADER_ACCEPT to PUBLIC_JSON_ACCEPT,
                HEADER_ACCEPT_LANGUAGE to YOUTUBE_ACCEPT_LANGUAGE,
                HEADER_CONTENT_TYPE_PUBLIC to CONTENT_TYPE_JSON_PUBLIC,
                HEADER_COOKIE to YOUTUBE_CONSENT_COOKIE,
            )
        val response =
            transport.execute(
                HttpRequest(
                    method = METHOD_POST_PUBLIC,
                    url = trimmed,
                    headers = headers,
                    body = jsonBody,
                    requirePublicIp = true,
                    maxResponseBytes = MAX_PUBLIC_JSON_BYTES,
                )
            )
        ensureExternalSuccess(response)
        return response.body
    }

    internal suspend fun probeRasterFavicon(faviconUrl: String): Boolean = runSuspendCatching {
        val trimmed = faviconUrl.trim()
        PublicUrlValidator.ensurePublicUrlSyntax(trimmed)
        val response =
            transport.execute(
                HttpRequest(
                    method = METHOD_GET_PUBLIC,
                    url = trimmed,
                    headers =
                        mapOf(
                            HEADER_USER_AGENT to EXTERNAL_BROWSER_USER_AGENT,
                            HEADER_ACCEPT to PUBLIC_IMAGE_ACCEPT,
                        ),
                    expectBinary = true,
                    requirePublicIp = true,
                    maxResponseBytes = FAVICON_SNIFF_BYTES,
                    truncateToMaxResponseBytes = true,
                )
            )
        if (response.statusCode !in HTTP_OK_START..HTTP_OK_END) {
            false
        } else {
            val contentType = response.headerValue(HEADER_CONTENT_TYPE_PUBLIC)
            val bytes = response.bodyBytes ?: response.body.toByteArray(Charsets.ISO_8859_1)
            val prefix =
                if (bytes.size > FAVICON_SNIFF_BYTES) {
                    bytes.copyOfRange(0, FAVICON_SNIFF_BYTES)
                } else {
                    bytes
                }
            isValidRasterFaviconResponse(contentType, prefix)
        }
    }
        .getOrDefault(false)

    internal suspend fun fetchPdfBytes(
        pdfUrl: String,
        maxBytes: Int = MAX_PUBLIC_PDF_BYTES,
    ): ByteArray? = runSuspendCatching {
        val trimmed = pdfUrl.trim()
        PublicUrlValidator.ensurePublicUrlSyntax(trimmed)
        val boundedMax = maxBytes.coerceIn(1, MAX_PUBLIC_PDF_BYTES)
        val response =
            transport.execute(
                HttpRequest(
                    method = METHOD_GET_PUBLIC,
                    url = trimmed,
                    headers =
                        mapOf(
                            HEADER_USER_AGENT to EXTERNAL_BROWSER_USER_AGENT,
                            HEADER_ACCEPT to PUBLIC_PDF_ACCEPT,
                        ),
                    expectBinary = true,
                    requirePublicIp = true,
                    maxResponseBytes = boundedMax,
                )
            )
        val bytes =
            if (response.statusCode in HTTP_OK_START..HTTP_OK_END) {
                response.bodyBytes ?: response.body.toByteArray(Charsets.ISO_8859_1)
            } else {
                null
            }
        bytes?.takeIf {
            it.size in MIN_PDF_BYTES..boundedMax &&
                hasPdfMagicHeader(it, maxLeadingOffset = PDF_MAGIC_SCAN_LIMIT)
        }
    }
        .getOrNull()

    internal suspend fun streamImageToFile(
        imageUrl: String,
        targetFile: File,
        maxBytes: Long = MAX_MEDIA_BYTES.toLong(),
    ): Boolean = runSuspendCatching {
        val trimmed = imageUrl.trim()
        PublicUrlValidator.ensurePublicUrlSyntax(trimmed)
        val streamed =
            transport.streamToFile(
                request =
                    HttpRequest(
                        method = METHOD_GET_PUBLIC,
                        url = trimmed,
                        headers =
                            mapOf(
                                HEADER_USER_AGENT to EXTERNAL_BROWSER_USER_AGENT,
                                HEADER_ACCEPT to PUBLIC_IMAGE_ACCEPT,
                            ),
                        expectBinary = true,
                        requirePublicIp = true,
                        requireImageContentType = true,
                    ),
                targetFile = targetFile,
                maxBytes = maxBytes,
            )
        if (!streamed) {
            false
        } else {
            validateStreamedImageFile(targetFile)
        }
    }
        .getOrDefault(false)

    internal suspend fun streamBinaryToFile(
        fileUrl: String,
        targetFile: File,
        maxBytes: Long = MAX_AUDIO_ENCLOSURE_BYTES,
    ): Boolean =
        streamBinaryToFileDetailed(
            fileUrl = fileUrl,
            targetFile = targetFile,
            maxBytes = maxBytes,
        ) is
            StreamToFileResult.Success

    internal suspend fun streamBinaryToFileDetailed(
        fileUrl: String,
        targetFile: File,
        maxBytes: Long = MAX_AUDIO_ENCLOSURE_BYTES,
        onProgress: StreamProgressListener? = null,
        rejectMarkupPayload: Boolean = false,
    ): StreamToFileResult = runSuspendCatching {
        val trimmed = trimUrlSpacesRejectControlChars(fileUrl)
        PublicUrlValidator.ensurePublicUrlSyntax(trimmed)
        val result =
            transport.streamToFileDetailed(
                request =
                    HttpRequest(
                        method = METHOD_GET_PUBLIC,
                        url = trimmed,
                        headers = mapOf(HEADER_USER_AGENT to EXTERNAL_BROWSER_USER_AGENT),
                        expectBinary = true,
                        requirePublicIp = true,
                        rejectMarkupContentType = rejectMarkupPayload,
                    ),
                targetFile = targetFile,
                maxBytes = maxBytes,
                onProgress = onProgress,
            )
        if (rejectMarkupPayload && result is StreamToFileResult.Success) {
            validateStreamedBinaryPayload(targetFile, result)
        } else {
            result
        }
    }
        .getOrElse { err ->
            val failure =
                if (err is IOException) {
                    classifyStreamIoException(err)
                } else {
                    StreamToFileResult.Failure(
                        reason = StreamFailureReason.UNKNOWN,
                        detail = err.message,
                    )
                }
            RocheLog.warn(
                PUBLIC_FETCHER_LOG_TAG,
                "Binary stream failed for ${redactUrlForLog(fileUrl)}: ${failure.reason}",
                err,
            )
            failure
        }
}

internal suspend fun validateStreamedBinaryPayload(
    targetFile: File,
    success: StreamToFileResult.Success,
): StreamToFileResult =
    withContext(Dispatchers.IO) {
        val head = ByteArray(MARKUP_PREFIX_SCAN_BYTES)
        val read = runCatching { targetFile.inputStream().use { it.read(head) } }.getOrDefault(-1)
        if (read <= 0 || looksLikeMarkupPayload(head, read)) {
            runCatchingIgnoring { targetFile.delete() }
            StreamToFileResult.Failure(
                reason = StreamFailureReason.INVALID_CONTENT_TYPE,
                detail = "Markup response",
            )
        } else {
            success
        }
    }

internal suspend fun validateStreamedImageFile(targetFile: File): Boolean =
    withContext(Dispatchers.IO) {
        val head = ByteArray(MARKUP_PREFIX_SCAN_BYTES)
        val read = runCatching { targetFile.inputStream().use { it.read(head) } }.getOrDefault(-1)
        val isValid = read > 0 && !looksLikeMarkupPayload(head, read)
        if (!isValid) {
            runCatchingIgnoring { targetFile.delete() }
        }
        isValid
    }

internal fun isAllowedImageContentType(rawHeader: String?): Boolean {
    val mime = rawHeader?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
    return when {
        mime.isEmpty() -> true
        mime == "image/svg+xml" -> false
        mime.startsWith("image/") -> true
        mime == "application/ico" ||
            mime == "application/x-ico" ||
            mime == "application/octet-stream" ||
            mime == "binary/octet-stream" -> true
        else -> false
    }
}

internal fun looksLikeMarkupPayload(bytes: ByteArray, length: Int = bytes.size): Boolean {
    val limit = minOf(length, bytes.size, MARKUP_PREFIX_SCAN_BYTES).coerceAtLeast(0)
    if (limit <= 0) return false
    val start = if (hasUtf8Bom(bytes, limit)) UTF8_BOM_BYTES.size else 0
    if (start >= limit) return false
    val head =
        String(bytes, start, limit - start, Charsets.ISO_8859_1).trimStart().lowercase(Locale.ROOT)
    return head.startsWith("<!doctype") ||
        head.startsWith("<html") ||
        head.startsWith("<svg") ||
        head.startsWith("<?xml")
}

private fun hasUtf8Bom(bytes: ByteArray, limit: Int): Boolean =
    limit >= UTF8_BOM_BYTES.size &&
        UTF8_BOM_BYTES.indices.all { i -> bytes[i] == UTF8_BOM_BYTES[i] }

internal fun HttpResponse.headerValue(name: String): String? =
    headers.entries.firstOrNull { (k, _) -> k.equals(name, ignoreCase = true) }?.value

private val UTF8_BOM_BYTES = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
private const val PUBLIC_FETCHER_LOG_TAG = "PublicWebFetcher"
private const val HEADER_CONTENT_TYPE_PUBLIC = "Content-Type"
private const val CONTENT_TYPE_JSON_PUBLIC = "application/json"
private const val YOUTUBE_PRIMARY_HOST = "www.youtube.com"
private const val YOUTUBE_HTTPS_PORT = 443
private const val YOUTUBE_BROWSE_PATH = "/youtubei/v1/browse"
private const val HEADER_ACCEPT_LANGUAGE = "Accept-Language"
private const val HEADER_COOKIE = "Cookie"
internal const val YOUTUBE_ACCEPT_LANGUAGE = "en-US,en;q=0.9"
internal const val YOUTUBE_CONSENT_COOKIE = "SOCS=CAESEwgDEgk0ODE3Nzk3MjQaAmVuIAEaBgiA_LyaBg"
internal const val FAVICON_SNIFF_BYTES = 4_096
private const val MARKUP_PREFIX_SCAN_BYTES = 64
private const val METHOD_GET_PUBLIC = "GET"
private const val METHOD_POST_PUBLIC = "POST"
internal const val MAX_PUBLIC_FEED_BYTES = 50 * 1024 * 1024
internal const val MAX_PUBLIC_HTML_BYTES = 5 * 1024 * 1024
internal const val DEFAULT_HTML_HEAD_PREFIX_BYTES = 131_072
internal const val MAX_PUBLIC_JSON_BYTES = 5 * 1024 * 1024
internal const val MAX_PUBLIC_PDF_BYTES = 25 * 1024 * 1024
private const val MIN_PDF_BYTES = 5
private const val PDF_MAGIC_SCAN_LIMIT = 1024
internal const val PUBLIC_FEED_ACCEPT =
    "application/rss+xml, application/atom+xml, application/feed+json, application/xml, text/xml;q=0.9, application/json;q=0.8, */*;q=0.5"
private const val PUBLIC_HTML_ACCEPT =
    "text/html, application/xhtml+xml, application/xml;q=0.9, */*;q=0.8"
private const val PUBLIC_HTML_HEAD_PREFIX_ACCEPT =
    "text/html, application/xhtml+xml;q=0.9, */*;q=0.1"
private const val PUBLIC_JSON_ACCEPT = "application/json, */*;q=0.5"
private const val PUBLIC_IMAGE_ACCEPT =
    "image/avif,image/webp,image/png,image/jpeg,image/*,*/*;q=0.8"
private const val PUBLIC_PDF_ACCEPT = "application/pdf, application/octet-stream;q=0.8, */*;q=0.5"
