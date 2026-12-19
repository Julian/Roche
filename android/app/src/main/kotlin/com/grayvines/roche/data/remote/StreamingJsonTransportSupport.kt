package com.grayvines.roche.data.remote

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPOutputStream
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.MediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import uniffi.roche_core_ffi.httpDecodeTextBytes

/** Optional persistence/cache hook for per-origin outbound gzip support across restarts. */
internal interface OriginGzipCapabilityStore {
    fun get(originKey: String): Boolean?

    fun put(originKey: String, supported: Boolean)
}

internal class PreValidatedServerHop(
    private val owner: ServerOkHttpTransport,
    private val rawUrl: String,
    private val canonicalUrl: String,
) {
    private val consumed = AtomicBoolean(false)

    internal fun consumeFor(transport: ServerOkHttpTransport, requestUrl: String): String? =
        if (owner === transport && rawUrl == requestUrl && consumed.compareAndSet(false, true)) {
            canonicalUrl
        } else {
            null
        }
}

internal data class StreamingJsonOutcome<T>(
    val statusCode: Int,
    val headers: Map<String, String>,
    val parsedBody: T?,
    val errorBody: String = "",
)

internal interface StreamingServerTransport : HttpTransport {
    fun enforcesEndpointPolicy(vpnCheck: VpnTransportCheck): Boolean

    fun validateServerEndpoint(rawUrl: String): PreValidatedServerHop

    suspend fun <T> executeStreamingJson(
        request: HttpRequest,
        preparedBody: PreparedStreamingBody? = null,
        streamUncompressedBody: ((OutputStream) -> Unit)? = null,
        preValidatedFirstHop: PreValidatedServerHop? = null,
        decodeStream: (InputStream) -> T,
        decodeString: (String) -> T,
    ): StreamingJsonOutcome<T>
}

internal class ExposedByteArrayOutputStream(initialCapacity: Int) :
    ByteArrayOutputStream(initialCapacity) {
    fun backingArray(): ByteArray = buf
}

internal class PreparedStreamingBody(
    internal val bytes: ByteArray,
    internal val byteCount: Int,
    internal val isGzipped: Boolean,
) {
    fun toRequestBody(mediaType: MediaType?): RequestBody =
        bytes.toRequestBody(contentType = mediaType, offset = 0, byteCount = byteCount)
}

internal class StreamingJsonRequestBody(
    private val contentMediaType: MediaType?,
    private val encodeTo: (OutputStream) -> Unit,
) : RequestBody() {
    override fun contentType(): MediaType? = contentMediaType

    override fun writeTo(sink: BufferedSink) {
        val nonClosing = NonClosingOutputStream(sink.outputStream())
        encodeTo(nonClosing)
        nonClosing.flush()
    }
}

private class NonClosingOutputStream(private val delegate: OutputStream) : OutputStream() {
    override fun write(b: Int) {
        delegate.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        delegate.write(b, off, len)
    }

    override fun flush() {
        delegate.flush()
    }

    override fun close() {
        delegate.flush()
    }
}

internal class ThresholdGzipOutputStream(private val thresholdBytes: Int) : OutputStream() {
    private var plainBuffer: ExposedByteArrayOutputStream? =
        ExposedByteArrayOutputStream(
            minOf(thresholdBytes, INITIAL_PLAIN_BUFFER_BYTES).coerceAtLeast(1)
        )
    private var compressedBuffer: ExposedByteArrayOutputStream? = null
    private var gzipStream: GZIPOutputStream? = null
    private var closed: Boolean = false

    override fun write(b: Int) {
        val gzip = gzipStream
        if (gzip != null) {
            gzip.write(b)
            return
        }
        val plain = checkNotNull(plainBuffer)
        if (1 >= thresholdBytes - plain.size()) {
            switchToGzip(plain).write(b)
        } else {
            plain.write(b)
        }
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        val gzip = gzipStream
        if (gzip != null) {
            gzip.write(b, off, len)
            return
        }
        val plain = checkNotNull(plainBuffer)
        if (len >= thresholdBytes - plain.size()) {
            switchToGzip(plain).write(b, off, len)
        } else {
            plain.write(b, off, len)
        }
    }

    override fun flush() {
        gzipStream?.flush()
    }

    override fun close() {
        if (closed) return
        closed = true
        gzipStream?.close()
    }

    fun toPreparedBody(): PreparedStreamingBody {
        close()
        val compressed = compressedBuffer
        return if (compressed != null) {
            PreparedStreamingBody(
                bytes = compressed.backingArray(),
                byteCount = compressed.size(),
                isGzipped = true,
            )
        } else {
            val plain = checkNotNull(plainBuffer)
            PreparedStreamingBody(
                bytes = plain.backingArray(),
                byteCount = plain.size(),
                isGzipped = false,
            )
        }
    }

    private fun switchToGzip(plain: ExposedByteArrayOutputStream): GZIPOutputStream {
        val compressed = ExposedByteArrayOutputStream(GZIP_STREAM_INITIAL_CAPACITY)
        val gzip = GZIPOutputStream(compressed, GZIP_STREAM_BUFFER_BYTES)
        compressedBuffer = compressed
        gzipStream = gzip
        if (plain.size() > 0) {
            gzip.write(plain.backingArray(), 0, plain.size())
        }
        plainBuffer = null
        return gzip
    }
}

internal fun encodeJsonWithGzipThreshold(
    thresholdBytes: Int,
    encodeTo: (OutputStream) -> Unit,
): PreparedStreamingBody =
    ThresholdGzipOutputStream(thresholdBytes).use { out ->
        encodeTo(out)
        out.toPreparedBody()
    }

internal class CancellableBoundedInputStream(
    private val delegate: InputStream,
    private val maxBytes: Long,
    private val coroutineContext: CoroutineContext,
) : InputStream() {
    private var bytesRead: Long = 0L

    override fun read(): Int {
        coroutineContext.ensureActive()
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
        coroutineContext.ensureActive()
        if (len <= 0) return 0
        val remaining = (maxBytes - bytesRead).coerceAtLeast(0L)
        val maxRead = if (remaining >= len.toLong()) len else (remaining + 1L).toInt()
        val count = delegate.read(b, off, maxRead)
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

internal enum class StreamableEncoding {
    IDENTITY,
    SINGLE_GZIP,
    FALLBACK_FFI,
}

internal fun classifyStreamableEncoding(contentEncoding: String?): StreamableEncoding {
    if (contentEncoding == null) return StreamableEncoding.IDENTITY
    var gzipCount = 0
    var fallback = false
    for (rawToken in contentEncoding.split(',')) {
        val token = rawToken.trim()
        val isIdentity = token.isEmpty() || token.equals(ENCODING_IDENTITY, ignoreCase = true)
        if (!isIdentity) {
            val isGzip =
                token.equals(ENCODING_GZIP, ignoreCase = true) ||
                    token.equals(ENCODING_X_GZIP, ignoreCase = true)
            if (!isGzip || ++gzipCount > 1) {
                fallback = true
                break
            }
        }
    }
    return when {
        fallback -> StreamableEncoding.FALLBACK_FFI
        gzipCount == 1 -> StreamableEncoding.SINGLE_GZIP
        else -> StreamableEncoding.IDENTITY
    }
}

internal suspend fun <T> readBoundedStreamingJsonResponse(
    response: Response,
    request: HttpRequest,
    defaultTextMaxBytes: Int,
    decodeStream: (InputStream) -> T,
    decodeString: (String) -> T,
): StreamingJsonOutcome<T> {
    val statusCode = response.code
    if (statusCode !in HTTP_OK_START..HTTP_OK_END) {
        val bounded =
            readBoundedHttpResponse(
                response = response,
                request = request,
                defaultTextMaxBytes = defaultTextMaxBytes,
            )
        return StreamingJsonOutcome(
            statusCode = bounded.statusCode,
            headers = bounded.headers,
            parsedBody = null,
            errorBody = bounded.body,
        )
    }
    val headers = flattenOkHttpHeaders(response.headers)
    val parsed =
        decodeStreamingSuccessBody(
            response = response,
            request = request,
            statusCode = statusCode,
            defaultTextMaxBytes = defaultTextMaxBytes,
            decodeStream = decodeStream,
            decodeString = decodeString,
        )
    return StreamingJsonOutcome(statusCode = statusCode, headers = headers, parsedBody = parsed)
}

private suspend fun <T> decodeStreamingSuccessBody(
    response: Response,
    request: HttpRequest,
    statusCode: Int,
    defaultTextMaxBytes: Int,
    decodeStream: (InputStream) -> T,
    decodeString: (String) -> T,
): T {
    val maxBytes =
        resolveResponseByteBudget(
            request = request,
            statusCode = statusCode,
            defaultTextMaxBytes = defaultTextMaxBytes,
        )
    val declaredLength = response.body.contentLength()
    if (declaredLength > maxBytes.toLong()) {
        throw ResponseTooLargeException(maxBytes = maxBytes.toLong())
    }
    if (hasEmptyResponseBody(statusCode, declaredLength)) {
        return decodeString("")
    }
    val contentEncoding = extractContentEncoding(response)
    val contentType = response.header(HEADER_CONTENT_TYPE)
    val encodingClass = classifyStreamableEncoding(contentEncoding)
    val canStream =
        encodingClass != StreamableEncoding.FALLBACK_FFI && !hasNonUtf8DeclaredCharset(contentType)
    return if (!canStream) {
        val bounded =
            readBoundedHttpResponse(
                response = response,
                request = request,
                defaultTextMaxBytes = defaultTextMaxBytes,
            )
        decodeString(bounded.body)
    } else {
        streamDecodeJsonBody(
            rawBodyStream = response.body.byteStream(),
            encoding = encodingClass,
            contentType = contentType,
            maxBytes = maxBytes,
            declaredLength = declaredLength,
            decodeStream = decodeStream,
            decodeString = decodeString,
        )
    }
}

private suspend fun <T> streamDecodeJsonBody(
    rawBodyStream: InputStream,
    encoding: StreamableEncoding,
    contentType: String?,
    maxBytes: Int,
    declaredLength: Long,
    decodeStream: (InputStream) -> T,
    decodeString: (String) -> T,
): T {
    val context = currentCoroutineContext()
    return rawBodyStream.use { raw ->
        val boundedWire = CancellableBoundedInputStream(raw, maxBytes.toLong(), context)
        if (encoding == StreamableEncoding.SINGLE_GZIP) {
            decodeGzipJsonStream(
                boundedWire = boundedWire,
                contentType = contentType,
                maxBytes = maxBytes,
                context = context,
                decodeStream = decodeStream,
                decodeString = decodeString,
            )
        } else {
            decodePlainJsonStream(
                plainStream = boundedWire,
                contentType = contentType,
                maxBytes = maxBytes,
                declaredLength = declaredLength,
                decodeStream = decodeStream,
                decodeString = decodeString,
            )
        }
    }
}

private suspend fun <T> decodeGzipJsonStream(
    boundedWire: InputStream,
    contentType: String?,
    maxBytes: Int,
    context: CoroutineContext,
    decodeStream: (InputStream) -> T,
    decodeString: (String) -> T,
): T {
    val wirePeek = PushbackInputStream(boundedWire, 1)
    val firstByte = wirePeek.read()
    if (firstByte == -1) {
        return decodeString("")
    }
    wirePeek.unread(firstByte)
    return StrictGzipInputStream(wirePeek, GZIP_STREAM_BUFFER_BYTES).use { gzipStream ->
        val boundedPlain = CancellableBoundedInputStream(gzipStream, maxBytes.toLong(), context)
        decodePlainJsonStream(
            plainStream = boundedPlain,
            contentType = contentType,
            maxBytes = maxBytes,
            declaredLength = -1L,
            decodeStream = decodeStream,
            decodeString = decodeString,
        )
    }
}

private suspend fun <T> decodePlainJsonStream(
    plainStream: InputStream,
    contentType: String?,
    maxBytes: Int,
    declaredLength: Long,
    decodeStream: (InputStream) -> T,
    decodeString: (String) -> T,
): T {
    val pushback = PushbackInputStream(plainStream, BOM_PEEK_BYTES)
    val prefix = ByteArray(BOM_PEEK_BYTES)
    val readCount = readPrefixBytes(pushback, prefix)
    if (readCount == 0) return decodeString("")
    return if (hasUtf16BomPrefix(prefix, readCount)) {
        pushback.unread(prefix, 0, readCount)
        val rawBytes = drainStreamWithinBudget(pushback, maxBytes, declaredLength)
        decodeString(httpDecodeTextBytes(rawBytes, contentType))
    } else {
        if (!isUtf8BomPrefix(prefix, readCount)) {
            pushback.unread(prefix, 0, readCount)
        }
        val parsed = decodeStream(pushback)
        verifyNoTrailingContent(pushback)
        parsed
    }
}

private fun readPrefixBytes(stream: InputStream, buffer: ByteArray): Int {
    var total = 0
    while (total < buffer.size) {
        val count = stream.read(buffer, total, buffer.size - total)
        if (count == -1) break
        total += count
    }
    return total
}

private fun isUtf8BomPrefix(prefix: ByteArray, length: Int): Boolean =
    length >= TRANSPORT_UTF8_BOM_BYTES.size &&
        TRANSPORT_UTF8_BOM_BYTES.indices.all { idx -> prefix[idx] == TRANSPORT_UTF8_BOM_BYTES[idx] }

private fun hasUtf16BomPrefix(prefix: ByteArray, length: Int): Boolean {
    val isLe =
        length >= UTF16_LE_BOM_BYTES.size &&
            UTF16_LE_BOM_BYTES.indices.all { idx -> prefix[idx] == UTF16_LE_BOM_BYTES[idx] }
    val isBe =
        length >= UTF16_BE_BOM_BYTES.size &&
            UTF16_BE_BOM_BYTES.indices.all { idx -> prefix[idx] == UTF16_BE_BOM_BYTES[idx] }
    return isLe || isBe
}

private fun verifyNoTrailingContent(stream: InputStream) {
    val buf = ByteArray(TRAILING_VERIFY_BUFFER_BYTES)
    while (true) {
        val count = stream.read(buf)
        if (count == -1) break
        for (i in 0 until count) {
            val ch = buf[i].toInt()
            val isWhitespace =
                ch == ASCII_SPACE || ch == ASCII_TAB || ch == ASCII_LF || ch == ASCII_CR
            if (!isWhitespace) {
                throw ApiProtocolException("Unexpected trailing content in JSON response")
            }
        }
    }
}

internal const val ACCEPT_ENCODING_STREAMING_JSON = "gzip, deflate;q=0.8, br;q=0.5"
internal const val ENCODING_X_GZIP = "x-gzip"
private const val INITIAL_PLAIN_BUFFER_BYTES = 4_096
private const val GZIP_STREAM_INITIAL_CAPACITY = 2_048
private const val GZIP_STREAM_BUFFER_BYTES = 8_192
private const val BOM_PEEK_BYTES = 3
private const val TRAILING_VERIFY_BUFFER_BYTES = 256
private const val ASCII_SPACE = 0x20
private const val ASCII_TAB = 0x09
private const val ASCII_LF = 0x0A
private const val ASCII_CR = 0x0D
