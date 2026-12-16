package com.grayvines.roche.core

import uniffi.roche_core_ffi.feedExtractHtmlFaviconUrls
import uniffi.roche_core_ffi.urlExtractAllImagesFromHtml
import uniffi.roche_core_ffi.urlExtractCleanDomain
import uniffi.roche_core_ffi.urlExtractFirstImageFromHtml
import uniffi.roche_core_ffi.urlIsEmojiImage
import uniffi.roche_core_ffi.urlIsFeedProxyHost
import uniffi.roche_core_ffi.urlIsNonThumbnail
import uniffi.roche_core_ffi.urlIsSvgFavicon
import uniffi.roche_core_ffi.urlIsValidRasterFaviconResponse
import uniffi.roche_core_ffi.urlResolveAndValidateFavicon
import uniffi.roche_core_ffi.urlResolveArticleImage
import uniffi.roche_core_ffi.urlResolveFallbackFavicon
import uniffi.roche_core_ffi.urlResolveFaviconCandidates
import uniffi.roche_core_ffi.urlResolveOriginFavicon
import uniffi.roche_core_ffi.urlUpgradeHttpDefaultPortToHttps

internal fun extractCleanDomain(rawUrl: String): String = urlExtractCleanDomain(rawUrl)

internal fun resolveOriginFaviconUrl(rawUrl: String): String? = urlResolveOriginFavicon(rawUrl)

internal fun resolveFallbackFaviconUrl(rawUrl: String): String? = urlResolveFallbackFavicon(rawUrl)

internal fun resolveAndValidateFaviconUrl(rawUrl: String, baseUrl: String? = null): String? =
    urlResolveAndValidateFavicon(rawUrl, baseUrl)

internal fun isSvgFaviconUrl(url: String): Boolean = urlIsSvgFavicon(url)

internal fun isFeedProxyHost(host: String): Boolean = urlIsFeedProxyHost(host)

internal fun isValidRasterFaviconResponse(contentType: String?, bytes: ByteArray): Boolean =
    urlIsValidRasterFaviconResponse(contentType, bytes)

internal fun upgradeHttpDefaultPortToHttps(rawUrl: String): String? =
    urlUpgradeHttpDefaultPortToHttps(rawUrl)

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

internal fun isEmojiImageUrl(url: String): Boolean = urlIsEmojiImage(url)

internal fun isNonThumbnailUrl(url: String): Boolean = urlIsNonThumbnail(url)

internal fun resolveArticleImageUrl(rawUrl: String, baseUrl: String? = null): String? =
    urlResolveArticleImage(rawUrl, baseUrl)

internal fun extractFirstImageUrlFromHtml(html: String?, baseUrl: String? = null): String? =
    html?.let {
        urlExtractFirstImageFromHtml(it, baseUrl)
    }

internal fun extractAllImageUrlsFromHtml(html: String?, baseUrl: String? = null): List<String> =
    html?.let { urlExtractAllImagesFromHtml(it, baseUrl) }.orEmpty()
