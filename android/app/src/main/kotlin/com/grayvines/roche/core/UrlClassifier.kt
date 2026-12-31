package com.grayvines.roche.core

import java.util.Locale
import uniffi.roche_core_ffi.urlCanonicalizeYoutubeWeb
import uniffi.roche_core_ffi.urlExtractHostTitle
import uniffi.roche_core_ffi.urlExtractYoutubeFeedChannelId
import uniffi.roche_core_ffi.urlExtractYoutubePlaylistId
import uniffi.roche_core_ffi.urlExtractYoutubeVideoId
import uniffi.roche_core_ffi.urlInferContentType
import uniffi.roche_core_ffi.urlInferFeedType
import uniffi.roche_core_ffi.urlIsArxiv
import uniffi.roche_core_ffi.urlIsArxivPaper
import uniffi.roche_core_ffi.urlIsBareYoutubeHandle
import uniffi.roche_core_ffi.urlIsDirectAudio
import uniffi.roche_core_ffi.urlIsDirectFeed
import uniffi.roche_core_ffi.urlIsDirectVideo
import uniffi.roche_core_ffi.urlIsLikelyFeed
import uniffi.roche_core_ffi.urlIsSubscriptionWrapper
import uniffi.roche_core_ffi.urlIsYoutube
import uniffi.roche_core_ffi.urlIsYoutubeChannelId
import uniffi.roche_core_ffi.urlIsYoutubeChannelOrFeed
import uniffi.roche_core_ffi.urlIsYoutubeFeed
import uniffi.roche_core_ffi.urlUnwrapFeedSubscription

internal const val DEFAULT_SAVED_HOST = "Saved Link"
private const val YOUTUBE_FEED_URL_PREFIX = "https://www.youtube.com/feeds/videos.xml?channel_id="
private const val YOUTUBE_PLAYLIST_FEED_PREFIX =
    "https://www.youtube.com/feeds/videos.xml?playlist_id="

internal fun normalizeTagName(raw: String): String =
    raw.replace(",", "").trim().lowercase(Locale.ROOT).trimStart('#')

internal fun parseTagCsv(tagCsv: String): List<String> =
    tagCsv.split(',').map { normalizeTagName(it) }.filter { it.isNotBlank() }.distinct()

internal fun isYoutubeChannelId(value: String): Boolean = urlIsYoutubeChannelId(value)

internal fun isBareYoutubeHandle(value: String): Boolean = urlIsBareYoutubeHandle(value)

internal fun canonicalYoutubeWatchUrl(videoId: String): String =
    "https://www.youtube.com/watch?v=${videoId.trim()}"

internal fun canonicalizeYoutubeWebUrl(rawUrl: String): String = urlCanonicalizeYoutubeWeb(rawUrl)

internal fun buildYoutubeChannelUrl(channelId: String): String =
    "https://www.youtube.com/channel/${channelId.trim()}"

internal fun extractYoutubeFeedChannelId(url: String): String? = urlExtractYoutubeFeedChannelId(url)

internal fun buildYoutubeChannelFeedUrl(channelId: String): String =
    "$YOUTUBE_FEED_URL_PREFIX${channelId.trim()}"

internal fun extractYoutubePlaylistId(rawUrl: String): String? = urlExtractYoutubePlaylistId(rawUrl)

internal fun buildYoutubePlaylistFeedUrl(playlistId: String): String =
    "$YOUTUBE_PLAYLIST_FEED_PREFIX${playlistId.trim()}"

internal fun buildYoutubePlaylistUrl(playlistId: String): String =
    "https://www.youtube.com/playlist?list=${playlistId.trim()}"

internal fun deriveYoutubeFeedExternalUrl(feedUrl: String): String? =
    extractYoutubeFeedChannelId(feedUrl)?.let(::buildYoutubeChannelUrl)
        ?: extractYoutubePlaylistId(feedUrl)?.let(::buildYoutubePlaylistUrl)

internal fun resolveFeedExternalUrl(feedUrl: String, siteUrl: String?): String {
    val cleanSite = siteUrl?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanSite != null && !isYoutubeFeedUrl(cleanSite)) {
        return if (isYoutubeUrl(cleanSite)) canonicalizeYoutubeWebUrl(cleanSite) else cleanSite
    }
    return cleanSite?.let(::deriveYoutubeFeedExternalUrl)
        ?: deriveYoutubeFeedExternalUrl(feedUrl)
        ?: cleanSite
        ?: feedUrl
}

internal fun resolveFeedExternalLabel(resolvedUrl: String): String =
    when {
        extractYoutubePlaylistId(resolvedUrl) != null -> "Open Playlist on YouTube ↗"
        isYoutubeUrl(resolvedUrl) -> "Open on YouTube ↗"
        else -> "Open Feed / Site URL ↗"
    }

internal fun isYoutubeChannelOrFeed(rawInput: String): Boolean = urlIsYoutubeChannelOrFeed(rawInput)

internal fun isArxivUrl(url: String): Boolean = urlIsArxiv(url)

internal fun isArxivPaperUrl(url: String): Boolean = urlIsArxivPaper(url)

internal fun isYoutubeUrl(url: String): Boolean = urlIsYoutube(url)

internal fun isYoutubeFeedUrl(url: String): Boolean = urlIsYoutubeFeed(url)

internal fun extractYoutubeVideoId(url: String): String? = urlExtractYoutubeVideoId(url)

internal fun isDirectFeedUrl(url: String): Boolean = urlIsDirectFeed(url)

internal fun isLikelyFeedUrl(url: String): Boolean = urlIsLikelyFeed(url)

internal fun unwrapFeedSubscriptionUrl(rawUrl: String): String? = urlUnwrapFeedSubscription(rawUrl)

internal fun isSubscriptionWrapperUrl(rawUrl: String): Boolean = urlIsSubscriptionWrapper(rawUrl)

internal fun inferFeedTypeWireValue(url: String): String = urlInferFeedType(url)

internal fun isDirectAudioUrl(url: String): Boolean = urlIsDirectAudio(url)

internal fun isDirectVideoUrl(url: String): Boolean = urlIsDirectVideo(url)

internal fun inferContentTypeWireValue(url: String): String = urlInferContentType(url)

internal fun extractHostTitle(url: String): String = urlExtractHostTitle(url)
