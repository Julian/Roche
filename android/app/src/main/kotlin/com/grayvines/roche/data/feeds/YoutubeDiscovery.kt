@file:Suppress("TooManyFunctions")

package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.coreJson
import com.grayvines.roche.core.extractYoutubeChannelId
import com.grayvines.roche.core.extractYoutubeFeedChannelId
import com.grayvines.roche.core.extractYoutubePlaylistId
import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.formatDurationSecondsLabel
import com.grayvines.roche.core.isHttpsUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.isYoutubeChannelId
import com.grayvines.roche.core.isYoutubeUrl
import java.util.Locale
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3_600L
private const val MS_PER_SECOND = 1_000L
private const val ISO_HOURS_GROUP = 1
private const val ISO_MINUTES_GROUP = 2
private const val ISO_SECONDS_GROUP = 3
private const val ATTR_CONTENT = "content"
private const val ATTR_HREF = "href"

private val YT_EXTERNAL_ID_REGEX = Regex(""""externalId"\s*:\s*"(UC[A-Za-z0-9_-]{22})"""")
private val YT_BROWSE_ID_REGEX = Regex(""""browseId"\s*:\s*"(UC[A-Za-z0-9_-]{22})"""")
private val YT_CHANNEL_ID_JSON_REGEX = Regex(""""channelId"\s*:\s*"(UC[A-Za-z0-9_-]{22})"""")
private val YT_EXT_CHANNEL_ID_REGEX = Regex(""""externalChannelId"\s*:\s*"(UC[A-Za-z0-9_-]{22})"""")
private val YT_OWNER_CHANNEL_NAME_REGEX =
    Regex(""""ownerChannelName"\s*:\s*"((?:\\.|[^"\\]){1,200})"""")
private val ISO_DURATION_REGEX =
    Regex("""^PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?$""", RegexOption.IGNORE_CASE)
private val META_DURATION_TAG_REGEX =
    Regex(
        """<meta\b[^>]*\bitemprop\s*=\s*(?:["']duration["']|duration\b)[^>]*>""",
        RegexOption.IGNORE_CASE,
    )
private val META_CONTENT_ATTR_REGEX =
    Regex("""\bcontent\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+))""", RegexOption.IGNORE_CASE)
private val LENGTH_SECONDS_REGEX = Regex(""""lengthSeconds"\s*:\s*"(\d+)"""")
private val APPROX_DURATION_MS_REGEX = Regex(""""approxDurationMs"\s*:\s*"(\d+)"""")
private val BLOCK_HTML_TAG_REGEX =
    Regex(
        """<\s*/?\s*(?:p|div|br|ul|ol|li|h[1-6]|blockquote|pre|table)\b""",
        RegexOption.IGNORE_CASE,
    )
private val BLANK_LINE_SPLIT_REGEX = Regex("""\n[ \t]*\n+""")
private val INLINE_URL_REGEX = Regex("""https?://[^\s<>"]+""")
private val TRAILING_URL_PUNCTUATION = setOf('.', ',', ';', ':', '!', '?', ')', ']')

internal fun extractYoutubeHtmlChannelId(
    doc: Document,
    rawHtml: String,
    pageUrl: String,
): String? =
    if (extractYoutubeVideoId(pageUrl) != null) {
        extractVideoPageChannelId(doc, rawHtml)
    } else {
        extractChannelPageChannelId(doc, rawHtml)
    }

private fun extractVideoPageChannelId(doc: Document, rawHtml: String): String? =
    doc.selectFirst("meta[itemprop=channelId]")
        ?.attr(ATTR_CONTENT)
        ?.trim()
        ?.takeIf(::isYoutubeChannelId)
        ?: extractRssLinkChannelId(doc)
        ?: YT_CHANNEL_ID_JSON_REGEX.find(rawHtml)
            ?.groupValues
            ?.getOrNull(1)
            ?.takeIf(::isYoutubeChannelId)
        ?: YT_EXT_CHANNEL_ID_REGEX.find(rawHtml)
            ?.groupValues
            ?.getOrNull(1)
            ?.takeIf(::isYoutubeChannelId)

private fun extractChannelPageChannelId(doc: Document, rawHtml: String): String? {
    val fromAlternate = extractRssLinkChannelId(doc)
    val fromCanonical =
        doc.selectFirst("link[rel=canonical]")?.absUrl(ATTR_HREF)?.let {
            extractYoutubeChannelId(it, matchPathOnly = true)
        }
    val fromIdentifier =
        doc.selectFirst("meta[itemprop=identifier], meta[itemprop=channelId]")
            ?.attr(ATTR_CONTENT)
            ?.trim()
            ?.takeIf(::isYoutubeChannelId)
    val fromOgUrl =
        doc.selectFirst("meta[property=og:url]")?.attr(ATTR_CONTENT)?.let {
            extractYoutubeChannelId(it, matchPathOnly = true)
        }
    val fromExternalId =
        YT_EXTERNAL_ID_REGEX.find(rawHtml)?.groupValues?.getOrNull(1)?.takeIf(::isYoutubeChannelId)
    val fromBrowseId =
        YT_BROWSE_ID_REGEX.find(rawHtml)?.groupValues?.getOrNull(1)?.takeIf(::isYoutubeChannelId)
    return fromAlternate
        ?: fromCanonical
        ?: fromIdentifier
        ?: fromOgUrl
        ?: fromExternalId
        ?: fromBrowseId
}

private fun extractRssLinkChannelId(doc: Document): String? =
    doc.select("link[rel=alternate][href]").firstNotNullOfOrNull { link ->
        val type = link.attr("type").lowercase(Locale.ROOT).substringBefore(';').trim()
        val href = link.absUrl(ATTR_HREF).trim()
        if (type == "application/rss+xml" || type == "application/atom+xml") {
            extractYoutubeFeedChannelId(href)
        } else {
            null
        }
    }

private fun isYoutubeChannelPageUrl(pageUrl: String): Boolean =
    isYoutubeUrl(pageUrl) &&
        extractYoutubeVideoId(pageUrl) == null &&
        extractYoutubePlaylistId(pageUrl) == null

internal fun extractYoutubeChannelAvatar(doc: Document, pageUrl: String): String? {
    if (!isYoutubeChannelPageUrl(pageUrl)) {
        return null
    }
    return doc.selectFirst("meta[property=og:image]")?.absUrl(ATTR_CONTENT)?.trim()?.takeIf {
        isHttpsUrl(it) && isSyncablePublicUrl(it)
    }
}

internal fun extractYoutubeChannelAvatar(rawHtml: String, pageUrl: String): String? {
    if (!isYoutubeChannelPageUrl(pageUrl) || !rawHtml.contains("og:image", ignoreCase = true)) {
        return null
    }
    return extractYoutubeChannelAvatar(Jsoup.parse(rawHtml, pageUrl), pageUrl)
}

internal fun extractYoutubeChannelTitle(
    doc: Document,
    rawHtml: String,
    pageUrl: String,
): String? {
    if (extractYoutubeHtmlChannelId(doc, rawHtml, pageUrl) == null) return null
    return if (extractYoutubeVideoId(pageUrl) != null) {
        extractVideoPageChannelTitle(doc, rawHtml)
    } else if (isYoutubeChannelPageUrl(pageUrl)) {
        extractChannelPageTitle(doc, rawHtml)
    } else {
        null
    }
}

private fun extractVideoPageChannelTitle(doc: Document, rawHtml: String): String? {
    val fromVideoDetails = extractYoutubeJsonObjectField(rawHtml, "videoDetails", "author")
    val fromOwner = decodeYoutubeJsonTitleMatch(YT_OWNER_CHANNEL_NAME_REGEX.find(rawHtml))
    val fromAuthorLink =
        doc.select("[itemprop=author] link[itemprop=name][content]").firstNotNullOfOrNull {
            cleanYoutubeChannelTitle(it.attr(ATTR_CONTENT))
        }
    val fromLink =
        doc.select("link[itemprop=name][content]").firstNotNullOfOrNull {
            cleanYoutubeChannelTitle(it.attr(ATTR_CONTENT))
        }
    return fromVideoDetails ?: fromOwner ?: fromAuthorLink ?: fromLink
}

private fun extractChannelPageTitle(doc: Document, rawHtml: String): String? {
    val fromMetaJson = extractYoutubeJsonObjectField(rawHtml, "channelMetadataRenderer", "title")
    val fromOg =
        doc.select("meta[property=og:title]").firstNotNullOfOrNull {
            cleanYoutubeChannelTitle(it.attr(ATTR_CONTENT))
        }
    val fromItemprop =
        doc.select("meta[itemprop=name]").firstNotNullOfOrNull {
            cleanYoutubeChannelTitle(it.attr(ATTR_CONTENT))
        }
    val fromMetaTitle =
        doc.select("meta[name=title]").firstNotNullOfOrNull {
            cleanYoutubeChannelTitle(it.attr(ATTR_CONTENT))
        }
    return fromMetaJson ?: fromOg ?: fromItemprop ?: fromMetaTitle
}

private fun extractYoutubeJsonObjectField(
    rawHtml: String,
    objectKey: String,
    fieldKey: String,
): String? {
    val needle = "\"$objectKey\""
    var searchFrom = 0
    var result: String? = null
    while (result == null && searchFrom < rawHtml.length) {
        val found = rawHtml.indexOf(needle, startIndex = searchFrom)
        if (found < 0) {
            searchFrom = rawHtml.length
        } else {
            val braceIdx = findJsonObjectBraceAfterKey(rawHtml, found + needle.length)
            result = braceIdx?.let { parseJsonObjectStringField(rawHtml, it, fieldKey) }
            searchFrom = found + needle.length
        }
    }
    return result
}

private fun findJsonObjectBraceAfterKey(source: String, afterKeyIdx: Int): Int? {
    var idx = afterKeyIdx
    while (idx < source.length && source[idx].isWhitespace()) idx++
    if (idx >= source.length || source[idx] != ':') return null
    idx++
    while (idx < source.length && source[idx].isWhitespace()) idx++
    return idx.takeIf { it < source.length && source[it] == '{' }
}

private fun parseJsonObjectStringField(
    source: String,
    braceIdx: Int,
    fieldKey: String,
): String? {
    val objJson = scanBalancedJsonObject(source, braceIdx) ?: return null
    val parsed = runCatching { coreJson.parseToJsonElement(objJson) }.getOrNull() as? JsonObject
    val rawValue = (parsed?.get(fieldKey) as? JsonPrimitive)?.contentOrNull ?: return null
    return cleanYoutubeChannelTitle(rawValue)
}

private fun decodeYoutubeJsonTitleMatch(match: MatchResult?): String? {
    val rawEscaped = match?.groupValues?.getOrNull(1) ?: return null
    val decoded = runCatching {
        coreJson.decodeFromString(String.serializer(), "\"$rawEscaped\"")
    }
        .getOrNull()
    return decoded?.let(::cleanYoutubeChannelTitle)
}

internal fun cleanYoutubeChannelTitle(raw: String): String? {
    val stripped = raw.trim().removeSuffix(" - YouTube").trim()
    val isGeneric =
        stripped.isEmpty() ||
            stripped.equals("YouTube", ignoreCase = true) ||
            stripped.equals("YouTube Channel", ignoreCase = true) ||
            stripped.equals("YouTube Playlist", ignoreCase = true)
    return if (isGeneric) null else stripped
}

internal fun extractVideoDurationFromHtml(rawHtml: String, pageUrl: String = ""): String? =
    extractVideoDurationRaw(rawHtml)
        ?: if (rawHtml.contains("duration", ignoreCase = true)) {
            extractVideoDurationLabel(Jsoup.parse(rawHtml, pageUrl), rawHtml)
        } else {
            null
        }

internal fun extractVideoDurationLabel(doc: Document, rawHtml: String): String? =
    extractVideoDurationRaw(rawHtml)
        ?: doc.selectFirst("meta[itemprop=duration]")
            ?.attr(ATTR_CONTENT)
            ?.let(::parseIso8601DurationSeconds)
            ?.let(::formatDurationSecondsLabel)

private fun extractVideoDurationRaw(rawHtml: String): String? {
    if (rawHtml.isEmpty()) return null
    val seconds =
        extractRawMetaDurationSec(rawHtml)
            ?: LENGTH_SECONDS_REGEX.find(rawHtml)?.groupValues?.getOrNull(1)?.toLongOrNull()
            ?: APPROX_DURATION_MS_REGEX.find(rawHtml)
                ?.groupValues
                ?.getOrNull(1)
                ?.toLongOrNull()
                ?.div(MS_PER_SECOND)
            ?: return null
    return formatDurationSecondsLabel(seconds)
}

private fun extractRawMetaDurationSec(rawHtml: String): Long? {
    val metaTag = META_DURATION_TAG_REGEX.find(rawHtml)?.value ?: return null
    val contentMatch = META_CONTENT_ATTR_REGEX.find(metaTag) ?: return null
    val rawValue =
        contentMatch.groupValues[1]
            .ifEmpty { contentMatch.groupValues[2] }
            .ifEmpty { contentMatch.groupValues[3] }
    return parseIso8601DurationSeconds(rawValue)
}

internal fun parseIso8601DurationSeconds(raw: String): Long? {
    val trimmed = raw.trim()
    val match = ISO_DURATION_REGEX.matchEntire(trimmed) ?: return null
    val hours = match.groupValues[ISO_HOURS_GROUP].toLongOrNull() ?: 0L
    val minutes = match.groupValues[ISO_MINUTES_GROUP].toLongOrNull() ?: 0L
    val seconds = match.groupValues[ISO_SECONDS_GROUP].toLongOrNull() ?: 0L
    val total = hours * SECONDS_PER_HOUR + minutes * SECONDS_PER_MINUTE + seconds
    return total.takeIf { it > 0L }
}

internal fun formatPlainDescToHtml(rawText: String): String {
    val trimmed = rawText.trim()
    if (trimmed.isEmpty() || BLOCK_HTML_TAG_REGEX.containsMatchIn(trimmed)) {
        return rawText
    }
    val normalized = trimmed.replace("\r\n", "\n").replace('\r', '\n')
    val paragraphs =
        normalized.split(BLANK_LINE_SPLIT_REGEX).map { it.trim() }.filter { it.isNotEmpty() }
    if (paragraphs.isEmpty()) return rawText
    return paragraphs.joinToString("\n") { paragraph ->
        val htmlBody =
            paragraph.split('\n').joinToString("<br/>") { line -> escapeAndLinkifyLine(line) }
        "<p>$htmlBody</p>"
    }
}

private fun escapeAndLinkifyLine(line: String): String {
    val out = StringBuilder(line.length)
    var cursor = 0
    for (match in INLINE_URL_REGEX.findAll(line)) {
        if (match.range.first > cursor) {
            out.append(escapeHtmlText(line.substring(cursor, match.range.first)))
        }
        val rawUrl = match.value
        val cleanUrl = rawUrl.trimEnd { it in TRAILING_URL_PUNCTUATION }
        val suffix = rawUrl.substring(cleanUrl.length)
        if (cleanUrl.isNotEmpty() && isSyncablePublicUrl(cleanUrl)) {
            val escapedUrl = escapeHtmlText(cleanUrl)
            out.append("<a href=\"")
                .append(escapedUrl)
                .append("\">")
                .append(escapedUrl)
                .append("</a>")
        } else {
            out.append(escapeHtmlText(cleanUrl))
        }
        if (suffix.isNotEmpty()) {
            out.append(escapeHtmlText(suffix))
        }
        cursor = match.range.last + 1
    }
    if (cursor < line.length) {
        out.append(escapeHtmlText(line.substring(cursor)))
    }
    return out.toString()
}

private fun escapeHtmlText(text: String): String =
    buildString(text.length) {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }
