package com.grayvines.roche.data.remote

import com.grayvines.roche.core.moveFileAtomically
import com.grayvines.roche.core.runCatchingIgnoring
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.IDN
import java.net.Proxy
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

internal fun OkHttpClient.Builder.applyHardenedTransportDefaults(
    dns: Dns,
    connectTimeoutMs: Long,
    readTimeoutMs: Long,
): OkHttpClient.Builder =
    proxy(Proxy.NO_PROXY)
        .dns(dns)
        .cookieJar(CookieJar.NO_COOKIES)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE)
        .cache(null)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)

internal fun shutdownOkHttpClient(client: OkHttpClient) {
    runCatchingIgnoring {
        client.dispatcher.cancelAll()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }
}

internal fun normalizeAsciiDnsHost(hostname: String): String {
    val trimmed = hostname.trim()
    if (trimmed.isEmpty() || hasDisallowedDnsChar(trimmed)) {
        return ""
    }
    return when {
        trimmed.startsWith("[") && trimmed.endsWith("]") -> normalizeBracketedIpv6Host(trimmed)
        ':' in trimmed -> normalizeRawIpv6Host(trimmed)
        '[' in trimmed || ']' in trimmed -> ""
        else ->
            runCatching { IDN.toASCII(trimmed, IDN.ALLOW_UNASSIGNED).lowercase(Locale.ROOT) }
                .getOrDefault("")
    }
}

internal fun unwrapSingleIpv6Brackets(host: String): String =
    if (host.startsWith("[") && host.endsWith("]") && host.length >= MIN_BRACKETED_HOST_LENGTH) {
        host.substring(1, host.length - 1)
    } else {
        host
    }

private fun isAsciiControl(ch: Char): Boolean = ch <= ASCII_CONTROL_MAX || ch == ASCII_DELETE

private fun hasDisallowedDnsChar(host: String): Boolean = host.any { ch ->
    ch == '%' || isAsciiControl(ch) || ch.isWhitespace()
}

private fun isIpv6LiteralChar(ch: Char): Boolean {
    val isHex = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
    return isHex || ch == ':' || ch == '.'
}

private fun normalizeBracketedIpv6Host(trimmed: String): String {
    val inner = unwrapSingleIpv6Brackets(trimmed)
    val isValidLiteral = inner.isNotEmpty() && ':' in inner && inner.all(::isIpv6LiteralChar)
    return if (isValidLiteral) trimmed.lowercase(Locale.ROOT) else ""
}

private fun normalizeRawIpv6Host(trimmed: String): String =
    if (trimmed.all(::isIpv6LiteralChar)) "[${trimmed.lowercase(Locale.ROOT)}]" else ""

internal fun buildOkHttpRequest(request: HttpRequest, canonicalUrl: String): Request {
    val builder = Request.Builder().url(parseValidatedHttpUrl(canonicalUrl))
    val hasAcceptEncoding =
        request.headers.keys.any { it.equals(HEADER_ACCEPT_ENCODING, ignoreCase = true) }
    if (!hasAcceptEncoding) {
        builder.header(
            HEADER_ACCEPT_ENCODING,
            if (request.expectBinary) ENCODING_IDENTITY else ENCODING_GZIP,
        )
    }
    request.headers.forEach { (key, value) ->
        if (!key.equals(HEADER_HOST, ignoreCase = true)) {
            builder.header(key, value)
        }
    }
    val requestBody = buildOkHttpRequestBody(request, builder)
    return builder.method(request.method, requestBody).build()
}

internal fun buildOkHttpRequestBody(
    request: HttpRequest,
    builder: Request.Builder,
): RequestBody? {
    val rawBody = request.body
    if (rawBody != null) {
        val hasContentType =
            request.headers.keys.any { it.equals(HEADER_CONTENT_TYPE, ignoreCase = true) }
        if (!hasContentType) {
            builder.header(HEADER_CONTENT_TYPE, CONTENT_TYPE_JSON)
        }
        return rawBody.toByteArray(Charsets.UTF_8).toRequestBody(contentType = null)
    }
    return if (request.method.uppercase(Locale.ROOT) in METHODS_REQUIRING_BODY) {
        ByteArray(0).toRequestBody(contentType = null)
    } else {
        null
    }
}

internal suspend fun <T> executeCancellably(
    call: Call,
    block: suspend (Response) -> T,
): T {
    val completionHandle =
        currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                call.cancel()
            }
        }
    return try {
        call.awaitResponse().use { response -> block(response) }
    } catch (err: IOException) {
        currentCoroutineContext().ensureActive()
        throw err
    } finally {
        completionHandle?.dispose()
    }
}

internal suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(
        object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) {
                    continuation.resumeWithException(e)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                if (continuation.isActive) {
                    continuation.resume(response) { _, _, _ ->
                        runCatchingIgnoring { response.close() }
                    }
                } else {
                    runCatchingIgnoring { response.close() }
                }
            }
        }
    )
}

internal suspend fun readBoundedHttpResponse(
    response: Response,
    request: HttpRequest,
    defaultTextMaxBytes: Int,
): HttpResponse {
    val statusCode = response.code
    val headers = flattenOkHttpHeaders(response.headers)
    val bytes =
        readBoundedResponseBytes(
            response = response,
            request = request,
            statusCode = statusCode,
            headers = headers,
            defaultTextMaxBytes = defaultTextMaxBytes,
        )
    val isSuccess = statusCode in HTTP_OK_START..HTTP_OK_END
    val text = if (request.expectBinary && isSuccess) "" else bytes.toString(Charsets.UTF_8)
    return HttpResponse(
        statusCode = statusCode,
        body = text,
        headers = headers,
        bodyBytes = bytes.takeIf { request.expectBinary },
    )
}

internal suspend fun readBoundedResponseBytes(
    response: Response,
    request: HttpRequest,
    statusCode: Int,
    headers: Map<String, String>,
    defaultTextMaxBytes: Int = DEFAULT_PUBLIC_TEXT_MAX_BYTES,
): ByteArray {
    val maxBytes = resolveResponseByteBudget(request, statusCode, defaultTextMaxBytes)
    val isGzipped = !request.expectBinary && isGzipContentEncoding(headers)
    val declaredLength = response.body.contentLength()
    if (hasEmptyResponseBody(statusCode, declaredLength)) {
        return ByteArray(0)
    }
    if (request.truncateToMaxResponseBytes && statusCode in HTTP_OK_START..HTTP_OK_END) {
        return drainStreamPrefix(response.body.byteStream(), maxBytes)
    }
    if (declaredLength > maxBytes.toLong()) {
        throw ResponseTooLargeException(maxBytes = maxBytes.toLong())
    }
    val boundedWireStream = BoundedInputStream(response.body.byteStream(), maxBytes.toLong())
    val decodedStream =
        if (isGzipped) {
            try {
                GZIPInputStream(boundedWireStream)
            } catch (err: IOException) {
                runCatchingIgnoring { boundedWireStream.close() }
                throw err
            }
        } else {
            boundedWireStream
        }
    return drainStreamWithinBudget(decodedStream, maxBytes)
}

internal suspend fun drainStreamPrefix(stream: InputStream, maxBytes: Int): ByteArray {
    if (maxBytes <= 0) return ByteArray(0)
    val chunkSize = minOf(maxBytes, READ_BUFFER_CHARS)
    val out = ByteArrayOutputStream(chunkSize)
    val buf = ByteArray(chunkSize)
    stream.use { input ->
        while (out.size() < maxBytes) {
            currentCoroutineContext().ensureActive()
            val remaining = maxBytes - out.size()
            val read = input.read(buf, 0, minOf(buf.size, remaining))
            if (read == -1) break
            out.write(buf, 0, read)
        }
    }
    return out.toByteArray()
}

internal suspend fun drainStreamWithinBudget(stream: InputStream, maxBytes: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(READ_BUFFER_CHARS)
    stream.use { input ->
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buf)
            if (read == -1) break
            if (read > maxBytes - out.size()) {
                throw ResponseTooLargeException(maxBytes = maxBytes.toLong())
            }
            out.write(buf, 0, read)
        }
    }
    return out.toByteArray()
}

internal suspend fun handleStreamResponse(
    response: Response,
    request: HttpRequest,
    targetFile: File,
    maxBytes: Long,
): Boolean {
    val declaredLength = response.body.contentLength()
    val invalidImageType =
        request.requireImageContentType &&
            !isAllowedImageContentType(response.header(HEADER_CONTENT_TYPE))
    if (
        response.code !in HTTP_OK_START..HTTP_OK_END ||
            declaredLength > maxBytes ||
            invalidImageType
    ) {
        return false
    }
    return copyStreamToTargetFile(response.body.byteStream(), targetFile, maxBytes)
}

internal suspend fun copyStreamToTargetFile(
    input: InputStream,
    targetFile: File,
    maxBytes: Long,
): Boolean {
    val opened = openPartFileChannel(targetFile) ?: return false
    val (partFile, channel) = opened
    var committed = false
    try {
        val written = writeBoundedStreamToChannel(input, channel, maxBytes)
        channel.close()
        if (written != null && written in 1L..maxBytes) {
            moveFileAtomically(partFile, targetFile)
            committed = true
        }
    } catch (_: IOException) {
        currentCoroutineContext().ensureActive()
        committed = false
    } finally {
        runCatchingIgnoring { channel.close() }
        if (!committed) {
            runCatchingIgnoring { Files.deleteIfExists(partFile.toPath()) }
        }
    }
    return committed
}

internal suspend fun writeBoundedStreamToChannel(
    input: InputStream,
    channel: FileChannel,
    maxBytes: Long,
): Long? {
    var written = 0L
    val buffer = ByteArray(STREAM_COPY_BUFFER_BYTES)
    input.use { stream ->
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = stream.read(buffer)
            if (count == -1) break
            if (exceedsByteBudget(written, count.toLong(), maxBytes)) return null
            written += writeBufferFully(channel, ByteBuffer.wrap(buffer, 0, count))
        }
    }
    return written
}

private fun writeBufferFully(channel: FileChannel, bb: ByteBuffer): Long {
    var wrote = 0L
    while (bb.hasRemaining()) {
        wrote += channel.write(bb)
    }
    return wrote
}

internal fun buildRedirectedOkHttpRequest(
    currentRequest: Request,
    currentUrl: String,
    nextRawUrl: String,
    nextCanonicalUrl: String,
    statusCode: Int,
): Request {
    val switchToGet = shouldRewriteRedirectToGet(currentRequest.method, statusCode)
    if (!switchToGet && currentRequest.body?.isOneShot() == true) {
        throw IOException("Cannot replay one-shot request body across redirect")
    }
    val sameOrigin =
        isSameOriginHost(currentUrl, nextRawUrl) && isSameOriginHost(currentUrl, nextCanonicalUrl)
    val filteredHeaders = Headers.Builder()
    val originalHeaders = currentRequest.headers
    for (i in 0 until originalHeaders.size) {
        val name = originalHeaders.name(i)
        if (shouldRetainRedirectHeader(name, sameOrigin, dropPayloadHeaders = switchToGet)) {
            filteredHeaders.add(name, originalHeaders.value(i))
        }
    }
    return currentRequest
        .newBuilder()
        .url(parseValidatedHttpUrl(nextCanonicalUrl))
        .headers(filteredHeaders.build())
        .method(
            if (switchToGet) METHOD_GET else currentRequest.method,
            if (switchToGet) null else currentRequest.body,
        )
        .build()
}

internal fun parseValidatedHttpUrl(canonicalUrl: String): HttpUrl =
    canonicalUrl.toHttpUrlOrNull() ?: throw IOException("Malformed URL")

internal fun extractRedirectLocation(response: Response): String? =
    response.header(HEADER_LOCATION)?.trim()?.takeIf { it.isNotEmpty() }

internal fun flattenOkHttpHeaders(headers: Headers): Map<String, String> {
    val result = LinkedHashMap<String, String>(headers.size)
    for (i in 0 until headers.size) {
        result[headers.name(i)] = headers.value(i)
    }
    return result
}

internal fun resolveResponseByteBudget(
    request: HttpRequest,
    statusCode: Int,
    defaultTextMaxBytes: Int = DEFAULT_PUBLIC_TEXT_MAX_BYTES,
): Int {
    val isSuccess = statusCode in HTTP_OK_START..HTTP_OK_END
    val defaultBound =
        if (request.expectBinary && isSuccess) {
            MAX_MEDIA_BYTES
        } else {
            defaultTextMaxBytes
        }
    return request.maxResponseBytes?.coerceIn(1, defaultBound) ?: defaultBound
}

internal class BoundedInputStream(
    private val delegate: InputStream,
    private val maxBytes: Long,
) : InputStream() {
    private var bytesRead: Long = 0L

    override fun read(): Int {
        val next = delegate.read()
        if (next != -1) {
            bytesRead += 1L
            if (bytesRead > maxBytes) {
                throw ResponseTooLargeException(maxBytes = maxBytes)
            }
        }
        return next
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val count = delegate.read(b, off, len)
        if (count > 0) {
            bytesRead += count.toLong()
            if (bytesRead > maxBytes) {
                throw ResponseTooLargeException(maxBytes = maxBytes)
            }
        }
        return count
    }

    override fun available(): Int = delegate.available()

    override fun close() = delegate.close()
}

internal fun isGzipContentEncoding(headers: Map<String, String>): Boolean =
    headers.entries.any { (k, v) ->
        k.equals(HEADER_CONTENT_ENCODING, ignoreCase = true) &&
            (v.trim().equals(ENCODING_GZIP, ignoreCase = true) ||
                v.trim().equals(ENCODING_X_GZIP, ignoreCase = true))
    }

internal fun hasEmptyResponseBody(statusCode: Int, declaredLength: Long): Boolean =
    statusCode == HTTP_NO_CONTENT || statusCode == HTTP_NOT_MODIFIED || declaredLength == 0L

private val METHODS_REQUIRING_BODY = setOf("POST", "PUT", "PATCH", "PROPPATCH", "REPORT")
private const val HTTP_NO_CONTENT = 204
private const val HTTP_NOT_MODIFIED = 304
private const val ENCODING_GZIP = "gzip"
private const val ENCODING_X_GZIP = "x-gzip"
private const val ENCODING_IDENTITY = "identity"
private const val ASCII_CONTROL_MAX = '\u001F'
private const val ASCII_DELETE = '\u007F'
private const val MIN_BRACKETED_HOST_LENGTH = 2
internal const val MAX_PINNED_ADDRESS_ATTEMPTS = 4
private const val STREAM_COPY_BUFFER_BYTES = 16_384
internal const val DEFAULT_PUBLIC_TEXT_MAX_BYTES = 10 * 1024 * 1024
