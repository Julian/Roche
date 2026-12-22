package com.grayvines.roche.model

import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_SLUG
import com.grayvines.roche.core.isNonThumbnailUrl
import com.grayvines.roche.core.sanitizePublicHttpUrl
import com.grayvines.roche.core.stripInlineMathDelimiters
import java.net.URLDecoder
import java.util.Locale

enum class DisplayViewMode(
    val wireValue: String,
    val label: String,
    val menuSubtitle: String,
) {
    LIST(wireValue = "list", label = "List", menuSubtitle = "Rows & details"),
    GRID(wireValue = "grid", label = "Grid", menuSubtitle = "Artwork & titles"),
    GALLERY(wireValue = "gallery", label = "Gallery", menuSubtitle = "Pure artwork");

    companion object {
        fun fromWireValueOrNull(raw: String?): DisplayViewMode? {
            val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return entries.firstOrNull { it.wireValue.equals(clean, ignoreCase = true) }
        }
    }
}

enum class CoverAspectBucket(val ratio: Float) {
    PORTRAIT(PORTRAIT_ASPECT_RATIO),
    SQUARE(SQUARE_ASPECT_RATIO),
    LANDSCAPE(LANDSCAPE_ASPECT_RATIO),
}

internal const val INBOX_VIDEO_VIEW_MODE_SCOPE_KEY = "inbox:kind:video"
internal const val MAX_VIEW_MODE_OVERRIDES = 200
internal const val POSTER_GRID_MIN_ARTWORK_COVERAGE = 0.5f

private const val PORTRAIT_ASPECT_RATIO = 2f / 3f
private const val SQUARE_ASPECT_RATIO = 1f
private const val LANDSCAPE_ASPECT_RATIO = 16f / 9f
private const val DOMINANT_KIND_NUMERATOR = 4
private const val DOMINANT_KIND_DENOMINATOR = 5
private const val DOMINANT_ASPECT_NUMERATOR = 17
private const val DOMINANT_ASPECT_DENOMINATOR = 20
private const val TABLET_WIDTH_BREAKPOINT_DP = 600
private const val WIDE_TABLET_WIDTH_BREAKPOINT_DP = 840
private const val GRID_COLS_PHONE = 2
private const val GRID_COLS_TABLET = 3
private const val GRID_COLS_WIDE = 4
private const val GALLERY_COLS_SQUARE_PHONE = 3
private const val GALLERY_COLS_SQUARE_TABLET = 4
private const val GALLERY_COLS_SQUARE_WIDE = 5
private const val GALLERY_COLS_LANDSCAPE_PHONE = 2
private const val GALLERY_COLS_LANDSCAPE_TABLET = 3
private const val GALLERY_COLS_LANDSCAPE_WIDE = 4
private const val OVERRIDE_ENTRY_SEPARATOR = "\n"
private const val OVERRIDE_KV_SEPARATOR = '='
private const val DEFAULT_DIARY_SCOPE_SUFFIX = "default"
private val FAVICON_PATH_MARKERS =
    listOf("favicon", "apple-touch-icon", "safari-pinned-tab", "mstile-")
private val FAVICON_SERVICE_HOSTS =
    listOf("icons.duckduckgo.com", "google.com/s2/favicons", ".gstatic.com/faviconv2")

internal fun listViewModeScopeKey(collectionId: String, kind: EntryKind? = null): String {
    val cleanId = collectionId.trim()
    return if (kind != null) "list:$cleanId:${kind.wireValue}" else "list:$cleanId"
}

internal fun feedsViewModeScopeKey(feedType: FeedType?): String =
    "feeds:${feedType?.wireValue ?: "all"}"

internal fun inboxFeedViewModeScopeKey(feedId: String): String = "inbox:feed:${feedId.trim()}"

internal fun starredViewScopeKey(filterKey: String): String =
    "starred:${filterKey.trim().ifEmpty { "all" }}"

internal fun wantQueueViewScopeKey(collectionId: String): String = "queue:${collectionId.trim()}"

internal fun diaryViewScopeKey(filterKey: String): String =
    "diary:${filterKey.trim().ifEmpty { DEFAULT_DIARY_SCOPE_SUFFIX }}"

internal fun resolveInboxViewModeScopeKey(
    selectedFeedId: String?,
    activeFormatFilter: InboxFormatFilter,
): String? =
    when {
        !selectedFeedId.isNullOrBlank() -> inboxFeedViewModeScopeKey(selectedFeedId)
        activeFormatFilter == InboxFormatFilter.VIDEOS -> INBOX_VIDEO_VIEW_MODE_SCOPE_KEY
        else -> null
    }

internal fun sanitizeViewModeScopeKey(rawKey: String): String? {
    val clean = rawKey.trim()
    val valid =
        clean.isNotEmpty() &&
            clean.none { ch -> ch == OVERRIDE_KV_SEPARATOR || ch == '\n' || ch == '\r' }
    return clean.takeIf { valid }
}

internal fun normalizeViewModeOverrides(
    overrides: Map<String, DisplayViewMode>,
    maxEntries: Int = MAX_VIEW_MODE_OVERRIDES,
): Map<String, DisplayViewMode> {
    if (overrides.isEmpty() || maxEntries <= 0) return emptyMap()
    val cleaned = LinkedHashMap<String, DisplayViewMode>(overrides.size.coerceAtMost(maxEntries))
    overrides.forEach { (rawKey, mode) ->
        sanitizeViewModeScopeKey(rawKey)?.let { key -> cleaned[key] = mode }
    }
    if (cleaned.size <= maxEntries) return cleaned
    val dropCount = cleaned.size - maxEntries
    val trimmed = LinkedHashMap<String, DisplayViewMode>(maxEntries)
    cleaned.entries.drop(dropCount).forEach { (key, mode) -> trimmed[key] = mode }
    return trimmed
}

internal fun Map<String, DisplayViewMode>.withViewModeOverride(
    scopeKey: String,
    mode: DisplayViewMode,
    maxEntries: Int = MAX_VIEW_MODE_OVERRIDES,
): Map<String, DisplayViewMode> {
    val cleanKey =
        sanitizeViewModeScopeKey(scopeKey)
            ?: return normalizeViewModeOverrides(this, maxEntries = maxEntries)
    val next = LinkedHashMap<String, DisplayViewMode>(size + 1)
    forEach { (k, v) ->
        val normalized = sanitizeViewModeScopeKey(k)
        if (normalized != null && normalized != cleanKey) {
            next[normalized] = v
        }
    }
    next[cleanKey] = mode
    return normalizeViewModeOverrides(next, maxEntries = maxEntries)
}

internal fun Map<String, DisplayViewMode>.withoutViewModeOverride(
    scopeKey: String,
    maxEntries: Int = MAX_VIEW_MODE_OVERRIDES,
): Map<String, DisplayViewMode> {
    val cleanKey =
        sanitizeViewModeScopeKey(scopeKey)
            ?: return normalizeViewModeOverrides(this, maxEntries = maxEntries)
    val next = LinkedHashMap<String, DisplayViewMode>(size)
    forEach { (k, v) ->
        val normalized = sanitizeViewModeScopeKey(k)
        if (normalized != null && normalized != cleanKey) {
            next[normalized] = v
        }
    }
    return normalizeViewModeOverrides(next, maxEntries = maxEntries)
}

internal fun encodeViewModeOverrides(overrides: Map<String, DisplayViewMode>): String {
    val normalized = normalizeViewModeOverrides(overrides)
    if (normalized.isEmpty()) return ""
    return normalized.entries.joinToString(OVERRIDE_ENTRY_SEPARATOR) { (scope, mode) ->
        "$scope$OVERRIDE_KV_SEPARATOR${mode.wireValue}"
    }
}

internal fun decodeViewModeOverrides(raw: String?): Map<String, DisplayViewMode> {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return emptyMap()
    val decoded = LinkedHashMap<String, DisplayViewMode>()
    text.lineSequence().forEach { line ->
        val trimmed = line.trim()
        val sepIndex = trimmed.indexOf(OVERRIDE_KV_SEPARATOR)
        if (sepIndex > 0 && sepIndex < trimmed.lastIndex) {
            val key = sanitizeViewModeScopeKey(trimmed.substring(0, sepIndex))
            val mode = DisplayViewMode.fromWireValueOrNull(trimmed.substring(sepIndex + 1))
            if (key != null && mode != null) {
                decoded.remove(key)
                decoded[key] = mode
            }
        }
    }
    return normalizeViewModeOverrides(decoded)
}

internal fun resolveDynamicSystemSingleKind(slug: String, title: String): EntryKind? {
    val cleanSlug = slug.trim()
    val direct =
        EntryKind.entries.firstOrNull { kind ->
            kind.systemListSlug.equals(cleanSlug, ignoreCase = true) ||
                kind.wireValue.equals(cleanSlug, ignoreCase = true)
        }
    return direct ?: EntryKind.fromFlexibleAlias(cleanSlug) ?: EntryKind.fromFlexibleAlias(title)
}

internal fun resolveCatalogDominantKind(
    slug: String,
    title: String,
    isDynamic: Boolean,
    kindCounts: List<Pair<EntryKind, Int>>,
    singleRuleKind: EntryKind? = null,
    inferredEmptyKind: EntryKind? = EntryKind.inferForCollectionMeta(slug, title),
): EntryKind? {
    if (singleRuleKind != null) return singleRuleKind
    val positiveCounts = kindCounts.filter { it.second > 0 }
    val total = positiveCounts.sumOf { it.second }
    if (total <= 0) {
        return if (isDynamic) {
            resolveDynamicSystemSingleKind(slug, title) ?: inferredEmptyKind
        } else {
            inferredEmptyKind
        }
    }
    val top = positiveCounts.maxBy { it.second }
    val isDominant = top.second * DOMINANT_KIND_DENOMINATOR >= total * DOMINANT_KIND_NUMERATOR
    return top.first.takeIf { isDominant }
}

internal fun hasValidArtworkUrl(url: String?): Boolean {
    val clean = sanitizePublicHttpUrl(url) ?: return false
    return clean.startsWith("https://", ignoreCase = true) && !isLikelySmallFaviconUrl(clean)
}

internal fun computeArtworkCoverage(thumbnailUrls: List<String?>): Float {
    if (thumbnailUrls.isEmpty()) return 0f
    val validCount = thumbnailUrls.count(::hasValidArtworkUrl)
    return validCount.toFloat() / thumbnailUrls.size.toFloat()
}

internal fun resolveCatalogDefaultViewMode(
    dominantKind: EntryKind?,
    artworkCoverage: Float,
): DisplayViewMode =
    when (dominantKind) {
        EntryKind.ALBUM,
        EntryKind.ARTIST,
        EntryKind.CHANNEL,
        EntryKind.VIDEO -> DisplayViewMode.GRID
        EntryKind.PODCAST -> DisplayViewMode.GALLERY
        EntryKind.MOVIE,
        EntryKind.TV,
        EntryKind.BOOK,
        EntryKind.GAME ->
            if (artworkCoverage >= POSTER_GRID_MIN_ARTWORK_COVERAGE) {
                DisplayViewMode.GRID
            } else {
                DisplayViewMode.LIST
            }
        EntryKind.SONG,
        EntryKind.PODCAST_EPISODE,
        EntryKind.ARTICLE,
        EntryKind.PAPER,
        EntryKind.PUBLICATION,
        EntryKind.COLLECTION,
        null -> DisplayViewMode.LIST
    }

internal fun resolveCatalogViewMode(
    collectionId: String,
    dominantKind: EntryKind?,
    artworkCoverage: Float,
    overrides: Map<String, DisplayViewMode>,
    kind: EntryKind? = null,
): DisplayViewMode =
    overrides[listViewModeScopeKey(collectionId, kind)]
        ?: resolveCatalogDefaultViewMode(dominantKind, artworkCoverage)

internal fun resolveStarredDominantKind(
    sqlKinds: List<EntryKind>,
    entries: List<EntryKind>,
    kindCounts: List<Pair<EntryKind, Int>> = emptyList(),
): EntryKind? {
    if (sqlKinds.size == 1) return sqlKinds.first()
    val effectiveCounts =
        kindCounts
            .filter { it.second > 0 }
            .ifEmpty {
                entries.groupingBy { it }.eachCount().toList()
            }
    return if (effectiveCounts.isEmpty()) {
        null
    } else {
        val total = effectiveCounts.sumOf { it.second }
        val top = effectiveCounts.maxBy { it.second }
        val isDominant = top.second * DOMINANT_KIND_DENOMINATOR >= total * DOMINANT_KIND_NUMERATOR
        top.first.takeIf { isDominant }
    }
}

internal fun defaultStarredViewMode(
    dominantKind: EntryKind?,
    artworkCoverage: Float,
    sqlKinds: List<EntryKind> = emptyList(),
): DisplayViewMode {
    if (dominantKind != null) {
        return resolveCatalogDefaultViewMode(dominantKind, artworkCoverage)
    }
    return resolveSharedNonListVisualMode(sqlKinds, artworkCoverage) ?: DisplayViewMode.LIST
}

private fun resolveSharedNonListVisualMode(
    sqlKinds: List<EntryKind>,
    artworkCoverage: Float,
): DisplayViewMode? {
    if (sqlKinds.size <= 1) return null
    val distinctModes =
        sqlKinds.map { kind -> resolveCatalogDefaultViewMode(kind, artworkCoverage) }.toSet()
    return distinctModes.singleOrNull()?.takeIf { it != DisplayViewMode.LIST }
}

internal fun resolveStarredAspectBucket(
    sqlKinds: List<EntryKind>,
    kindCounts: List<Pair<EntryKind, Int>>,
    dominantKind: EntryKind?,
): CoverAspectBucket =
    when {
        dominantKind != null -> aspectBucketForKind(dominantKind)
        kindCounts.any { it.second > 0 } ->
            resolveCatalogAspectBucket(kindCounts, dominantKind = null)
        sqlKinds.isNotEmpty() -> aspectBucketForKind(sqlKinds.first())
        else -> CoverAspectBucket.SQUARE
    }

internal fun isWantToReadCollection(collectionId: String, slug: String): Boolean =
    collectionId == WANT_TO_READ_COLLECTION_ID ||
        slug.trim().equals(WANT_TO_READ_SLUG, ignoreCase = true)

internal fun resolveWantQueueDominantKind(
    collectionId: String,
    slug: String,
    title: String,
    isDynamic: Boolean,
    kindCounts: List<Pair<EntryKind, Int>>,
    singleRuleKind: EntryKind? = null,
): EntryKind? {
    val inferredEmpty =
        if (isWantToReadCollection(collectionId, slug)) {
            null
        } else {
            EntryKind.inferForCollectionMeta(slug, title)
        }
    return resolveCatalogDominantKind(
        slug = slug,
        title = title,
        isDynamic = isDynamic,
        kindCounts = kindCounts,
        singleRuleKind = singleRuleKind,
        inferredEmptyKind = inferredEmpty,
    )
}

internal fun defaultWantQueueViewMode(
    collectionId: String,
    slug: String,
    title: String,
    isDynamic: Boolean,
    kindCounts: List<Pair<EntryKind, Int>>,
    artworkCoverage: Float,
    singleRuleKind: EntryKind? = null,
): DisplayViewMode {
    if (isWantToReadCollection(collectionId, slug)) return DisplayViewMode.LIST
    val dominantKind =
        resolveWantQueueDominantKind(
            collectionId = collectionId,
            slug = slug,
            title = title,
            isDynamic = isDynamic,
            kindCounts = kindCounts,
            singleRuleKind = singleRuleKind,
        )
    return resolveCatalogDefaultViewMode(dominantKind, artworkCoverage)
}

internal fun defaultDiaryViewMode(): DisplayViewMode = DisplayViewMode.LIST

internal fun resolveFeedsDefaultViewMode(feedType: FeedType?): DisplayViewMode =
    when (feedType) {
        FeedType.PODCAST -> DisplayViewMode.GALLERY
        FeedType.YOUTUBE -> DisplayViewMode.GRID
        null,
        FeedType.RSS,
        FeedType.ARXIV,
        FeedType.SAVED -> DisplayViewMode.LIST
    }

internal fun resolveFeedsViewMode(
    feedType: FeedType?,
    overrides: Map<String, DisplayViewMode>,
): DisplayViewMode =
    overrides[feedsViewModeScopeKey(feedType)] ?: resolveFeedsDefaultViewMode(feedType)

internal fun isLikelySmallFaviconUrl(url: String): Boolean {
    val lower = url.trim().lowercase(Locale.ROOT)
    val rawPath = lower.substringBefore('#').substringBefore('?')
    val decodedPath = runCatching {
        URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8")
    }
        .getOrDefault(rawPath)
        .lowercase(Locale.ROOT)
    return isNonThumbnailUrl(url) ||
        FAVICON_PATH_MARKERS.any { marker -> marker in rawPath || marker in decodedPath } ||
        FAVICON_SERVICE_HOSTS.any { host -> host in lower }
}

internal fun resolveFeedFullCoverUrl(feed: FeedItem): String? {
    if (feed.feedType != FeedType.PODCAST && feed.feedType != FeedType.YOUTUBE) return null
    return feed.thumbnailUrl?.trim()?.takeIf(::hasValidArtworkUrl)
}

internal fun resolveInboxDefaultViewMode(
    selectedFeedType: FeedType?,
    activeFormatFilter: InboxFormatFilter,
): DisplayViewMode =
    when {
        activeFormatFilter == InboxFormatFilter.VIDEOS -> DisplayViewMode.GRID
        selectedFeedType == FeedType.YOUTUBE -> DisplayViewMode.GRID
        else -> DisplayViewMode.LIST
    }

internal fun resolveInboxViewMode(
    selectedFeedId: String?,
    selectedFeedType: FeedType?,
    activeFormatFilter: InboxFormatFilter,
    overrides: Map<String, DisplayViewMode>,
): DisplayViewMode {
    val scopeKey =
        resolveInboxViewModeScopeKey(selectedFeedId, activeFormatFilter)
            ?: return DisplayViewMode.LIST
    return overrides[scopeKey] ?: resolveInboxDefaultViewMode(selectedFeedType, activeFormatFilter)
}

internal fun aspectBucketForKind(kind: EntryKind): CoverAspectBucket =
    when (kind) {
        EntryKind.MOVIE,
        EntryKind.TV,
        EntryKind.BOOK,
        EntryKind.GAME -> CoverAspectBucket.PORTRAIT
        EntryKind.VIDEO,
        EntryKind.ARTICLE -> CoverAspectBucket.LANDSCAPE
        EntryKind.ALBUM,
        EntryKind.PODCAST,
        EntryKind.ARTIST,
        EntryKind.CHANNEL,
        EntryKind.SONG,
        EntryKind.PODCAST_EPISODE,
        EntryKind.PAPER,
        EntryKind.PUBLICATION,
        EntryKind.COLLECTION -> CoverAspectBucket.SQUARE
    }

internal fun resolveCatalogAspectBucket(
    kindCounts: List<Pair<EntryKind, Int>>,
    dominantKind: EntryKind?,
): CoverAspectBucket {
    if (dominantKind != null) return aspectBucketForKind(dominantKind)
    val positiveCounts = kindCounts.filter { it.second > 0 }
    if (positiveCounts.isEmpty()) return CoverAspectBucket.SQUARE
    val bucketTotals = HashMap<CoverAspectBucket, Int>()
    var total = 0
    positiveCounts.forEach { (kind, count) ->
        val bucket = aspectBucketForKind(kind)
        bucketTotals[bucket] = (bucketTotals[bucket] ?: 0) + count
        total += count
    }
    val topEntry = bucketTotals.entries.maxBy { it.value }
    val isDominantBucket =
        topEntry.value * DOMINANT_ASPECT_DENOMINATOR >= total * DOMINANT_ASPECT_NUMERATOR
    return if (isDominantBucket) topEntry.key else CoverAspectBucket.SQUARE
}

internal fun resolveInboxAspectBucket(
    selectedFeedType: FeedType?,
    activeFormatFilter: InboxFormatFilter,
): CoverAspectBucket =
    when {
        activeFormatFilter == InboxFormatFilter.VIDEOS -> CoverAspectBucket.LANDSCAPE
        selectedFeedType == FeedType.PODCAST || selectedFeedType == FeedType.ARXIV ->
            CoverAspectBucket.SQUARE
        else -> CoverAspectBucket.LANDSCAPE
    }

internal fun resolveGridColumnCount(
    availableWidthDp: Int,
    mode: DisplayViewMode,
    aspectBucket: CoverAspectBucket,
): Int =
    when (mode) {
        DisplayViewMode.LIST -> 1
        DisplayViewMode.GRID ->
            when {
                availableWidthDp >= WIDE_TABLET_WIDTH_BREAKPOINT_DP -> GRID_COLS_WIDE
                availableWidthDp >= TABLET_WIDTH_BREAKPOINT_DP -> GRID_COLS_TABLET
                else -> GRID_COLS_PHONE
            }
        DisplayViewMode.GALLERY -> resolveGalleryColumnCount(availableWidthDp, aspectBucket)
    }

private fun resolveGalleryColumnCount(
    availableWidthDp: Int,
    aspectBucket: CoverAspectBucket,
): Int =
    if (aspectBucket == CoverAspectBucket.LANDSCAPE) {
        when {
            availableWidthDp >= WIDE_TABLET_WIDTH_BREAKPOINT_DP -> GALLERY_COLS_LANDSCAPE_WIDE
            availableWidthDp >= TABLET_WIDTH_BREAKPOINT_DP -> GALLERY_COLS_LANDSCAPE_TABLET
            else -> GALLERY_COLS_LANDSCAPE_PHONE
        }
    } else {
        when {
            availableWidthDp >= WIDE_TABLET_WIDTH_BREAKPOINT_DP -> GALLERY_COLS_SQUARE_WIDE
            availableWidthDp >= TABLET_WIDTH_BREAKPOINT_DP -> GALLERY_COLS_SQUARE_TABLET
            else -> GALLERY_COLS_SQUARE_PHONE
        }
    }

internal fun feedTypeDisplayLabel(feedType: FeedType): String =
    when (feedType) {
        FeedType.PODCAST -> "Podcast"
        FeedType.YOUTUBE -> "YouTube"
        FeedType.ARXIV -> "arXiv"
        FeedType.RSS -> "RSS"
        FeedType.SAVED -> "Saved"
    }

internal fun buildFeedTileContentDescription(
    feed: FeedItem,
    isRefreshing: Boolean = false,
): String = buildList {
    val cleanTitle = stripInlineMathDelimiters(feed.title).ifBlank { feed.displayDomain }
    add("${feedTypeDisplayLabel(feed.feedType)}: $cleanTitle")
    if (feed.unreadCount > 0) add("${feed.unreadCount} new")
    if (feed.isArchived) add("Paused")
    if (feed.hasPollError) add("Sync error")
    if (isRefreshing) add("Refreshing")
}
    .joinToString(", ")

internal fun buildInboxTileContentDescription(
    entry: InboxEntry,
    includeFeedTitle: Boolean,
    isPlayingAudio: Boolean = false,
): String = buildList {
    if (isPlayingAudio) add("Now playing")
    val cleanTitle = stripInlineMathDelimiters(entry.title)
    if (cleanTitle.isNotEmpty()) add(cleanTitle)
    if (includeFeedTitle) {
        val cleanFeed = stripInlineMathDelimiters(entry.feedTitle)
        if (cleanFeed.isNotEmpty()) add(cleanFeed)
    }
    add(entry.formattedPublishedLabel)
    entry.duration?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
    when {
        entry.isFinished -> add("Finished")
        entry.isDismissed -> add("Dismissed")
        entry.isNew -> add("New")
    }
    if (entry.isFavorite) add("Starred")
    if (entry.isCachedOffline) add("Offline")
}
    .joinToString(", ")

internal data class ViewModeSelectionOutcome(
    val shouldDispatch: Boolean,
    val overrideToPersist: DisplayViewMode?,
)

internal fun resolveViewModeSelection(
    selectedOption: DisplayViewMode,
    currentMode: DisplayViewMode,
    defaultMode: DisplayViewMode,
    hasOverride: Boolean,
): ViewModeSelectionOutcome =
    when {
        selectedOption == defaultMode && !hasOverride && selectedOption == currentMode ->
            ViewModeSelectionOutcome(shouldDispatch = false, overrideToPersist = null)
        selectedOption == defaultMode ->
            ViewModeSelectionOutcome(shouldDispatch = true, overrideToPersist = null)
        selectedOption == currentMode ->
            ViewModeSelectionOutcome(shouldDispatch = false, overrideToPersist = selectedOption)
        else -> ViewModeSelectionOutcome(shouldDispatch = true, overrideToPersist = selectedOption)
    }
