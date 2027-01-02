package com.grayvines.roche.core

import java.net.URLEncoder
import java.util.Locale
import uniffi.roche_core_ffi.urlCanonicalizeMatchKey
import uniffi.roche_core_ffi.urlCanonicalizeMatchKeysBatch
import uniffi.roche_core_ffi.urlCanonicalizeSync
import uniffi.roche_core_ffi.urlExtractQueryParam
import uniffi.roche_core_ffi.urlHasPdfMagicHeader

internal const val HTTP_URL_PREFIX = "http://"
internal const val HTTPS_URL_PREFIX = "https://"
internal const val LOCAL_PDF_SCHEME = "localpdf://"
internal const val LOCAL_EPUB_SCHEME = "localepub://"

internal const val ROCHE_USER_AGENT = "Roche/1.0 (+https://github.com/Julian/Roche)"
internal const val EXTERNAL_BROWSER_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/124.0.0.0 Mobile Safari/537.36 Roche/1.0"
internal const val YOUTUBE_DESKTOP_USER_AGENT = "Mozilla/5.0 (compatible; Roche/1.0)"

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

internal fun isLocalEpubUrl(url: String?): Boolean =
    url?.trim()?.startsWith(LOCAL_EPUB_SCHEME, ignoreCase = true) == true

internal fun isLocalDocumentUrl(url: String?): Boolean = isLocalPdfUrl(url) || isLocalEpubUrl(url)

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

internal fun encodeQueryValue(raw: String): String = URLEncoder.encode(raw, Charsets.UTF_8)

internal fun extractQueryParam(rawQuery: String?, key: String): String? = rawQuery?.let {
    urlExtractQueryParam(it, key)
}

internal fun canonicalizeSyncUrl(raw: String): String = urlCanonicalizeSync(raw)

/**
 * Computes a loose canonical HTTP(S) match key for linking equivalent URLs across feeds, boards,
 * and saved entries without altering sync identity ([canonicalizeSyncUrl]).
 *
 * Delegates directly to Rust `roche_core::identity::canonicalize_url_match_key`.
 */
internal fun canonicalizeUrlMatchKey(raw: String): String? = urlCanonicalizeMatchKey(raw)

/**
 * Batch variant of [canonicalizeUrlMatchKey] that crosses FFI once for all [urls].
 *
 * Delegates directly to Rust `roche_core_ffi::url_canonicalize_match_keys_batch`.
 */
internal fun canonicalizeUrlMatchKeysBatch(urls: List<String>): List<String?> =
    if (urls.isEmpty()) emptyList() else urlCanonicalizeMatchKeysBatch(urls)
