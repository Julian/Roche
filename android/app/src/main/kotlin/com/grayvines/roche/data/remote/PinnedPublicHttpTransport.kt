package com.grayvines.roche.data.remote

import com.grayvines.roche.core.isPublicHost
import com.grayvines.roche.core.isPublicInetAddress
import com.grayvines.roche.core.moveFileAtomically
import com.grayvines.roche.core.runCatchingIgnoring
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.IDN
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Anti-DNS-rebinding SSRF [Dns] validator for untrusted public-internet requests.
 *
 * Resolves hostnames once per connection attempt, rejects any lookup whose host is non-public or
 * where ANY resolved address is private/loopback/link-local/CGNAT/Tailnet/special-purpose, and
 * returns only the validated public [InetAddress] list so OkHttp dials those exact IPs directly
 * with native TLS SNI and RFC 2818 hostname verification against the original hostname.
 */
internal class PublicPinnedDns(
    private val resolveAddresses: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    private val maxAddresses: Int = MAX_PINNED_ADDRESS_ATTEMPTS,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val asciiHost = normalizePublicDnsHost(hostname)
        val lookupHost = asciiHost.trim('[', ']')
        val resolved = runCatching {
            resolveAddresses(lookupHost)
        }
            .getOrElse { err ->
                throw UnknownHostException("Failed to resolve upstream host: $asciiHost").apply {
                    initCause(err)
                }
            }
        if (resolved.isEmpty() || resolved.any { !isPublicInetAddress(it) }) {
            throw UnknownHostException("Blocked private or local IP for upstream host: $asciiHost")
        }
        return resolved.take(maxAddresses)
    }
}

internal fun normalizePublicDnsHost(hostname: String): String {
    val trimmed = hostname.trim()
    val normalized =
        when {
            trimmed.isEmpty() || '%' in trimmed -> ""
            trimmed.startsWith("[") && trimmed.endsWith("]") -> trimmed.lowercase(Locale.ROOT)
            ':' in trimmed -> "[${trimmed.lowercase(Locale.ROOT)}]"
            else ->
                runCatching { IDN.toASCII(trimmed, IDN.ALLOW_UNASSIGNED).lowercase(Locale.ROOT) }
                    .getOrDefault("")
        }
    if (!isPublicHost(normalized)) {
        throw UnknownHostException("Blocked non-public upstream host: $hostname")
    }
    return normalized
}

internal fun validateAndUpgradePublicUrl(
    rawUrl: String,
    isCleartextPermitted: (String) -> Boolean,
): ValidatedHttpTarget =
    validatePublicHttpTarget(
        PublicUrlValidator.upgradePublicHttp(
            rawUrl = rawUrl,
            isCleartextPermitted = isCleartextPermitted,
        )
    )

internal val DEFAULT_PUBLIC_PINNED_DNS = PublicPinnedDns()

internal data class PublicHttpClientConfig(
    val dns: PublicPinnedDns? = null,
    val isCleartextPermitted: (String) -> Boolean = ::isCleartextAllowed,
    val connectTimeoutMs: Int = PUBLIC_CONNECT_TIMEOUT_MS,
    val readTimeoutMs: Int = PUBLIC_READ_TIMEOUT_MS,
    val maxRedirects: Int = MAX_REDIRECTS,
)

/**
 * Validates every initial request and redirect hop against public-URL SSRF rules, upgrades
 * cleartext HTTP to HTTPS when cleartext traffic is blocked, enforces [maxRedirects], strips
 * sensitive credentials on cross-origin or scheme-changing redirects, and rewrites 301/302/303
 * methods per RFC 9110.
 */
internal class PublicUrlRedirectInterceptor(
    private val maxRedirects: Int = MAX_REDIRECTS,
    private val isCleartextPermitted: (String) -> Boolean = ::isCleartextAllowed,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val initial = chain.request()
        val initialTarget =
            validateAndUpgradePublicUrl(initial.url.toString(), isCleartextPermitted)
        var currentUrl = initialTarget.canonicalUrl
        var currentRequest =
            initial
                .newBuilder()
                .url(parseValidatedHttpUrl(currentUrl))
                .removeHeader(HEADER_HOST)
                .build()

        for (hop in 0..maxRedirects) {
            val response = chain.proceed(currentRequest)
            if (response.code !in REDIRECT_STATUS_CODES) {
                return response
            }
            val (statusCode, location) =
                response.use { res ->
                    res.code to res.header(HEADER_LOCATION)?.trim()?.takeIf { it.isNotEmpty() }
                }
            val (nextRequest, nextUrl) =
                resolveNextRedirect(
                    currentRequest = currentRequest,
                    currentUrl = currentUrl,
                    statusCode = statusCode,
                    location = location,
                    hop = hop,
                )
            currentRequest = nextRequest
            currentUrl = nextUrl
        }
        throw IOException(TOO_MANY_REDIRECTS_MESSAGE)
    }

    private fun resolveNextRedirect(
        currentRequest: Request,
        currentUrl: String,
        statusCode: Int,
        location: String?,
        hop: Int,
    ): Pair<Request, String> {
        val errorMessage =
            when {
                location == null -> REDIRECT_MISSING_LOCATION_MESSAGE
                hop >= maxRedirects -> TOO_MANY_REDIRECTS_MESSAGE
                else -> null
            }
        if (errorMessage != null) {
            throw IOException(errorMessage)
        }
        val nextRaw =
            resolveRedirectUrl(currentUrl, checkNotNull(location))
                ?: throw IOException(INVALID_REDIRECT_TARGET_MESSAGE)
        val nextTarget = validateAndUpgradePublicUrl(nextRaw, isCleartextPermitted)
        val nextRequest =
            buildRedirectedOkHttpRequest(
                currentRequest = currentRequest,
                currentUrl = currentUrl,
                nextRawUrl = nextRaw,
                nextCanonicalUrl = nextTarget.canonicalUrl,
                statusCode = statusCode,
            )
        return nextRequest to nextTarget.canonicalUrl
    }
}

internal fun createPublicOkHttpClient(
    baseClient: OkHttpClient? = null,
    config: PublicHttpClientConfig = PublicHttpClientConfig(),
): OkHttpClient {
    val effectiveDns =
        config.dns ?: baseClient?.dns as? PublicPinnedDns ?: DEFAULT_PUBLIC_PINNED_DNS
    val builder = baseClient?.newBuilder() ?: OkHttpClient.Builder()
    val existingInterceptors =
        builder.interceptors().filterNot { it is PublicUrlRedirectInterceptor }
    builder.interceptors().clear()
    builder.networkInterceptors().clear()
    builder.addInterceptor(
        PublicUrlRedirectInterceptor(
            maxRedirects = config.maxRedirects,
            isCleartextPermitted = config.isCleartextPermitted,
        )
    )
    existingInterceptors.forEach(builder::addInterceptor)
    return builder
        .proxy(Proxy.NO_PROXY)
        .dns(effectiveDns)
        .cookieJar(CookieJar.NO_COOKIES)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE)
        .cache(null)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(config.connectTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
        .readTimeout(config.readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
        .writeTimeout(config.readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
        .build()
}

internal class PinnedPublicHttpTransport(
    client: OkHttpClient? = null,
    maxRedirects: Int = MAX_REDIRECTS,
    private val isCleartextPermitted: (String) -> Boolean = ::isCleartextAllowed,
    streamReadTimeoutMs: Int = PUBLIC_STREAM_READ_TIMEOUT_MS,
) : HttpTransport {
    internal val executeClient: OkHttpClient =
        createPublicOkHttpClient(
            baseClient = client,
            config =
                PublicHttpClientConfig(
                    isCleartextPermitted = isCleartextPermitted,
                    maxRedirects = maxRedirects,
                ),
        )

    private val streamClient: OkHttpClient =
        executeClient
            .newBuilder()
            .readTimeout(streamReadTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .build()

    override suspend fun execute(request: HttpRequest): HttpResponse =
        withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            val okRequest = buildOkHttpRequest(request)
            executeCancellably(executeClient.newCall(okRequest)) { response ->
                val statusCode = response.code
                val headers = flattenOkHttpHeaders(response.headers)
                val bytes = readBoundedResponseBytes(response, request, statusCode, headers)
                val isSuccess = statusCode in HTTP_OK_START..HTTP_OK_END
                val text =
                    if (request.expectBinary && isSuccess) "" else bytes.toString(Charsets.UTF_8)
                HttpResponse(
                    statusCode = statusCode,
                    body = text,
                    headers = headers,
                    bodyBytes = bytes.takeIf { request.expectBinary },
                )
            }
        }

    override suspend fun streamToFile(
        request: HttpRequest,
        targetFile: File,
        maxBytes: Long,
    ): Boolean =
        if (maxBytes <= 0L) {
            false
        } else {
            withContext(Dispatchers.IO) { streamValidatedRequest(request, targetFile, maxBytes) }
        }

    private suspend fun streamValidatedRequest(
        request: HttpRequest,
        targetFile: File,
        maxBytes: Long,
    ): Boolean {
        currentCoroutineContext().ensureActive()
        return try {
            val okRequest = buildOkHttpRequest(request.copy(expectBinary = true))
            executeCancellably(streamClient.newCall(okRequest)) { res ->
                handleStreamResponse(res, request, targetFile, maxBytes)
            }
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            false
        }
    }

    private suspend fun handleStreamResponse(
        response: Response,
        request: HttpRequest,
        targetFile: File,
        maxBytes: Long,
    ): Boolean {
        val declaredLength = response.body.contentLength()
        val invalidImageType =
            request.requireImageContentType &&
                !isAllowedImageContentType(response.header(HEADER_CONTENT_TYPE_LOCAL))
        if (
            response.code !in HTTP_OK_START..HTTP_OK_END ||
                declaredLength > maxBytes ||
                invalidImageType
        ) {
            return false
        }
        return copyStreamToTargetFile(response.body.byteStream(), targetFile, maxBytes)
    }

    private fun buildOkHttpRequest(request: HttpRequest): Request {
        val validated = validateAndUpgradePublicUrl(request.url, isCleartextPermitted)
        val builder = Request.Builder().url(parseValidatedHttpUrl(validated.canonicalUrl))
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

    private fun buildOkHttpRequestBody(
        request: HttpRequest,
        builder: Request.Builder,
    ): RequestBody? {
        val rawBody = request.body
        if (rawBody != null) {
            val hasContentType =
                request.headers.keys.any { it.equals(HEADER_CONTENT_TYPE_LOCAL, ignoreCase = true) }
            if (!hasContentType) {
                builder.header(HEADER_CONTENT_TYPE_LOCAL, CONTENT_TYPE_JSON_LOCAL)
            }
            return rawBody.toByteArray(Charsets.UTF_8).toRequestBody(contentType = null)
        }
        return if (request.method.uppercase(Locale.ROOT) in METHODS_REQUIRING_BODY) {
            ByteArray(0).toRequestBody(contentType = null)
        } else {
            null
        }
    }

    private suspend fun readBoundedResponseBytes(
        response: Response,
        request: HttpRequest,
        statusCode: Int,
        headers: Map<String, String>,
    ): ByteArray {
        val maxBytes = resolveResponseByteBudget(request, statusCode)
        val isGzipped = !request.expectBinary && isGzipContentEncoding(headers)
        val declaredLength = response.body.contentLength()
        if (hasEmptyResponseBody(statusCode, declaredLength)) {
            return ByteArray(0)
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

    private suspend fun drainStreamWithinBudget(stream: InputStream, maxBytes: Int): ByteArray {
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

    private suspend fun copyStreamToTargetFile(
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

    private suspend fun writeBoundedStreamToChannel(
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
        if (
            !name.equals(HEADER_HOST, ignoreCase = true) &&
                shouldRetainRedirectHeader(name, sameOrigin, dropPayloadHeaders = switchToGet)
        ) {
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

internal fun flattenOkHttpHeaders(headers: Headers): Map<String, String> {
    val result = LinkedHashMap<String, String>(headers.size)
    for (i in 0 until headers.size) {
        result[headers.name(i)] = headers.value(i)
    }
    return result
}

internal fun resolveResponseByteBudget(request: HttpRequest, statusCode: Int): Int {
    val isSuccess = statusCode in HTTP_OK_START..HTTP_OK_END
    val defaultBound =
        if (request.expectBinary && isSuccess) {
            MAX_MEDIA_BYTES
        } else {
            DEFAULT_PUBLIC_TEXT_MAX_BYTES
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
private const val METHOD_GET = "GET"
private const val HTTP_NO_CONTENT = 204
private const val HTTP_NOT_MODIFIED = 304
private const val HEADER_HOST = "Host"
private const val HEADER_LOCATION = "Location"
private const val HEADER_ACCEPT_ENCODING = "Accept-Encoding"
private const val HEADER_CONTENT_ENCODING = "Content-Encoding"
private const val HEADER_CONTENT_TYPE_LOCAL = "Content-Type"
private const val CONTENT_TYPE_JSON_LOCAL = "application/json"
private const val ENCODING_GZIP = "gzip"
private const val ENCODING_X_GZIP = "x-gzip"
private const val ENCODING_IDENTITY = "identity"
private const val TOO_MANY_REDIRECTS_MESSAGE = "Too many redirects"
private const val INVALID_REDIRECT_TARGET_MESSAGE = "Invalid redirect target"
internal const val MAX_PINNED_ADDRESS_ATTEMPTS = 4
private const val STREAM_COPY_BUFFER_BYTES = 16_384
private const val PUBLIC_CONNECT_TIMEOUT_MS = 10_000
private const val PUBLIC_READ_TIMEOUT_MS = 15_000
private const val PUBLIC_STREAM_READ_TIMEOUT_MS = 60_000
internal const val DEFAULT_PUBLIC_TEXT_MAX_BYTES = 10 * 1024 * 1024
