package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.formatDurationSecondsLabel
import org.jsoup.nodes.Document
import uniffi.roche_core_ffi.youtubeCleanChannelTitle
import uniffi.roche_core_ffi.youtubeExtractHtmlChannelAvatar
import uniffi.roche_core_ffi.youtubeExtractHtmlChannelId
import uniffi.roche_core_ffi.youtubeExtractHtmlChannelTitle
import uniffi.roche_core_ffi.youtubeExtractVideoDurationSecs
import uniffi.roche_core_ffi.youtubeFormatPlainDescriptionHtml
import uniffi.roche_core_ffi.youtubeParseIso8601DurationSecs

internal fun extractYoutubeHtmlChannelId(
    doc: Document,
    rawHtml: String,
    pageUrl: String,
): String? =
    youtubeExtractHtmlChannelId(
        rawHtml = rawHtml.ifBlank { doc.outerHtml() },
        pageUrl = pageUrl,
    )

internal fun extractYoutubeChannelAvatar(doc: Document, pageUrl: String): String? =
    youtubeExtractHtmlChannelAvatar(rawHtml = doc.outerHtml(), pageUrl = pageUrl)

internal fun extractYoutubeChannelAvatar(rawHtml: String, pageUrl: String): String? =
    youtubeExtractHtmlChannelAvatar(rawHtml = rawHtml, pageUrl = pageUrl)

internal fun extractYoutubeChannelTitle(
    doc: Document,
    rawHtml: String,
    pageUrl: String,
): String? =
    youtubeExtractHtmlChannelTitle(
        rawHtml = rawHtml.ifBlank { doc.outerHtml() },
        pageUrl = pageUrl,
    )

internal fun cleanYoutubeChannelTitle(raw: String): String? = youtubeCleanChannelTitle(raw)

internal fun extractVideoDurationFromHtml(rawHtml: String, pageUrl: String = ""): String? {
    if (rawHtml.isBlank() && pageUrl.isBlank()) return null
    return youtubeExtractVideoDurationSecs(rawHtml)?.let(::formatDurationSecondsLabel)
}

internal fun extractVideoDurationLabel(doc: Document, rawHtml: String): String? =
    youtubeExtractVideoDurationSecs(rawHtml.ifBlank { doc.outerHtml() })
        ?.let(::formatDurationSecondsLabel)

internal fun parseIso8601DurationSeconds(raw: String): Long? = youtubeParseIso8601DurationSecs(raw)

internal fun formatPlainDescToHtml(rawText: String): String =
    youtubeFormatPlainDescriptionHtml(rawText)
