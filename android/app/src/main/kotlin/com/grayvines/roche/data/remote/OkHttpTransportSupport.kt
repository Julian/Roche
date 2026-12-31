package com.grayvines.roche.data.remote

import com.grayvines.roche.core.moveFileAtomically
import com.grayvines.roche.core.runCatchingIgnoring
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStreamWriter
import java.net.IDN
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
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
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import uniffi.roche_core_ffi.FfiHttpBodyException
import uniffi.roche_core_ffi.httpDecodeTextBody
import uniffi.roche_core_ffi.httpDecodeTextBytes
import uniffi.roche_core_ffi.httpDecodeTextPrefix

internal fun buildHardenedOkHttpClient(
    baseClient: OkHttpClient?,
    dns: Dns,
    connectTimeoutMs: Long,
    readTimeoutMs: Long,
    leadingInterceptor: Interceptor? = null,
): OkHttpClient {
    val builder = baseClient?.newBuilder() ?: OkHttpClient.Builder()
    val existingInterceptors =
        builder.interceptors().filterNot { it is PublicUrlRedirectInterceptor }
    builder.interceptors().clear()
    builder.networkInterceptors().clear()
    if (leadingInterceptor != null) {
        builder.addInterceptor(leadingInterceptor)
    }
    existingInterceptors.forEach(builder::addInterceptor)
    return builder
        .applyHardenedTransportDefaults(
            dns = dns,
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
        )
        .build()
}

internal fun resolveNextRedirectLocation(
    currentUrl: String,
    location: String?,
    hop: Int,
    maxRedirects: Int,
): String {
    val errorMessage =
        when {
            location == null -> REDIRECT_MISSING_LOCATION_MESSAGE
            hop >= maxRedirects -> TOO_MANY_REDIRECTS_MESSAGE
            else -> null
        }
    if (errorMessage != null) {
        throw IOException(errorMessage)
    }
    return resolveRedirectUrl(currentUrl, checkNotNull(location))
        ?: throw IOException(INVALID_REDIRECT_TARGET_MESSAGE)
}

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
            runCatching {
                    IDN.toASCII(trimmed, IDN.ALLOW_UNASSIGNED or IDN.USE_STD3_ASCII_RULES)
                        .lowercase(Locale.ROOT)
                }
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
    val isValidLiteral =
        inner.isNotEmpty() && inner.count { it == ':' } >= 2 && inner.all(::isIpv6LiteralChar)
    return if (isValidLiteral) trimmed.lowercase(Locale.ROOT) else ""
}

private fun normalizeRawIpv6Host(trimmed: String): String =
    if (trimmed.count { it == ':' } >= 2 && trimmed.all(::isIpv6LiteralChar)) {
        "[${trimmed.lowercase(Locale.ROOT)}]"
    } else {
        ""
    }

internal fun buildOkHttpRequest(
    request: HttpRequest,
    canonicalUrl: String,
    customBody: RequestBody? = null,
): Request {
    val builder = Request.Builder().url(parseValidatedHttpUrl(canonicalUrl))
    val hasAcceptEncoding =
        request.headers.keys.any { it.equals(HEADER_ACCEPT_ENCODING, ignoreCase = true) }
    if (!hasAcceptEncoding) {
        val encoding =
            if (request.expectBinary || request.truncateToMaxResponseBytes) {
                ENCODING_IDENTITY
            } else {
                ACCEPT_ENCODING_TEXT
            }
        builder.header(HEADER_ACCEPT_ENCODING, encoding)
    }
    request.headers.forEach { (key, value) ->
        if (!key.equals(HEADER_HOST, ignoreCase = true)) {
            builder.header(key, value)
        }
    }
    val requestBody = buildOkHttpRequestBody(request, builder, customBody)
    return builder.method(request.method, requestBody).build()
}

internal fun buildOkHttpRequestBody(
    request: HttpRequest,
    builder: Request.Builder,
    customBody: RequestBody? = null,
): RequestBody? {
    val existingContentType =
        request.headers.entries
            .firstOrNull { (key, _) -> key.equals(HEADER_CONTENT_TYPE, ignoreCase = true) }
            ?.value
    val rawBody = request.body
    return when {
        customBody != null ->
            applyCustomRequestBody(request, builder, existingContentType, customBody)
        rawBody != null -> applyStringRequestBody(request, builder, existingContentType, rawBody)
        request.method.uppercase(Locale.ROOT) in METHODS_REQUIRING_BODY ->
            ByteArray(0).toRequestBody(contentType = null)
        else -> null
    }
}

private fun applyCustomRequestBody(
    request: HttpRequest,
    builder: Request.Builder,
    existingContentType: String?,
    customBody: RequestBody,
): RequestBody {
    if (existingContentType == null) {
        builder.header(HEADER_CONTENT_TYPE, CONTENT_TYPE_JSON)
    }
    if (request.compressBodyGzip) {
        builder.removeHeader(HEADER_CONTENT_LENGTH)
        builder.header(HEADER_CONTENT_ENCODING, ENCODING_GZIP)
    }
    return customBody
}

private fun applyStringRequestBody(
    request: HttpRequest,
    builder: Request.Builder,
    existingContentType: String?,
    rawBody: String,
): RequestBody {
    if (existingContentType == null) {
        builder.header(HEADER_CONTENT_TYPE, CONTENT_TYPE_JSON)
    }
    return if (request.compressBodyGzip) {
        builder.removeHeader(HEADER_CONTENT_LENGTH)
        builder.header(HEADER_CONTENT_ENCODING, ENCODING_GZIP)
        val mediaType = existingContentType?.toMediaTypeOrNull() ?: JSON_MEDIA_TYPE
        gzipCompressString(rawBody).toRequestBody(mediaType)
    } else {
        rawBody.toByteArray(Charsets.UTF_8).toRequestBody(contentType = null)
    }
}

internal fun gzipCompressString(rawBody: String): PreparedStreamingBody {
    val initialCapacity =
        (rawBody.length / GZIP_INITIAL_BUFFER_DIVISOR).coerceAtLeast(GZIP_MIN_BUFFER_BYTES)
    val out = ExposedByteArrayOutputStream(initialCapacity)
    OutputStreamWriter(GZIPOutputStream(out), Charsets.UTF_8).use { writer ->
        writer.write(rawBody)
    }
    return PreparedStreamingBody(
        bytes = out.backingArray(),
        byteCount = out.size(),
        isGzipped = true,
    )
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
    maxTextBytesCap: Int = defaultTextMaxBytes,
): HttpResponse {
    val statusCode = response.code
    val permanentRedirectUrl =
        response.header(INTERNAL_PERMANENT_REDIRECT_HEADER)?.trim()?.takeIf { it.isNotEmpty() }
    val headers = flattenOkHttpHeaders(response.headers)
    val finalUrl = response.request.url.toString()
    val isSuccess = statusCode in HTTP_OK_START..HTTP_OK_END
    val contentType = response.header(HEADER_CONTENT_TYPE)
    if (request.htmlHeadPrefixOnly && isSuccess && !isAllowedHtmlHeadContentType(contentType)) {
        return HttpResponse(
            statusCode = statusCode,
            body = "",
            headers = headers,
            finalUrl = finalUrl,
            permanentRedirectUrl = permanentRedirectUrl,
        )
    }
    val maxBytes =
        resolveResponseByteBudget(
            request = request,
            statusCode = statusCode,
            defaultTextMaxBytes = defaultTextMaxBytes,
            maxTextBytesCap = maxTextBytesCap,
        )
    val contentEncoding = extractContentEncoding(response)
    val wireBytes =
        readBoundedWireBytes(
            response = response,
            request = request,
            statusCode = statusCode,
            maxBytes = maxBytes,
            contentEncoding = contentEncoding,
            contentType = contentType,
        )
    val text =
        resolveResponseBodyText(
            wireBytes = wireBytes,
            isBinaryRequest = request.expectBinary,
            isBinarySuccess = request.expectBinary && isSuccess,
            isTruncatedSuccess = request.truncateToMaxResponseBytes && isSuccess,
            contentEncoding = contentEncoding,
            contentType = contentType,
            maxBytes = maxBytes,
        )
    return HttpResponse(
        statusCode = statusCode,
        body = text,
        headers = headers,
        bodyBytes = wireBytes.takeIf { request.expectBinary },
        finalUrl = finalUrl,
        permanentRedirectUrl = permanentRedirectUrl,
    )
}

private fun resolveResponseBodyText(
    wireBytes: ByteArray,
    isBinaryRequest: Boolean,
    isBinarySuccess: Boolean,
    isTruncatedSuccess: Boolean,
    contentEncoding: String?,
    contentType: String?,
    maxBytes: Int,
): String =
    when {
        wireBytes.isEmpty() || isBinarySuccess -> ""
        isTruncatedSuccess ->
            if (isIdentityOnlyContentEncoding(contentEncoding)) {
                decodeTruncatedIdentityText(wireBytes, contentType, maxBytes)
            } else {
                decodeBoundedTextPrefix(wireBytes, contentEncoding, contentType, maxBytes)
            }
        isBinaryRequest -> decodeBinaryErrorText(wireBytes, contentEncoding, contentType, maxBytes)
        isIdentityOnlyContentEncoding(contentEncoding) ->
            decodeTextFastOrFfi(wireBytes, contentType)
        else -> decodeBoundedTextBody(wireBytes, contentEncoding, contentType, maxBytes)
    }

private fun decodeBinaryErrorText(
    wireBytes: ByteArray,
    contentEncoding: String?,
    contentType: String?,
    maxBytes: Int,
): String {
    if (isIdentityOnlyContentEncoding(contentEncoding)) {
        return decodeTextFastOrFfi(wireBytes, contentType)
    }
    return try {
        decodeBoundedTextBody(wireBytes, contentEncoding, contentType, maxBytes)
    } catch (err: IOException) {
        if (err is ResponseTooLargeException) throw err
        decodeTextFastOrFfi(wireBytes, contentType)
    }
}

private suspend fun readBoundedWireBytes(
    response: Response,
    request: HttpRequest,
    statusCode: Int,
    maxBytes: Int,
    contentEncoding: String?,
    contentType: String?,
): ByteArray {
    val declaredLength = response.body.contentLength()
    val isSuccess = statusCode in HTTP_OK_START..HTTP_OK_END
    return when {
        hasEmptyResponseBody(statusCode, declaredLength) -> {
            ByteArray(0)
        }
        request.htmlHeadPrefixOnly && isSuccess -> {
            val isIdentity = isIdentityOnlyContentEncoding(contentEncoding)
            drainHtmlHeadPrefix(
                stream = response.body.byteStream(),
                maxBytes = maxBytes,
                stopAtHeadEnd = isIdentity,
                rejectBinaryPrefix = isIdentity && contentType.isNullOrBlank(),
            ) ?: ByteArray(0)
        }
        request.truncateToMaxResponseBytes && isSuccess -> {
            drainStreamPrefix(response.body.byteStream(), maxBytes)
        }
        declaredLength > maxBytes.toLong() -> {
            throw ResponseTooLargeException(maxBytes = maxBytes.toLong())
        }
        else -> {
            drainStreamWithinBudget(
                stream = BoundedInputStream(response.body.byteStream(), maxBytes.toLong()),
                maxBytes = maxBytes,
                declaredLength = declaredLength,
            )
        }
    }
}

internal fun extractContentEncoding(response: Response): String? =
    response
        .headers(HEADER_CONTENT_ENCODING)
        .mapNotNull { value -> value.trim().takeIf(String::isNotEmpty) }
        .takeIf(List<String>::isNotEmpty)
        ?.joinToString(", ")

internal fun isIdentityOnlyContentEncoding(contentEncoding: String?): Boolean {
    if (contentEncoding == null) return true
    return contentEncoding.split(',').map(String::trim).all { token ->
        token.isEmpty() || token.equals(ENCODING_IDENTITY, ignoreCase = true)
    }
}

internal fun canDecodeDirectlyAsUtf8(wireBytes: ByteArray, contentType: String?): Boolean {
    if (hasBomOrUtf16NullPattern(wireBytes) || hasNonUtf8DeclaredCharset(contentType)) {
        return false
    }
    val hasMoreBytes = wireBytes.size > CHARSET_SNIFF_BYTES
    val essence = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
    return when {
        isDirectUtf8MimeEssence(essence) -> true
        isNonXhtmlXmlMimeEssence(essence) ->
            isFastPathXmlPrologSafe(asciiPrefix(wireBytes), hasMoreBytes)
        else -> isFastPathGenericTextSafe(asciiPrefix(wireBytes), hasMoreBytes)
    }
}

private fun decodeTruncatedIdentityText(
    wireBytes: ByteArray,
    contentType: String?,
    maxBytes: Int,
): String =
    if (canDecodeDirectlyAsUtf8(wireBytes, contentType)) {
        tryDecodeStrictUtf8(wireBytes)
            ?: decodeBoundedTextPrefix(wireBytes, null, contentType, maxBytes)
    } else {
        decodeBoundedTextPrefix(wireBytes, null, contentType, maxBytes)
    }

private fun decodeTextFastOrFfi(wireBytes: ByteArray, contentType: String?): String =
    if (canDecodeDirectlyAsUtf8(wireBytes, contentType)) {
        tryDecodeStrictUtf8(wireBytes) ?: httpDecodeTextBytes(wireBytes, contentType)
    } else {
        httpDecodeTextBytes(wireBytes, contentType)
    }

private fun tryDecodeStrictUtf8(bytes: ByteArray): String? =
    try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }

private fun hasBomOrUtf16NullPattern(bytes: ByteArray): Boolean =
    hasLeadingBom(bytes) || hasUtf16NulPattern(bytes)

private fun hasLeadingBom(bytes: ByteArray): Boolean =
    startsWithBytes(bytes, TRANSPORT_UTF8_BOM_BYTES) ||
        startsWithBytes(bytes, UTF16_LE_BOM_BYTES) ||
        startsWithBytes(bytes, UTF16_BE_BOM_BYTES)

private fun startsWithBytes(bytes: ByteArray, prefix: ByteArray): Boolean =
    bytes.size >= prefix.size && prefix.indices.all { index -> bytes[index] == prefix[index] }

private fun hasUtf16NulPattern(bytes: ByteArray): Boolean {
    if (bytes.size < UTF16_HEURISTIC_LENGTH) return false
    val isLePrefix = bytes[0] != ZERO_BYTE && bytes[1] == ZERO_BYTE
    val isLe = isLePrefix && bytes[2] != ZERO_BYTE && bytes[UTF16_FOURTH_BYTE_INDEX] == ZERO_BYTE
    val isBePrefix = bytes[0] == ZERO_BYTE && bytes[1] != ZERO_BYTE
    val isBe = isBePrefix && bytes[2] == ZERO_BYTE && bytes[UTF16_FOURTH_BYTE_INDEX] != ZERO_BYTE
    return isLe || isBe
}

internal fun hasNonUtf8DeclaredCharset(contentType: String?): Boolean {
    if (contentType == null || !contentType.contains(PARAM_CHARSET, ignoreCase = true)) {
        return false
    }
    return CHARSET_PARAM_REGEX.findAll(contentType).any { match ->
        val label = match.groupValues.drop(1).firstOrNull(String::isNotEmpty)?.trim().orEmpty()
        label.isNotEmpty() && !isUtf8CharsetLabel(label)
    }
}

private fun isUtf8CharsetLabel(label: String): Boolean =
    label.equals(CHARSET_UTF8_DASH, ignoreCase = true) ||
        label.equals(CHARSET_UTF8_COMPACT, ignoreCase = true)

private fun isDirectUtf8MimeEssence(essence: String): Boolean =
    essence in DIRECT_UTF8_MIME_TYPES || essence.endsWith(MIME_SUFFIX_JSON)

private fun isNonXhtmlXmlMimeEssence(essence: String): Boolean =
    essence != CONTENT_TYPE_XHTML &&
        (essence in XML_MIME_TYPES || essence.endsWith(MIME_SUFFIX_XML))

private fun isFastPathXmlPrologSafe(head: String, hasMoreBytes: Boolean): Boolean {
    val trimmed = head.trimStart()
    if (trimmed.isEmpty() && hasMoreBytes) return false
    val prologEnd = trimmed.indexOf(XML_PROLOG_CLOSE)
    return when {
        !startsWithXmlDecl(trimmed) -> true
        trimmed.length != head.length || prologEnd < 0 -> false
        else ->
            isXmlPrologEncodingUtf8OrAbsent(trimmed.substring(XML_DECL_PREFIX.length, prologEnd))
    }
}

private fun isXmlPrologEncodingUtf8OrAbsent(prologBody: String): Boolean {
    if (!prologBody.contains(ATTR_ENCODING, ignoreCase = true)) return true
    val declared =
        XML_PROLOG_ENCODING_REGEX.find(prologBody)
            ?.groupValues
            ?.drop(1)
            ?.firstOrNull(String::isNotEmpty)
            ?.trim()
            .orEmpty()
    return declared.isNotEmpty() && isUtf8CharsetLabel(declared)
}

private fun isFastPathGenericTextSafe(head: String, hasMoreBytes: Boolean): Boolean {
    val trimmed = head.trimStart()
    if (trimmed.isEmpty() && hasMoreBytes) return false
    return !head.contains(HTML_META_PREFIX, ignoreCase = true) && !startsWithXmlDecl(trimmed)
}

private fun startsWithXmlDecl(text: String): Boolean =
    text.length > XML_DECL_PREFIX.length &&
        text.startsWith(XML_DECL_PREFIX) &&
        text[XML_DECL_PREFIX.length] in ASCII_WHITESPACE_CHARS

private fun asciiPrefix(bytes: ByteArray): String {
    val len = minOf(bytes.size, CHARSET_SNIFF_BYTES)
    val chars = CharArray(len)
    for (i in 0 until len) {
        val value = bytes[i].toInt() and BYTE_MASK
        chars[i] = if (value < ASCII_LIMIT) Char(value) else ' '
    }
    return String(chars)
}

private fun decodeBoundedTextBody(
    wireBytes: ByteArray,
    contentEncoding: String?,
    contentType: String?,
    maxBytes: Int,
): String =
    try {
        httpDecodeTextBody(
            wireBytes = wireBytes,
            contentEncoding = contentEncoding,
            contentType = contentType,
            maxBytes = maxBytes.coerceAtLeast(0).toULong(),
        )
    } catch (err: FfiHttpBodyException) {
        throw mapFfiHttpBodyException(err, maxBytes)
    }

private fun decodeBoundedTextPrefix(
    wireBytes: ByteArray,
    contentEncoding: String?,
    contentType: String?,
    maxBytes: Int,
): String =
    try {
        httpDecodeTextPrefix(
            wireBytes = wireBytes,
            contentEncoding = contentEncoding,
            contentType = contentType,
            maxBytes = maxBytes.coerceAtLeast(0).toULong(),
        )
    } catch (err: FfiHttpBodyException) {
        throw mapFfiHttpBodyException(err, maxBytes)
    }

private fun mapFfiHttpBodyException(err: FfiHttpBodyException, maxBytes: Int): IOException =
    when (err) {
        is FfiHttpBodyException.ResponseTooLarge ->
            ResponseTooLargeException(maxBytes = maxBytes.toLong()).apply { initCause(err) }
        is FfiHttpBodyException.UnsupportedEncoding ->
            IOException("Unsupported Content-Encoding: ${err.encoding}", err)
        is FfiHttpBodyException.InvalidCompressedStream -> IOException(err.reason, err)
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

internal suspend fun drainStreamWithinBudget(
    stream: InputStream,
    maxBytes: Int,
    declaredLength: Long = -1L,
): ByteArray {
    val out = ByteArrayOutputStream(computeInitialStreamBufferSize(maxBytes, declaredLength))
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

internal fun computeInitialStreamBufferSize(maxBytes: Int, declaredLength: Long): Int {
    val cappedMax =
        minOf(maxBytes, MAX_INITIAL_PREALLOC_BYTES).coerceAtLeast(MIN_DRAIN_BUFFER_BYTES)
    return if (declaredLength > 0L) {
        declaredLength.coerceIn(MIN_DRAIN_BUFFER_BYTES.toLong(), cappedMax.toLong()).toInt()
    } else {
        minOf(READ_BUFFER_CHARS, cappedMax)
    }
}

internal suspend fun handleStreamResponse(
    response: Response,
    request: HttpRequest,
    targetFile: File,
    maxBytes: Long,
): Boolean =
    handleStreamResponseDetailed(
        response = response,
        request = request,
        targetFile = targetFile,
        maxBytes = maxBytes,
    ) is
        StreamToFileResult.Success

internal suspend fun handleStreamResponseDetailed(
    response: Response,
    request: HttpRequest,
    targetFile: File,
    maxBytes: Long,
    onProgress: StreamProgressListener? = null,
): StreamToFileResult {
    val declaredLength = response.body.contentLength()
    val rejected = validateStreamResponseHeaders(response, request, declaredLength, maxBytes)
    return rejected
        ?: copyStreamToTargetFileDetailed(
            input = response.body.byteStream(),
            targetFile = targetFile,
            maxBytes = maxBytes,
            totalBytes = declaredLength.takeIf { it > 0L },
            onProgress = onProgress,
        )
}

private fun validateStreamResponseHeaders(
    response: Response,
    request: HttpRequest,
    declaredLength: Long,
    maxBytes: Long,
): StreamToFileResult.Failure? {
    val hasRangeHeader = request.headers.keys.any { it.equals(HEADER_RANGE, ignoreCase = true) }
    val statusOk =
        response.code == HTTP_OK_START || hasRangeHeader && response.code == HTTP_PARTIAL_CONTENT
    val contentType = response.header(HEADER_CONTENT_TYPE)
    val contentEncoding = extractContentEncoding(response)
    return when {
        !statusOk ->
            StreamToFileResult.Failure(
                reason = StreamFailureReason.HTTP_ERROR,
                httpStatusCode = response.code,
            )
        declaredLength == 0L -> StreamToFileResult.Failure(StreamFailureReason.EMPTY_RESPONSE)
        declaredLength > maxBytes ->
            StreamToFileResult.Failure(
                reason = StreamFailureReason.FILE_TOO_LARGE,
                detail = "Declared size $declaredLength exceeds $maxBytes",
            )
        !isIdentityOnlyContentEncoding(contentEncoding) ->
            StreamToFileResult.Failure(
                reason = StreamFailureReason.INVALID_CONTENT_TYPE,
                detail = "Unexpected Content-Encoding: $contentEncoding",
            )
        request.requireImageContentType && !isAllowedImageContentType(contentType) ->
            StreamToFileResult.Failure(
                reason = StreamFailureReason.INVALID_CONTENT_TYPE,
                detail = contentType,
            )
        request.rejectMarkupContentType && isDisallowedAudioOrBinaryContentType(contentType) ->
            StreamToFileResult.Failure(
                reason = StreamFailureReason.INVALID_CONTENT_TYPE,
                detail = contentType,
            )
        else -> null
    }
}

internal fun isDisallowedAudioOrBinaryContentType(rawHeader: String?): Boolean {
    val mime = rawHeader?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (mime.isEmpty()) return false
    return mime in DISALLOWED_BINARY_CONTENT_TYPES ||
        mime.startsWith("text/") ||
        mime.startsWith("image/") ||
        mime.endsWith("+xml") ||
        mime.endsWith("+json")
}

internal suspend fun copyStreamToTargetFile(
    input: InputStream,
    targetFile: File,
    maxBytes: Long,
): Boolean =
    copyStreamToTargetFileDetailed(
        input = input,
        targetFile = targetFile,
        maxBytes = maxBytes,
    ) is
        StreamToFileResult.Success

internal suspend fun copyStreamToTargetFileDetailed(
    input: InputStream,
    targetFile: File,
    maxBytes: Long,
    totalBytes: Long? = null,
    onProgress: StreamProgressListener? = null,
): StreamToFileResult {
    val opened =
        openPartFileChannel(targetFile)
            ?: return StreamToFileResult.Failure(
                reason = StreamFailureReason.STORAGE_ERROR,
                detail = "Could not create staging file",
            )
    val (partFile, channel) = opened
    var committed = false
    try {
        onProgress?.onProgress(0L, totalBytes)
        val written =
            writeBoundedStreamToChannel(
                input = input,
                channel = channel,
                maxBytes = maxBytes,
                totalBytes = totalBytes,
                onProgress = onProgress,
            )
        closeChannelForStorage(channel)
        return commitStreamedPartFile(
            partFile = partFile,
            targetFile = targetFile,
            written = written,
            maxBytes = maxBytes,
            onCommitted = { committed = true },
        )
    } catch (err: IOException) {
        currentCoroutineContext().ensureActive()
        return classifyStreamIoException(err)
    } finally {
        runCatchingIgnoring { channel.close() }
        if (!committed) {
            runCatchingIgnoring { Files.deleteIfExists(partFile.toPath()) }
        }
    }
}

private class LocalStorageWriteException(cause: IOException) :
    IOException(cause.message ?: "Local storage write failed", cause)

private fun closeChannelForStorage(channel: FileChannel) {
    try {
        channel.close()
    } catch (err: IOException) {
        throw LocalStorageWriteException(err)
    }
}

private fun commitStreamedPartFile(
    partFile: File,
    targetFile: File,
    written: Long?,
    maxBytes: Long,
    onCommitted: () -> Unit,
): StreamToFileResult =
    when {
        written == null -> StreamToFileResult.Failure(StreamFailureReason.FILE_TOO_LARGE)
        written !in 1L..maxBytes -> StreamToFileResult.Failure(StreamFailureReason.EMPTY_RESPONSE)
        else -> moveStagedFileToTarget(partFile, targetFile, written, onCommitted)
    }

private fun moveStagedFileToTarget(
    partFile: File,
    targetFile: File,
    written: Long,
    onCommitted: () -> Unit,
): StreamToFileResult = runCatching {
    moveFileAtomically(partFile, targetFile)
}
    .fold(
        onSuccess = {
            onCommitted()
            StreamToFileResult.Success(written)
        },
        onFailure = { err ->
            StreamToFileResult.Failure(
                reason = StreamFailureReason.STORAGE_ERROR,
                detail = err.message,
            )
        },
    )

internal suspend fun writeBoundedStreamToChannel(
    input: InputStream,
    channel: FileChannel,
    maxBytes: Long,
    totalBytes: Long? = null,
    onProgress: StreamProgressListener? = null,
): Long? {
    var written = 0L
    val progressThrottle = onProgress?.let { StreamProgressThrottle(it, totalBytes) }
    val buffer = ByteArray(STREAM_COPY_BUFFER_BYTES)
    input.use { stream ->
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = stream.read(buffer)
            if (count == -1) break
            if (exceedsByteBudget(written, count.toLong(), maxBytes)) return null
            written += writeBufferFullyForStorage(channel, ByteBuffer.wrap(buffer, 0, count))
            progressThrottle?.maybeReport(written)
        }
    }
    progressThrottle?.reportFinal(written)
    return written
}

private fun writeBufferFullyForStorage(channel: FileChannel, bb: ByteBuffer): Long =
    try {
        writeBufferFully(channel, bb)
    } catch (err: IOException) {
        throw LocalStorageWriteException(err)
    }

internal class StreamProgressThrottle(
    private val listener: StreamProgressListener,
    private val totalBytes: Long?,
    private val nanoClock: () -> Long = System::nanoTime,
) {
    private var lastReportedBytes: Long = 0L
    private var lastReportedNs: Long = 0L

    fun maybeReport(written: Long) {
        if (written <= lastReportedBytes) return
        val nowNs = nanoClock()
        val isFirstBytes = lastReportedBytes == 0L
        val elapsedEnough = nowNs - lastReportedNs >= STREAM_PROGRESS_INTERVAL_NS
        if (isFirstBytes || elapsedEnough) {
            lastReportedBytes = written
            lastReportedNs = nowNs
            listener.onProgress(written, totalBytes)
        }
    }

    fun reportFinal(written: Long) {
        if (written != lastReportedBytes) {
            lastReportedBytes = written
            listener.onProgress(written, totalBytes)
        }
    }
}

internal fun classifyStreamIoException(err: IOException): StreamToFileResult.Failure {
    var current: Throwable? = err
    var depth = 0
    while (current != null && depth < MAX_STREAM_CAUSE_DEPTH) {
        val matched = classifySingleStreamThrowable(current)
        if (matched != null) return matched
        current = current.cause
        depth++
    }
    return StreamToFileResult.Failure(
        reason = StreamFailureReason.NETWORK_ERROR,
        detail = err.message?.takeIf { it.isNotBlank() },
    )
}

private fun classifySingleStreamThrowable(err: Throwable): StreamToFileResult.Failure? {
    val msg = err.message.orEmpty()
    val reason =
        when {
            err is LocalStorageWriteException -> StreamFailureReason.STORAGE_ERROR
            err is SocketTimeoutException || err is InterruptedIOException ->
                StreamFailureReason.TIMEOUT
            msg == TOO_MANY_REDIRECTS_MESSAGE -> StreamFailureReason.TOO_MANY_REDIRECTS
            msg.startsWith("Blocked ", ignoreCase = true) -> StreamFailureReason.HOST_OR_IP_BLOCKED
            err is UnknownHostException -> StreamFailureReason.NETWORK_ERROR
            msg == "Malformed URL" ||
                msg == INVALID_REDIRECT_TARGET_MESSAGE ||
                msg == REDIRECT_MISSING_LOCATION_MESSAGE ||
                msg.startsWith("URL ", ignoreCase = true) -> StreamFailureReason.INVALID_URL
            else -> null
        }
    return reason?.let {
        StreamToFileResult.Failure(reason = it, detail = msg.takeIf { d -> d.isNotBlank() })
    }
}

internal fun redactUrlForLog(rawUrl: String): String {
    val trimmed = rawUrl.trim()
    val parsed = runCatching { URI(encodeNonAuthorityHttpUrlChars(trimmed)) }.getOrNull()
    val scheme = parsed?.scheme?.lowercase(Locale.ROOT)
    val host = parsed?.host?.takeIf { it.isNotBlank() }
    val validHttp = (scheme == "http" || scheme == "https") && host != null
    return if (validHttp) "$scheme://$host/<redacted>" else "[redacted-url]"
}

private const val STREAM_PROGRESS_INTERVAL_NS = 200_000_000L
private const val HTTP_PARTIAL_CONTENT = 206
private const val HEADER_RANGE = "Range"
private const val MAX_STREAM_CAUSE_DEPTH = 6
private val DISALLOWED_BINARY_CONTENT_TYPES =
    setOf(
        "text/html",
        "application/xhtml+xml",
        "text/xml",
        "application/xml",
        "application/json",
        "text/plain",
    )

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
    val canonicalKeyByLower = HashMap<String, String>(headers.size)
    for (i in 0 until headers.size) {
        val rawName = headers.name(i)
        if (rawName.equals(INTERNAL_PERMANENT_REDIRECT_HEADER, ignoreCase = true)) continue
        val rawValue = headers.value(i)
        val lower = rawName.lowercase(Locale.ROOT)
        val existingKey = canonicalKeyByLower[lower]
        if (existingKey == null) {
            canonicalKeyByLower[lower] = rawName
            result[rawName] = rawValue
        } else {
            val prev = result[existingKey]
            result[existingKey] = if (prev.isNullOrEmpty()) rawValue else "$prev, $rawValue"
        }
    }
    return result
}

internal fun resolveResponseByteBudget(
    request: HttpRequest,
    statusCode: Int,
    defaultTextMaxBytes: Int = DEFAULT_PUBLIC_TEXT_MAX_BYTES,
    maxTextBytesCap: Int = defaultTextMaxBytes,
): Int {
    val isSuccess = statusCode in HTTP_OK_START..HTTP_OK_END
    val defaultBound =
        if (request.expectBinary && isSuccess) {
            MAX_MEDIA_BYTES
        } else {
            defaultTextMaxBytes
        }
    val rawUpperCap =
        when {
            request.expectBinary && isSuccess -> MAX_MEDIA_BYTES
            isSuccess -> maxOf(defaultTextMaxBytes, maxTextBytesCap)
            else -> defaultTextMaxBytes
        }
    val upperCap = rawUpperCap.coerceAtLeast(1)
    return request.maxResponseBytes?.coerceIn(1, upperCap) ?: defaultBound.coerceAtLeast(1)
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

internal fun hasEmptyResponseBody(statusCode: Int, declaredLength: Long): Boolean =
    statusCode == HTTP_NO_CONTENT || statusCode == HTTP_NOT_MODIFIED || declaredLength == 0L

private val METHODS_REQUIRING_BODY = setOf("POST", "PUT", "PATCH", "PROPPATCH", "REPORT")
internal val TRANSPORT_UTF8_BOM_BYTES = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
internal val UTF16_LE_BOM_BYTES = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
internal val UTF16_BE_BOM_BYTES = byteArrayOf(0xFE.toByte(), 0xFF.toByte())
private val DIRECT_UTF8_MIME_TYPES = setOf(CONTENT_TYPE_JSON, "text/json", "text/plain")
private val XML_MIME_TYPES =
    setOf("application/xml", "text/xml", "application/rss", "text/rss", "application/atom")
private val CHARSET_PARAM_REGEX =
    Regex("""(?:^|[;\s])charset\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s;]+))""", RegexOption.IGNORE_CASE)
private val XML_PROLOG_ENCODING_REGEX =
    Regex("""\sencoding\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)
private const val CONTENT_TYPE_XHTML = "application/xhtml+xml"
private const val MIME_SUFFIX_JSON = "+json"
private const val MIME_SUFFIX_XML = "+xml"
private const val PARAM_CHARSET = "charset"
private const val CHARSET_UTF8_DASH = "utf-8"
private const val CHARSET_UTF8_COMPACT = "utf8"
private const val XML_DECL_PREFIX = "<?xml"
private const val XML_PROLOG_CLOSE = "?>"
private const val ATTR_ENCODING = "encoding"
private const val HTML_META_PREFIX = "<meta"
private val ASCII_WHITESPACE_CHARS = charArrayOf(' ', '\t', '\n', '\r', '\u000C')
private const val CHARSET_SNIFF_BYTES = 1_024
private const val UTF16_HEURISTIC_LENGTH = 4
private const val UTF16_FOURTH_BYTE_INDEX = 3
private const val ZERO_BYTE: Byte = 0
private const val BYTE_MASK = 0xFF
private const val ASCII_LIMIT = 0x80
private const val HTTP_NO_CONTENT = 204
private const val HTTP_NOT_MODIFIED = 304
private const val ACCEPT_ENCODING_TEXT = "gzip, deflate, br"
internal const val ENCODING_IDENTITY = "identity"
internal const val ENCODING_GZIP = "gzip"
private const val HEADER_CONTENT_LENGTH = "Content-Length"
private const val GZIP_MIN_BUFFER_BYTES = 256
private const val GZIP_INITIAL_BUFFER_DIVISOR = 2
internal val JSON_MEDIA_TYPE = CONTENT_TYPE_JSON.toMediaType()
private const val MIN_DRAIN_BUFFER_BYTES = 32
internal const val MAX_INITIAL_PREALLOC_BYTES = 256 * 1024
private const val ASCII_CONTROL_MAX = '\u001F'
private const val ASCII_DELETE = '\u007F'
private const val MIN_BRACKETED_HOST_LENGTH = 2
internal const val MAX_PINNED_ADDRESS_ATTEMPTS = 4
private const val STREAM_COPY_BUFFER_BYTES = 16_384
internal const val DEFAULT_PUBLIC_TEXT_MAX_BYTES = 10 * 1024 * 1024
