package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.formatDurationSecondsLabel
import uniffi.roche_core_ffi.youtubeExtractHtmlChannelAvatar
import uniffi.roche_core_ffi.youtubeExtractHtmlChannelTitle
import uniffi.roche_core_ffi.youtubeExtractVideoDurationSecs
import uniffi.roche_core_ffi.youtubeFormatPlainDescriptionHtml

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
