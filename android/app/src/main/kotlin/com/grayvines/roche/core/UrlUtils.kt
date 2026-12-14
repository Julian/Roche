package com.grayvines.roche.core

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import uniffi.roche_core_ffi.urlDecodePercentUtf8
import uniffi.roche_core_ffi.urlExtractQueryParam
import uniffi.roche_core_ffi.urlHasPdfMagicHeader

internal const val SCHEME_HTTP = "http"
internal const val SCHEME_HTTPS = "https"
internal const val HTTP_URL_PREFIX = "http://"
internal const val HTTPS_URL_PREFIX = "https://"
internal const val LOCAL_PDF_SCHEME = "localpdf://"

internal const val ROCHE_USER_AGENT = "Roche/1.0 (+https://github.com/Julian/Roche)"
internal const val EXTERNAL_BROWSER_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/124.0.0.0 Mobile Safari/537.36 Roche/1.0"

internal val PDF_MAGIC_BYTES: ByteArray = byteArrayOf(0x25, 0x50, 0x44, 0x46, 0x2D)

internal fun isHttpOrHttpsUrl(raw: String?): Boolean {
    val trimmed = raw?.trim().orEmpty()
    return trimmed.startsWith(HTTPS_URL_PREFIX, ignoreCase = true) ||
        trimmed.startsWith(HTTP_URL_PREFIX, ignoreCase = true)
}

internal fun isHttpsUrl(raw: String?): Boolean =
    raw?.trim()?.startsWith(HTTPS_URL_PREFIX, ignoreCase = true) == true

internal fun sanitizeHttpUrl(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    val lower = trimmed.lowercase(Locale.ROOT)
    return if (lower.startsWith(HTTPS_URL_PREFIX) || lower.startsWith(HTTP_URL_PREFIX)) {
        trimmed
    } else {
        null
    }
}

internal fun isLocalPdfUrl(raw: String?): Boolean =
    raw?.trim()?.startsWith(LOCAL_PDF_SCHEME, ignoreCase = true) == true

internal fun hasPdfMagicHeader(
    bytes: ByteArray,
    length: Int = bytes.size,
    maxLeadingOffset: Int = 0,
): Boolean {
    val effectiveLength = minOf(length, bytes.size).coerceAtLeast(0)
    val clampedOffset = maxLeadingOffset.coerceAtLeast(0)
    val prefixLen =
        minOf(effectiveLength.toLong(), clampedOffset.toLong() + PDF_MAGIC_BYTES.size).toInt()
    if (prefixLen < PDF_MAGIC_BYTES.size) return false
    return urlHasPdfMagicHeader(bytes.copyOfRange(0, prefixLen), clampedOffset.toUInt())
}

internal fun encodeQueryValue(raw: String): String =
    URLEncoder.encode(raw, StandardCharsets.UTF_8.name())

internal fun extractQueryParam(rawQuery: String?, key: String): String? = rawQuery?.let {
    urlExtractQueryParam(it, key)
}

internal fun decodePercentUtf8(input: String): String = urlDecodePercentUtf8(input)
