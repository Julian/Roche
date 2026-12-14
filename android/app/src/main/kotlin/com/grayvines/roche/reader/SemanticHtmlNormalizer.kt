package com.grayvines.roche.reader

import uniffi.roche_core_ffi.htmlExtractArticle
import uniffi.roche_core_ffi.htmlPreprocessSemanticFragment
import uniffi.roche_core_ffi.htmlSanitize

internal const val VIDEO_EMBED_FIGURE_CLASS = "video-embed"

internal fun sanitizeRocheHtml(rawHtml: String, baseUrl: String): String =
    htmlSanitize(rawHtml = rawHtml, baseUrl = baseUrl.trim().takeIf { it.isNotEmpty() })

internal fun extractRocheArticleHtml(rawHtml: String, baseUrl: String): String =
    htmlExtractArticle(rawHtml = rawHtml, baseUrl = baseUrl.trim().takeIf { it.isNotEmpty() })

internal fun preprocessSemanticHtmlFragment(rawHtml: String, baseUrl: String? = null): String =
    htmlPreprocessSemanticFragment(
        rawHtml = rawHtml,
        baseUrl = baseUrl?.trim()?.takeIf { it.isNotEmpty() },
    )
