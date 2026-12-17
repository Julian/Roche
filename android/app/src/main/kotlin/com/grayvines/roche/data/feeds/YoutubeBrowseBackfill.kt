package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.formatDurationSecondsLabel
import com.grayvines.roche.core.formatUtcMillisIso
import java.time.Instant
import uniffi.roche_core_ffi.FfiFeedException
import uniffi.roche_core_ffi.FfiYoutubeBrowseItem
import uniffi.roche_core_ffi.youtubeBuildBrowseContinuationUrl
import uniffi.roche_core_ffi.youtubeBuildBrowsePostBody
import uniffi.roche_core_ffi.youtubeExtractHtmlChannelAvatar
import uniffi.roche_core_ffi.youtubeExtractHtmlChannelTitle
import uniffi.roche_core_ffi.youtubeExtractInnertubeApiKey
import uniffi.roche_core_ffi.youtubeExtractInnertubeClientVersion
import uniffi.roche_core_ffi.youtubeExtractVideoDurationSecs
import uniffi.roche_core_ffi.youtubeExtractYtInitialDataJson
import uniffi.roche_core_ffi.youtubeFormatPlainDescriptionHtml
import uniffi.roche_core_ffi.youtubeIsValidApiKey
import uniffi.roche_core_ffi.youtubeIsValidClientVersion
import uniffi.roche_core_ffi.youtubeIsValidContinuationToken
import uniffi.roche_core_ffi.youtubeParseBrowseContinuation
import uniffi.roche_core_ffi.youtubeParseBrowseHtml
import uniffi.roche_core_ffi.youtubeParseRelativePublishedAtEpochSecs

internal const val DEFAULT_YT_CLIENT_VERSION = "2.20260101.00.00"
private const val CONTENT_TYPE_VIDEO = "video"

internal data class YoutubeBrowsePage(
    val videos: List<ParsedFeedCandidateItem>,
    val continuation: String?,
    val apiKey: String?,
    val clientVersion: String?,
    val channelTitle: String? = null,
)

internal fun isValidYoutubeApiKey(value: String?): Boolean =
    value != null && youtubeIsValidApiKey(value)

internal fun isValidYoutubeClientVersion(value: String?): Boolean =
    value != null && youtubeIsValidClientVersion(value)

internal fun isValidYoutubeContToken(value: String?): Boolean =
    value != null && youtubeIsValidContinuationToken(value)

internal fun buildYoutubeBrowseContUrl(apiKey: String): String =
    try {
        youtubeBuildBrowseContinuationUrl(apiKey)
    } catch (err: FfiFeedException) {
        throw IllegalArgumentException(err.message ?: "Invalid YouTube API key", err)
    }

internal fun buildYoutubeBrowsePostBody(
    continuation: String,
    clientVersion: String = DEFAULT_YT_CLIENT_VERSION,
): String =
    try {
        youtubeBuildBrowsePostBody(continuation = continuation, clientVersion = clientVersion)
    } catch (err: FfiFeedException) {
        throw IllegalArgumentException(err.message ?: "Invalid YouTube continuation token", err)
    }

internal fun extractInnertubeApiKey(html: String): String? = youtubeExtractInnertubeApiKey(html)

internal fun extractInnertubeClientVersion(html: String): String? =
    youtubeExtractInnertubeClientVersion(html)

internal fun extractYtInitialDataJson(html: String): String? = youtubeExtractYtInitialDataJson(html)

internal fun parseRelativeYoutubeTime(raw: String?, now: Instant): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val epochSecs =
        youtubeParseRelativePublishedAtEpochSecs(raw = trimmed, nowEpochSecs = now.epochSecond)
            ?: return null
    return formatUtcMillisIso(Instant.ofEpochSecond(epochSecs))
}

internal fun parseYoutubeBrowseHtml(
    html: String,
    now: Instant = Instant.now(),
    isPlaylist: Boolean = false,
    defaultAuthor: String? = null,
): YoutubeBrowsePage {
    val ffiPage =
        try {
            youtubeParseBrowseHtml(
                html = html,
                nowEpochSecs = now.epochSecond,
                isPlaylist = isPlaylist,
                defaultAuthor = null,
            )
        } catch (err: FfiFeedException) {
            error(err.message ?: "Missing ytInitialData on YouTube page")
        }
    val effectiveDefaultAuthor =
        if (isPlaylist) {
            null
        } else {
            defaultAuthor?.takeIf { it.isNotBlank() } ?: ffiPage.channelTitle
        }
    return YoutubeBrowsePage(
        videos = ffiPage.items.map { it.toCandidateItem(effectiveDefaultAuthor) },
        continuation = ffiPage.continuation,
        apiKey = ffiPage.apiKey,
        clientVersion = ffiPage.clientVersion ?: DEFAULT_YT_CLIENT_VERSION,
        channelTitle = ffiPage.channelTitle,
    )
}

internal fun parseYoutubeContinuationJson(
    rawJson: String,
    now: Instant = Instant.now(),
    isPlaylist: Boolean = false,
    defaultAuthor: String? = null,
): YoutubeBrowsePage {
    val ffiPage =
        try {
            youtubeParseBrowseContinuation(
                jsonBody = rawJson,
                nowEpochSecs = now.epochSecond,
                isPlaylist = isPlaylist,
                defaultAuthor = null,
            )
        } catch (err: FfiFeedException) {
            error(err.message ?: "Invalid YouTube continuation JSON")
        }
    val effectiveDefaultAuthor = if (isPlaylist) null else defaultAuthor?.takeIf { it.isNotBlank() }
    return YoutubeBrowsePage(
        videos = ffiPage.items.map { it.toCandidateItem(effectiveDefaultAuthor) },
        continuation = ffiPage.continuation,
        apiKey = null,
        clientVersion = null,
    )
}

private fun FfiYoutubeBrowseItem.toCandidateItem(defaultAuthor: String?): ParsedFeedCandidateItem {
    val resolvedAuthor = author?.takeIf { it.isNotBlank() } ?: defaultAuthor
    val publishedAt = publishedAtEpochSecs?.let { secs ->
        formatUtcMillisIso(Instant.ofEpochSecond(secs))
    }
    return ParsedFeedCandidateItem(
        title = title.ifBlank { watchUrl },
        url = watchUrl,
        author = resolvedAuthor,
        publishedAt = publishedAt,
        summary = "",
        contentHtml = null,
        thumbnailUrl = thumbnailUrl,
        contentType = CONTENT_TYPE_VIDEO,
        duration = durationSecs?.let(::formatDurationSecondsLabel),
        authors = listOfNotNull(resolvedAuthor),
        isShort = isShort,
    )
}

internal fun extractYoutubeChannelAvatar(rawHtml: String, pageUrl: String): String? =
    youtubeExtractHtmlChannelAvatar(rawHtml = rawHtml, pageUrl = pageUrl)

internal fun extractYoutubeChannelTitle(rawHtml: String, pageUrl: String): String? =
    youtubeExtractHtmlChannelTitle(rawHtml = rawHtml, pageUrl = pageUrl)

internal fun extractVideoDurationFromHtml(rawHtml: String, pageUrl: String = ""): String? {
    if (rawHtml.isBlank() && pageUrl.isBlank()) return null
    return youtubeExtractVideoDurationSecs(rawHtml)?.let(::formatDurationSecondsLabel)
}

internal fun extractVideoDurationLabel(rawHtml: String): String? =
    youtubeExtractVideoDurationSecs(rawHtml)?.let(::formatDurationSecondsLabel)

internal fun formatPlainDescToHtml(rawText: String): String =
    youtubeFormatPlainDescriptionHtml(rawText)
