package com.grayvines.roche.core

import java.util.Locale

internal fun isUrlPlaceholderFeedTitle(title: String?, feedUrl: String): Boolean {
    val trimmed = title?.trim().orEmpty()
    if (trimmed.isEmpty()) return true
    if (
        trimmed.equals("YouTube Channel", ignoreCase = true) ||
            trimmed.equals("YouTube Playlist", ignoreCase = true)
    ) {
        return true
    }
    val cleanFeedUrl = feedUrl.trim()
    if (cleanFeedUrl.isNotEmpty() && trimmed.equals(cleanFeedUrl, ignoreCase = true)) {
        return true
    }
    val feedChannelId = extractYoutubeFeedChannelId(cleanFeedUrl)
    if (isYoutubeChannelId(trimmed) && feedChannelId == trimmed) {
        return true
    }
    return isHttpOrHttpsUrl(trimmed) &&
        matchesFeedUrlOrYoutubeTarget(trimmed, cleanFeedUrl, feedChannelId)
}

internal fun isSyncPlaceholderFeedTitle(title: String?, feedUrl: String): Boolean {
    val trimmed = title?.trim().orEmpty()
    if (isUrlPlaceholderFeedTitle(trimmed, feedUrl)) return true
    val feedHost = extractNormalizedUrlHost(feedUrl) ?: return false
    if (feedHost !in YOUTUBE_HOSTS) return false
    val normalizedTitle = trimmed.lowercase(Locale.ROOT).trimEnd('.')
    return normalizedTitle in YOUTUBE_HOSTS
}

internal fun isPlaceholderFeedTitle(title: String?, feedUrl: String): Boolean {
    if (isSyncPlaceholderFeedTitle(title, feedUrl)) return true
    val trimmed = title?.trim().orEmpty()
    val host = extractNormalizedUrlHost(feedUrl) ?: return false
    return trimmed.equals(host, ignoreCase = true) ||
        trimmed.equals(host.removePrefix("www."), ignoreCase = true)
}

private fun matchesFeedUrlOrYoutubeTarget(
    trimmedTitleUrl: String,
    cleanFeedUrl: String,
    feedChannelId: String?,
): Boolean {
    val canonTitle = canonicalizeSyncUrl(trimmedTitleUrl)
    val canonFeed = canonicalizeSyncUrl(cleanFeedUrl)
    if (canonTitle.isNotEmpty() && canonTitle.trimEnd('/') == canonFeed.trimEnd('/')) {
        return true
    }
    val titleMatchKey = canonicalizeUrlMatchKey(trimmedTitleUrl)
    val feedMatchKey = canonicalizeUrlMatchKey(cleanFeedUrl)
    if (titleMatchKey != null && titleMatchKey == feedMatchKey) {
        return true
    }
    if (feedChannelId != null && extractYoutubeFeedChannelId(trimmedTitleUrl) == feedChannelId) {
        return true
    }
    val feedPlaylistId = extractYoutubePlaylistId(cleanFeedUrl)
    return feedPlaylistId != null && extractYoutubePlaylistId(trimmedTitleUrl) == feedPlaylistId
}

internal fun cleanNonPlaceholderTitle(
    rawTitle: String?,
    primaryUrl: String,
    secondaryUrl: String = primaryUrl,
): String? =
    rawTitle?.trim()?.takeIf {
        it.isNotEmpty() &&
            !isUrlPlaceholderFeedTitle(it, primaryUrl) &&
            !isUrlPlaceholderFeedTitle(it, secondaryUrl)
    }

internal fun resolveSubscribedFeedTitle(
    existingTitle: String,
    existingUrl: String,
    cleanTitleOverride: String?,
    fallbackTitle: String,
): String =
    when {
        cleanTitleOverride != null -> cleanTitleOverride
        isPlaceholderFeedTitle(existingTitle, existingUrl) &&
            !isPlaceholderFeedTitle(fallbackTitle, existingUrl) -> fallbackTitle
        else -> existingTitle
    }
