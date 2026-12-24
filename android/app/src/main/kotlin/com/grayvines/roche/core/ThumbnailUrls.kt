package com.grayvines.roche.core

import uniffi.roche_core_ffi.dearrowIsValidVideoId
import uniffi.roche_core_ffi.feedExtractHtmlFaviconUrls
import uniffi.roche_core_ffi.urlExtractAllImagesFromHtml
import uniffi.roche_core_ffi.urlExtractCleanDomain
import uniffi.roche_core_ffi.urlExtractFirstImageFromHtml
import uniffi.roche_core_ffi.urlExtractPreviewThumbnailFromHtml
import uniffi.roche_core_ffi.urlIsNonThumbnail
import uniffi.roche_core_ffi.urlIsSvgFavicon
import uniffi.roche_core_ffi.urlIsValidRasterFaviconResponse
import uniffi.roche_core_ffi.urlResolveAndValidateFavicon
import uniffi.roche_core_ffi.urlResolveFaviconCandidates
import uniffi.roche_core_ffi.urlYoutubeThumbnail

internal fun extractCleanDomain(rawUrl: String): String = urlExtractCleanDomain(rawUrl)

internal fun resolveAndValidateFaviconUrl(rawUrl: String, baseUrl: String? = null): String? =
    urlResolveAndValidateFavicon(rawUrl, baseUrl)

internal fun isSvgFaviconUrl(url: String): Boolean = urlIsSvgFavicon(url)

internal fun isValidRasterFaviconResponse(contentType: String?, bytes: ByteArray): Boolean =
    urlIsValidRasterFaviconResponse(contentType, bytes)

internal fun resolveFaviconCandidates(
    storedIconUrl: String? = null,
    siteUrl: String? = null,
    feedUrl: String? = null,
    itemUrl: String? = null,
    httpsOnly: Boolean = true,
    allowSvg: Boolean = false,
): List<String> =
    urlResolveFaviconCandidates(
        storedIconUrl = storedIconUrl,
        siteUrl = siteUrl,
        feedUrl = feedUrl,
        itemUrl = itemUrl,
        httpsOnly = httpsOnly,
        allowSvg = allowSvg,
    )

internal fun extractHtmlFaviconUrls(html: String, pageUrl: String): List<String> =
    feedExtractHtmlFaviconUrls(html, pageUrl)

internal fun selectRasterHttpsFaviconUrl(rawUrl: String?, baseUrl: String? = null): String? =
    rawUrl
        ?.let { resolveAndValidateFaviconUrl(it, baseUrl) }
        ?.takeIf { isHttpsUrl(it) && !isSvgFaviconUrl(it) }

internal fun isNonThumbnailUrl(url: String): Boolean = urlIsNonThumbnail(url)

internal fun extractFirstImageUrlFromHtml(html: String?, baseUrl: String? = null): String? =
    html?.let {
        urlExtractFirstImageFromHtml(it, baseUrl)
    }

internal fun extractAllImageUrlsFromHtml(html: String?, baseUrl: String? = null): List<String> =
    html?.let { urlExtractAllImagesFromHtml(it, baseUrl) }.orEmpty()

internal fun extractPreviewThumbnailFromHtml(html: String?, baseUrl: String? = null): String? =
    html?.let {
        urlExtractPreviewThumbnailFromHtml(it, baseUrl)
    }

internal fun youtubeThumbnailUrl(rawUrl: String?): String? =
    rawUrl?.takeIf { it.isNotBlank() }?.let { urlYoutubeThumbnail(it) }

internal fun youtubeThumbnailUrlForVideoId(videoId: String?): String? {
    val clean = videoId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return if (dearrowIsValidVideoId(clean)) {
        "https://i.ytimg.com/vi/$clean/hqdefault.jpg"
    } else {
        null
    }
}
