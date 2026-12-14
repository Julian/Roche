package com.grayvines.roche.core

import uniffi.roche_core_ffi.urlExtractAllImagesFromHtml
import uniffi.roche_core_ffi.urlExtractCleanDomain
import uniffi.roche_core_ffi.urlExtractFirstImageFromHtml
import uniffi.roche_core_ffi.urlIsEmojiImage
import uniffi.roche_core_ffi.urlIsNonThumbnail
import uniffi.roche_core_ffi.urlResolveArticleImage
import uniffi.roche_core_ffi.urlResolveFallbackFavicon
import uniffi.roche_core_ffi.urlResolveOriginFavicon

internal fun extractCleanDomain(rawUrl: String): String = urlExtractCleanDomain(rawUrl)

internal fun resolveOriginFaviconUrl(rawUrl: String): String? = urlResolveOriginFavicon(rawUrl)

internal fun resolveFallbackFaviconUrl(rawUrl: String): String? = urlResolveFallbackFavicon(rawUrl)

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
