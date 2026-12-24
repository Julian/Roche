package com.grayvines.roche.media

import com.grayvines.roche.core.EXTERNAL_BROWSER_USER_AGENT
import com.grayvines.roche.core.isHttpsUrl
import com.grayvines.roche.data.remote.PublicHttpClientConfig
import com.grayvines.roche.data.remote.PublicUrlRedirectInterceptor
import com.grayvines.roche.data.remote.createPublicOkHttpClient
import com.grayvines.roche.data.remote.isAllowedImageContentType
import com.grayvines.roche.data.remote.looksLikeMarkupPayload
import java.io.File
import java.io.IOException
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Source
import okio.buffer

internal const val MAX_IMAGE_BYTES = 10L * 1024L * 1024L
private const val IMAGE_ACCEPT_HEADER =
    "image/avif,image/webp,image/png,image/jpeg,image/*,*/*;q=0.8"
private const val HEADER_USER_AGENT = "User-Agent"
private const val HEADER_ACCEPT = "Accept"
private const val HEADER_ACCEPT_ENCODING = "Accept-Encoding"
private const val HEADER_AUTHORIZATION = "Authorization"
private const val HEADER_COOKIE = "Cookie"
private const val HEADER_CONTENT_TYPE = "Content-Type"
private const val ENCODING_IDENTITY = "identity"
private const val MARKUP_SNIFF_BYTES = 64
private const val HTTP_NO_CONTENT = 204
private const val MARKUP_PAYLOAD_ERROR = "Blocked markup image payload"

/**
 * Builds an SSRF-hardened OkHttpClient for Coil 3 public image fetches.
 *
 * Wraps [createPublicOkHttpClient] (preserving [com.grayvines.roche.data.remote.PublicPinnedDns],
 * [com.grayvines.roche.data.remote.PublicUrlRedirectInterceptor], `Proxy.NO_PROXY`,
 * `CookieJar.NO_COOKIES`, and manual redirect handling) with [ImageSecurityInterceptor] enforcing:
 * - HTTPS-only initial and final post-redirect URLs (rejects cleartext HTTP)
 * - No credential/cookie leakage and identity transfer encoding (no decompression bombs)
 * - Allowed raster image `Content-Type` (blocks SVG/HTML/XML)
 * - Hard [maxBytes] cap on declared `Content-Length` and streamed body bytes
 * - Prefix sniffing that rejects HTML/SVG/XML markup even when `Content-Type` is spoofed
 */
internal fun createPublicImageOkHttpClient(
    baseClient: OkHttpClient? = null,
    maxBytes: Long = MAX_IMAGE_BYTES,
    config: PublicHttpClientConfig = PublicHttpClientConfig(),
): OkHttpClient {
    val hardenedPublic = createPublicOkHttpClient(baseClient = baseClient, config = config)
    val remainingInterceptors =
        hardenedPublic.interceptors.filterNot {
            it is ImageSecurityInterceptor || it is HttpsOnlyHopInterceptor
        }
    val redirectIndex = remainingInterceptors.indexOfFirst { it is PublicUrlRedirectInterceptor }
    val builder = hardenedPublic.newBuilder()
    builder.interceptors().clear()
    builder.addInterceptor(ImageSecurityInterceptor(maxBytes = maxBytes))
    if (redirectIndex >= 0) {
        remainingInterceptors.take(redirectIndex + 1).forEach(builder::addInterceptor)
        builder.addInterceptor(HttpsOnlyHopInterceptor())
        remainingInterceptors.drop(redirectIndex + 1).forEach(builder::addInterceptor)
    } else {
        builder.addInterceptor(HttpsOnlyHopInterceptor())
        remainingInterceptors.forEach(builder::addInterceptor)
    }
    return builder.build()
}

private class HttpsOnlyHopInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!isHttpsUrl(request.url.toString())) {
            throw IOException("Blocked non-HTTPS external image hop: ${request.url.scheme}")
        }
        return chain.proceed(request)
    }
}

internal class ImageSecurityInterceptor(private val maxBytes: Long = MAX_IMAGE_BYTES) :
    Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        if (!isHttpsUrl(original.url.toString())) {
            throw IOException("Blocked non-HTTPS external image URL: ${original.url.scheme}")
        }
        val sanitizedRequest =
            original
                .newBuilder()
                .header(HEADER_USER_AGENT, EXTERNAL_BROWSER_USER_AGENT)
                .header(HEADER_ACCEPT, IMAGE_ACCEPT_HEADER)
                .header(HEADER_ACCEPT_ENCODING, ENCODING_IDENTITY)
                .removeHeader(HEADER_AUTHORIZATION)
                .removeHeader(HEADER_COOKIE)
                .build()
        val response = chain.proceed(sanitizedRequest)
        return validateImageResponse(response)
    }

    private fun validateImageResponse(response: Response): Response {
        val rejectionReason = findImageRejectionReason(response)
        if (rejectionReason != null) {
            response.close()
            throw IOException(rejectionReason)
        }
        if (!response.isSuccessful) {
            return response
        }
        return response.newBuilder().body(BoundedImageResponseBody(response.body, maxBytes)).build()
    }

    private fun findImageRejectionReason(response: Response): String? {
        if (!isHttpsUrl(response.request.url.toString())) {
            return "Blocked image redirect downgrade to ${response.request.url.scheme}"
        }
        if (!response.isSuccessful) {
            return null
        }
        if (response.code == HTTP_NO_CONTENT) {
            return "Empty image response (HTTP 204)"
        }
        val contentType = response.header(HEADER_CONTENT_TYPE)
        if (!isAllowedImageContentType(contentType)) {
            return "Blocked non-image Content-Type: $contentType"
        }
        val declaredLength = response.body.contentLength()
        return when {
            declaredLength == 0L -> "Empty image response body"
            declaredLength > maxBytes ->
                "Image Content-Length $declaredLength exceeds $maxBytes byte limit"
            else -> null
        }
    }
}

private class BoundedImageResponseBody(
    private val delegate: ResponseBody,
    private val maxBytes: Long,
) : ResponseBody() {
    private val boundedSource: BufferedSource =
        BoundedImageSource(delegate.source(), maxBytes).buffer()

    override fun contentType(): MediaType? = delegate.contentType()

    override fun contentLength(): Long = delegate.contentLength()

    override fun source(): BufferedSource = boundedSource

    override fun close() {
        try {
            boundedSource.close()
        } finally {
            delegate.close()
        }
    }
}

private class BoundedImageSource(
    delegate: Source,
    private val maxBytes: Long,
) : ForwardingSource(delegate) {
    private var totalBytesRead = 0L
    private val sniffBuffer = ByteArray(MARKUP_SNIFF_BYTES)
    private var sniffCount = 0
    private var sniffValidated = false

    override fun read(sink: Buffer, byteCount: Long): Long {
        val read = super.read(sink, byteCount)
        if (read == -1L) {
            validateOnEof()
            return -1L
        }
        totalBytesRead += read
        if (totalBytesRead > maxBytes) {
            throw IOException("Image response exceeded $maxBytes byte limit")
        }
        if (!sniffValidated && sniffCount < MARKUP_SNIFF_BYTES) {
            sniffChunkPrefix(sink, read)
        }
        return read
    }

    private fun validateOnEof() {
        if (totalBytesRead == 0L) {
            throw IOException("Empty image response body")
        }
        if (!sniffValidated) {
            sniffValidated = true
            if (looksLikeMarkupPayload(sniffBuffer, sniffCount)) {
                throw IOException(MARKUP_PAYLOAD_ERROR)
            }
        }
    }

    private fun sniffChunkPrefix(sink: Buffer, bytesJustRead: Long) {
        val toCopy = minOf(bytesJustRead, (MARKUP_SNIFF_BYTES - sniffCount).toLong()).toInt()
        val scratch = Buffer()
        sink.copyTo(out = scratch, offset = sink.size - bytesJustRead, byteCount = toCopy.toLong())
        scratch.readByteArray(toCopy.toLong()).copyInto(sniffBuffer, destinationOffset = sniffCount)
        sniffCount += toCopy
        if (looksLikeMarkupPayload(sniffBuffer, sniffCount)) {
            throw IOException(MARKUP_PAYLOAD_ERROR)
        }
        if (sniffCount >= MARKUP_SNIFF_BYTES) {
            sniffValidated = true
        }
    }
}

internal fun isValidLocalImageFile(file: File?, maxBytes: Long = MAX_IMAGE_BYTES): Boolean {
    if (file == null || !file.isFile || file.length() !in 1L..maxBytes) return false
    val head = ByteArray(MARKUP_SNIFF_BYTES)
    val read = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(-1)
    return read > 0 && !looksLikeMarkupPayload(head, read)
}
