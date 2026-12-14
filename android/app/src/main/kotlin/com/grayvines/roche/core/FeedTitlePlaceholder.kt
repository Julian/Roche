package com.grayvines.roche.core

import uniffi.roche_core_ffi.feedCleanNonPlaceholderTitle
import uniffi.roche_core_ffi.feedIsPlaceholderTitle
import uniffi.roche_core_ffi.feedIsSyncPlaceholderTitle
import uniffi.roche_core_ffi.feedIsUrlPlaceholderTitle
import uniffi.roche_core_ffi.feedResolveSubscribedTitle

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
