package com.grayvines.roche.core

import java.net.URI
import java.util.Locale

internal fun extractCleanDomain(rawUrl: String): String {
    val trimmed = rawUrl.trim()
    if (trimmed.isBlank()) return ""
    val host = extractOriginUri(trimmed)?.host?.lowercase(Locale.ROOT)?.removePrefix("www.")
    return host?.takeIf { it.isNotBlank() } ?: trimmed
}

internal fun resolveOriginFaviconUrl(rawUrl: String): String? {
    val uri = extractOriginUri(rawUrl) ?: return null
    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
    val host = uri.host?.lowercase(Locale.ROOT) ?: return null
    if (scheme != "https" && scheme != "http" || host.isBlank()) return null
    val portPart = if (uri.port != -1) ":${uri.port}" else ""
    return "$scheme://$host$portPart/apple-touch-icon.png"
}

internal fun resolveFallbackFaviconUrl(rawUrl: String): String? {
    val host =
        extractOriginUri(rawUrl)?.host?.lowercase(Locale.ROOT)?.trimEnd('.')?.removePrefix("www.")
            ?: return null
    val isPublicDomain =
        host.isNotBlank() &&
            host.contains('.') &&
            isPublicHost(host) &&
            !isPublicIpAddress(host) &&
            !host.startsWith("[")
    return if (isPublicDomain) "https://icons.duckduckgo.com/ip3/$host.ico" else null
}

private fun extractOriginUri(rawUrl: String): URI? {
    val trimmed = rawUrl.trim()
    if (trimmed.isBlank()) return null
    val withoutQueryOrFragment = trimmed.substringBefore('#').substringBefore('?')
    val schemeSeparatorIndex = withoutQueryOrFragment.indexOf("://")
    val originCandidate =
        if (schemeSeparatorIndex != -1) {
            val slashIndex = withoutQueryOrFragment.indexOf('/', schemeSeparatorIndex + 3)
            if (slashIndex != -1) {
                withoutQueryOrFragment.substring(0, slashIndex)
            } else {
                withoutQueryOrFragment
            }
        } else {
            withoutQueryOrFragment
        }
    return runCatching { URI.create(originCandidate) }.getOrNull()
}

private val EMOJI_IMAGE_URL_MARKERS =
    listOf(
        "/images/core/emoji/",
        "/wp-includes/images/smilies/",
        "/wpcom-smileys/",
        "twemoji.maxcdn.com/",
        "/twemoji/",
    )

private val TRACKING_IMAGE_URL_MARKERS =
    listOf(
        "feeds.feedburner.com/~",
        "/spacer.gif",
        "/1x1.gif",
        "/pixel.gif",
    )

internal fun isEmojiImageUrl(url: String): Boolean {
    val lower = url.lowercase(Locale.ROOT)
    return EMOJI_IMAGE_URL_MARKERS.any { lower.contains(it) }
}

internal fun isNonThumbnailUrl(url: String): Boolean {
    val pathPart = url.substringBefore('#').substringBefore('?').lowercase(Locale.ROOT)
    if (pathPart.endsWith(".svg") || pathPart.endsWith(".svgz") || pathPart.endsWith(".ico")) {
        return true
    }
    if (isEmojiImageUrl(url)) return true
    val lower = url.lowercase(Locale.ROOT)
    return TRACKING_IMAGE_URL_MARKERS.any { lower.contains(it) }
}

internal fun resolveArticleImageUrl(rawUrl: String, baseUrl: String? = null): String? {
    val candidate = rawUrl.trim().replace("&amp;", "&")
    if (candidate.isBlank() || hasDisallowedImageScheme(candidate)) return null
    val resolved =
        if (isHttpOrHttpsUrl(candidate)) {
            candidate
        } else if (!baseUrl.isNullOrBlank()) {
            runCatching { URI.create(baseUrl.trim()).resolve(candidate).toString() }.getOrNull()
        } else {
            null
        }
    return resolved?.takeIf { isHttpOrHttpsUrl(it) && !isNonThumbnailUrl(it) }
}

private fun hasDisallowedImageScheme(url: String): Boolean =
    url.startsWith("data:", ignoreCase = true) ||
        url.startsWith("javascript:", ignoreCase = true) ||
        url.startsWith("mailto:", ignoreCase = true) ||
        url.startsWith("blob:", ignoreCase = true)

internal fun extractFirstImageUrlFromHtml(html: String?, baseUrl: String? = null): String? {
    if (html.isNullOrBlank() || !html.contains("<img", ignoreCase = true)) return null
    for (match in IMG_SRC_REGEX.findAll(html)) {
        val rawSrc = match.groupValues[1].ifEmpty { match.groupValues[2] }
        resolveArticleImageUrl(rawSrc, baseUrl)?.let {
            return it
        }
    }
    return null
}

internal fun extractAllImageUrlsFromHtml(html: String?, baseUrl: String? = null): List<String> {
    if (html.isNullOrBlank() || !html.contains("<img", ignoreCase = true)) return emptyList()
    return IMG_SRC_REGEX.findAll(html)
        .mapNotNull { match ->
            val rawSrc = match.groupValues[1].ifEmpty { match.groupValues[2] }
            resolveArticleImageUrl(rawSrc, baseUrl)
        }
        .distinct()
        .toList()
}

private val IMG_SRC_REGEX =
    Regex(
        """<img\b[^<>]{0,4096}?\bsrc\s*=\s*(?:"([^"<>]{1,4096})"|'([^'<>]{1,4096})')""",
        RegexOption.IGNORE_CASE,
    )
