package com.grayvines.roche.core

import com.grayvines.roche.model.PodcastFeedSettings
import java.util.Locale
import kotlinx.serialization.json.Json
import uniffi.roche_core_ffi.FfiPodcastFeedSettings
import uniffi.roche_core_ffi.feedCleanNonPlaceholderTitle
import uniffi.roche_core_ffi.feedDecodeHtmlEntities
import uniffi.roche_core_ffi.feedIsPlaceholderTitle
import uniffi.roche_core_ffi.feedIsSyncPlaceholderTitle
import uniffi.roche_core_ffi.feedIsUrlPlaceholderTitle
import uniffi.roche_core_ffi.feedParseDurationSecs
import uniffi.roche_core_ffi.feedResolveSubscribedTitle
import uniffi.roche_core_ffi.htmlPlainText
import uniffi.roche_core_ffi.podcastMatchesEpisodeFilter
import uniffi.roche_core_ffi.podcastParseFilterTerms

private const val MAX_HTML_TAG_SCAN_CHARS = 2_048
private const val ARTICLE_WORDS_PER_MINUTE = 180
private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3_600L

private val SYNTHETIC_ARTICLE_DURATION_REGEX = Regex("""^\d+m$""")
private val SNIPPET_WHITESPACE_REGEX = Regex("""\s+""")
private val LEADING_TRUNCATED_TAG_REGEX =
    Regex(
        """^(…?\s*)(?:/[a-zA-Z][a-zA-Z0-9:-]*\s*>|(?:[a-zA-Z][a-zA-Z0-9:-]*\s+)?[a-zA-Z][a-zA-Z0-9:-]*=(?:"[^"<>]*"|'[^'<>]*')(?:\s+[a-zA-Z][a-zA-Z0-9:-]*=(?:"[^"<>]*"|'[^'<>]*'))*\s*/?>)"""
    )
private val TRAILING_TRUNCATED_TAG_REGEX =
    Regex(
        """<(?:[a-zA-Z][a-zA-Z0-9:-]*\s+[a-zA-Z][a-zA-Z0-9:-]*=[^<>…]*|/[a-zA-Z][a-zA-Z0-9:-]*)(\s*…)?$"""
    )

internal val coreJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    coerceInputValues = true
    explicitNulls = false
}

internal fun encodeCreatorsJson(creators: List<String>): String =
    coreJson.encodeToString(creators.map { it.trim() }.filter { it.isNotEmpty() })

internal fun decodeCreatorsJson(raw: String?): List<String> =
    raw?.trim()
        ?.takeIf { it.isNotEmpty() && it != "[]" }
        ?.let { text -> runCatching { coreJson.decodeFromString<List<String>>(text) }.getOrNull() }
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        .orEmpty()

internal fun decodeHtmlEntities(raw: String): String = feedDecodeHtmlEntities(raw)

internal fun extractPlainTextFromHtml(rawHtml: String): String = htmlPlainText(rawHtml)

internal fun truncatePlainTextByCodePoints(text: String, maxCodePoints: Int): String {
    if (maxCodePoints <= 0 || text.isEmpty()) return ""
    val totalCodePoints = text.codePointCount(0, text.length)
    if (totalCodePoints <= maxCodePoints) return text
    val cutIndex = text.offsetByCodePoints(0, maxCodePoints)
    return text.substring(0, cutIndex).trimEnd() + "…"
}

internal fun stripHtmlTags(raw: String): String = normalizePlainText(raw)

internal fun cleanSearchSnippetText(raw: String): String {
    if (raw.isBlank()) return ""
    val withoutTruncatedEnds =
        raw.replace(LEADING_TRUNCATED_TAG_REGEX) { match ->
                val prefix = match.groupValues[1]
                if (prefix.isNotEmpty()) "$prefix " else ""
            }
            .replace(TRAILING_TRUNCATED_TAG_REGEX) { match ->
                val ellipsis = match.groupValues[1].trim()
                if (ellipsis.isNotEmpty()) " $ellipsis" else ""
            }
    return stripInlineMathDelimiters(withoutTruncatedEnds)
        .replace(SNIPPET_WHITESPACE_REGEX, " ")
        .trim()
}

internal fun formatArticleMinutes(text: String): String {
    val wordCount = countPlainTextWords(text)
    val minutes = (wordCount / ARTICLE_WORDS_PER_MINUTE).coerceAtLeast(1)
    return "${minutes}m"
}

internal fun resolveArticleDuration(
    existingDuration: String?,
    isArticle: Boolean,
    hasExtendedContent: Boolean,
    fallbackTextSource: String,
): String? {
    if (!isArticle) return existingDuration
    val existing = existingDuration?.trim()?.takeIf { it.isNotEmpty() }
    val hasExplicitUpstreamDuration =
        existing != null && !SYNTHETIC_ARTICLE_DURATION_REGEX.matches(existing)
    if (hasExplicitUpstreamDuration) return existingDuration
    if (!hasExtendedContent) return null
    return if (fallbackTextSource.isNotBlank()) formatArticleMinutes(fallbackTextSource) else null
}

internal fun parseDurationToSecondsLong(raw: String?): Long? {
    val clean = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
    return feedParseDurationSecs(clean)
}

internal fun formatDurationSecondsLabel(seconds: Long): String? {
    if (seconds <= 0L) return null
    val hours = seconds / SECONDS_PER_HOUR
    val minutes = seconds % SECONDS_PER_HOUR / SECONDS_PER_MINUTE
    val remSeconds = seconds % SECONDS_PER_MINUTE
    return if (hours > 0L) {
        "%d:%02d:%02d".format(Locale.US, hours, minutes, remSeconds)
    } else {
        "%d:%02d".format(Locale.US, minutes, remSeconds)
    }
}

internal fun formatAudioDurationEstimate(raw: String?): String? {
    val clean = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
    val totalSeconds = parseDurationToSecondsLong(clean) ?: return clean
    val hours = totalSeconds / SECONDS_PER_HOUR
    val minutes = totalSeconds % SECONDS_PER_HOUR / SECONDS_PER_MINUTE
    return when {
        hours > 0L && minutes > 0L -> "${hours}h ${minutes}m"
        hours > 0L -> "${hours}h"
        minutes > 0L -> "${minutes}m"
        else -> "${totalSeconds}s"
    }
}

private fun countPlainTextWords(text: String): Int {
    var wordCount = 0
    var inWord = false
    var i = 0
    val len = text.length
    while (i < len) {
        val ch = text[i]
        val tagEnd = findClosingHtmlTagIndex(text, i, len)
        if (tagEnd != -1) {
            inWord = false
            i = tagEnd + 1
        } else {
            if (ch.isWhitespace()) {
                inWord = false
            } else if (!inWord) {
                inWord = true
                wordCount++
            }
            i++
        }
    }
    return wordCount
}

private fun findClosingHtmlTagIndex(text: String, start: Int, len: Int): Int {
    if (text[start] != '<' || start + 1 >= len) return -1
    val next = text[start + 1]
    val isTagStart = next.isLetter() || next == '/' || next == '!' || next == '?'
    if (!isTagStart) return -1
    val minCloseIdx = start + 2
    val maxCloseIdx = start + MAX_HTML_TAG_SCAN_CHARS
    val closeIdx = text.indexOf('>', minCloseIdx)
    return if (closeIdx in minCloseIdx..maxCloseIdx) closeIdx else -1
}

internal fun isUrlPlaceholderFeedTitle(title: String?, feedUrl: String): Boolean =
    feedIsUrlPlaceholderTitle(title, feedUrl)

internal fun isSyncPlaceholderFeedTitle(title: String?, feedUrl: String): Boolean =
    feedIsSyncPlaceholderTitle(title, feedUrl)

internal fun isPlaceholderFeedTitle(title: String?, feedUrl: String): Boolean =
    feedIsPlaceholderTitle(title, feedUrl)

internal fun cleanNonPlaceholderTitle(
    rawTitle: String?,
    primaryUrl: String,
    secondaryUrl: String = primaryUrl,
): String? = feedCleanNonPlaceholderTitle(rawTitle, primaryUrl, secondaryUrl)

internal fun resolveSubscribedFeedTitle(
    existingTitle: String,
    existingUrl: String,
    cleanTitleOverride: String?,
    fallbackTitle: String,
): String =
    feedResolveSubscribedTitle(existingTitle, existingUrl, cleanTitleOverride, fallbackTitle)

internal fun parsePodcastFilterTerms(raw: String): List<String> = podcastParseFilterTerms(raw)

internal fun matchesPodcastEpisodeFilter(
    settings: PodcastFeedSettings,
    title: String,
    durationSecs: Long?,
): Boolean =
    podcastMatchesEpisodeFilter(
        settings = settings.toFfiSettings(),
        title = title,
        durationSecs = durationSecs,
    )

internal fun PodcastFeedSettings.toFfiSettings(): FfiPodcastFeedSettings =
    FfiPodcastFeedSettings(
        autoDownloadEpisodes = autoDownloadEpisodes,
        customPlaybackSpeed = customPlaybackSpeed?.toDouble(),
        skipIntroSecs = skipIntroSecs.toLong(),
        skipEndingSecs = skipEndingSecs.toLong(),
        skipSilence = skipSilence,
        newEpisodesAction = newEpisodesAction.wireValue,
        includeFilter = includeFilter,
        excludeFilter = excludeFilter,
        minDurationSecs = minDurationSecs?.toLong(),
    )
