@file:Suppress("MatchingDeclarationName")

package com.grayvines.roche.core

import java.util.Locale

private const val DEFAULT_HTTP_PORT = 80
private const val DEFAULT_HTTPS_PORT = 443
private const val PDF_SUFFIX_LEN = 4
// WHATWG URL Standard special-query percent-encode set: printable ASCII except ", #, ', <, >.
private const val SPECIAL_QUERY_SAFE = "!\$%&()*+,-./:;=?@[\\]^_`{|}~"

private val ARXIV_MATCH_HOSTS: Set<String> =
    setOf("arxiv.org", "www.arxiv.org", "rss.arxiv.org", "export.arxiv.org")

private val YOUTUBE_MATCH_WEB_HOSTS: Set<String> =
    setOf(
        "youtube.com",
        "www.youtube.com",
        "m.youtube.com",
        "music.youtube.com",
        "youtube-nocookie.com",
        "www.youtube-nocookie.com",
    )

private val YOUTUBE_MATCH_SHORT_HOSTS: Set<String> = setOf("youtu.be", "www.youtu.be")

private val YOUTUBE_MATCH_PATH_PREFIXES: Set<String> = setOf("shorts", "embed", "v", "live")

private val ARXIV_VERSION_REGEX = Regex("""[vV]\d+$""")

private val TRACKING_QUERY_KEYS: Set<String> =
    setOf(
        "fbclid",
        "gclid",
        "dclid",
        "gbraid",
        "wbraid",
        "msclkid",
        "yclid",
        "twclid",
        "ttclid",
        "li_fat_id",
        "mc_cid",
        "mc_eid",
        "_hsenc",
        "_hsmi",
        "hsctatracking",
        "mkt_tok",
        "vero_id",
        "oly_enc_id",
        "oly_anon_id",
        "ck_subscriber_id",
        "igshid",
        "si",
        "ref_src",
        "ref_url",
        "guccounter",
        "guce_referrer",
        "guce_referrer_sig",
        "spm",
    )

private val TRACKING_REF_VALUES: Set<String> =
    setOf(
        "rss",
        "feed",
        "hn",
        "hackernews",
        "hacker-news",
        "ycombinator",
        "newsletter",
        "email",
        "twitter",
        "x",
        "reddit",
        "lobsters",
        "producthunt",
        "substack",
        "dailydev",
        "homepage",
        "home",
        "blog",
    )

/**
 * Computes a loose canonical HTTP(S) match key for linking equivalent URLs across feeds, boards,
 * and saved entries without altering sync identity ([canonicalizeSyncUrl]).
 *
 * Mirrors Rust `roche_core::identity::canonicalize_url_match_key`.
 */
internal fun canonicalizeUrlMatchKey(raw: String): String? {
    val trimmed = raw.trim().filterNot { it == '\t' || it == '\r' || it == '\n' }
    if (trimmed.isEmpty()) return null
    val split = splitHierarchicalUrl(trimmed) ?: return null
    val validWeb = split.scheme == SCHEME_HTTP || split.scheme == SCHEME_HTTPS
    if (!validWeb || hasUrlCredentials(split.userInfo)) return null
    val rawHost = split.host.trimEnd('.').lowercase(Locale.ROOT)
    if (rawHost.isEmpty()) return null

    val normalizedPath = normalizeUrlPath(split.rawPath, defaultSlashIfEmpty = true)
    return canonicalArxivMatchKey(rawHost, normalizedPath)
        ?: extractYoutubeMatchKey(rawHost, normalizedPath, split.rawQuery)
        ?: buildNormalizedWebMatchKey(split, rawHost, normalizedPath)
}

private fun hasUrlCredentials(userInfo: String?): Boolean =
    !userInfo.isNullOrEmpty() && userInfo != ":"

private fun extractYoutubeMatchKey(
    rawHost: String,
    normalizedPath: String,
    rawQuery: String?,
): String? {
    val videoId =
        when {
            rawHost in YOUTUBE_MATCH_WEB_HOSTS -> extractYoutubeWebMatchId(normalizedPath, rawQuery)
            rawHost in YOUTUBE_MATCH_SHORT_HOSTS ->
                normalizedPath
                    .removePrefix("/")
                    .split('/')
                    .firstOrNull()
                    ?.takeIf(::isValidYoutubeVideoId)
            else -> null
        }
    return videoId?.let { "https://youtube.com/watch?v=$it" }
}

private fun extractYoutubeWebMatchId(normalizedPath: String, rawQuery: String?): String? {
    if (normalizedPath == "/watch") {
        return extractYoutubeWatchId(rawQuery)
    }
    val segments = normalizedPath.removePrefix("/").split('/')
    val prefix = segments.getOrNull(0)
    val candidate = segments.getOrNull(1)
    return candidate?.takeIf {
        prefix in YOUTUBE_MATCH_PATH_PREFIXES && isValidYoutubeVideoId(it)
    }
}

private fun extractYoutubeWatchId(rawQuery: String?): String? {
    if (rawQuery.isNullOrEmpty()) return null
    return rawQuery
        .split('&')
        .asSequence()
        .mapNotNull { seg ->
            val eqIdx = seg.indexOf('=')
            val rawKey = if (eqIdx == -1) seg else seg.substring(0, eqIdx)
            val rawVal = if (eqIdx == -1) "" else seg.substring(eqIdx + 1)
            if (decodeFormComponent(rawKey) == "v") {
                decodeFormComponent(rawVal).takeIf(::isValidYoutubeVideoId)
            } else {
                null
            }
        }
        .firstOrNull()
}

private fun decodeFormComponent(raw: String): String = decodePercentUtf8(raw.replace('+', ' '))

private fun buildNormalizedWebMatchKey(
    split: SplitHierarchicalUrl,
    rawHost: String,
    normalizedPath: String,
): String {
    val host =
        rawHost.removePrefix("www.").takeIf { rawHost.startsWith("www.") && '.' in it } ?: rawHost
    val hasCustomPort =
        split.port != -1 && split.port != DEFAULT_HTTP_PORT && split.port != DEFAULT_HTTPS_PORT
    val portPart = if (hasCustomPort) ":${split.port}" else ""
    val normPath = normalizedPath.trimEnd('/').ifEmpty { "/" }
    val queryPart = formatNormalizedMatchQuery(split.rawQuery)
    return "https://$host$portPart$normPath$queryPart"
}

private fun canonicalArxivMatchKey(rawHost: String, normalizedPath: String): String? {
    if (rawHost !in ARXIV_MATCH_HOSTS) return null
    val rest =
        when {
            normalizedPath.startsWith("/abs/") -> normalizedPath.removePrefix("/abs/")
            normalizedPath.startsWith("/pdf/") -> normalizedPath.removePrefix("/pdf/")
            normalizedPath.startsWith("/html/") -> normalizedPath.removePrefix("/html/")
            else -> return null
        }
    val trimmed = rest.trim('/')
    val withoutPdf =
        if (trimmed.length > PDF_SUFFIX_LEN && trimmed.endsWith(".pdf", ignoreCase = true)) {
            trimmed.substring(0, trimmed.length - PDF_SUFFIX_LEN)
        } else {
            trimmed
        }
    val versionless = withoutPdf.replace(ARXIV_VERSION_REGEX, "").ifEmpty { withoutPdf }
    return if (isValidArxivId(versionless)) "https://arxiv.org/abs/$versionless" else null
}

private fun formatNormalizedMatchQuery(rawQuery: String?): String {
    if (rawQuery.isNullOrEmpty()) return ""
    val encoded = percentEncodeUrlText(rawQuery, SPECIAL_QUERY_SAFE)
    val kept =
        encoded
            .split('&')
            .asSequence()
            .filter { it.isNotEmpty() }
            .map { seg ->
                val eqIdx = seg.indexOf('=')
                if (eqIdx == -1) {
                    seg to null
                } else {
                    seg.substring(0, eqIdx) to seg.substring(eqIdx + 1)
                }
            }
            .filterNot { (k, v) -> isTrackingQueryParam(k, v) }
            .sortedWith(
                compareBy<Pair<String, String?>> { it.first }
                    .thenBy { it.second != null }
                    .thenBy { it.second ?: "" }
            )
            .toList()
    if (kept.isEmpty()) return ""
    val joined =
        kept.joinToString("&") { (k, v) ->
            if (v != null) "$k=$v" else k
        }
    return "?$joined"
}

private fun isTrackingQueryParam(rawKey: String, rawValue: String?): Boolean {
    val keyLower = decodePercentUtf8(rawKey).trim().lowercase(Locale.ROOT)
    if (keyLower.isEmpty()) return false
    if (keyLower.startsWith("utm_") || keyLower in TRACKING_QUERY_KEYS) {
        return true
    }
    if (keyLower == "ref") {
        val valLower = rawValue?.let { decodePercentUtf8(it).trim().lowercase(Locale.ROOT) }
        return valLower.isNullOrEmpty() ||
            valLower in TRACKING_REF_VALUES ||
            valLower.startsWith("hn") ||
            valLower.startsWith("rss") ||
            valLower.startsWith("feed")
    }
    return false
}
