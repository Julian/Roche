package com.grayvines.roche.model

import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_SLUG
import com.grayvines.roche.core.isNonThumbnailUrl
import com.grayvines.roche.core.sanitizePublicHttpUrl
import com.grayvines.roche.core.stripInlineMathDelimiters
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

enum class DisplayViewMode(
    val wireValue: String,
    val label: String,
    val menuSubtitle: String,
) {
    LIST(wireValue = "list", label = "List", menuSubtitle = "Rows & details"),
    GRID(wireValue = "grid", label = "Grid", menuSubtitle = "Covers & artwork");

    companion object {
        fun fromWireValueOrNull(raw: String?): DisplayViewMode? {
            val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return entries.firstOrNull { it.wireValue.equals(clean, ignoreCase = true) }
        }
    }
}

data class ViewModeConfig(
    val mode: DisplayViewMode,
    val showLabels: Boolean = true,
    val columns: Int? = null,
) {
    val isCoverWall: Boolean
        get() = mode == DisplayViewMode.GRID && !showLabels
}

data class ViewModeOverride(
    val mode: DisplayViewMode? = null,
    val showLabels: Boolean? = null,
    val columns: Int? = null,
) {
    val isEmpty: Boolean
        get() = mode == null && showLabels == null && columns == null

    fun normalized(): ViewModeOverride =
        copy(columns = columns?.coerceIn(MIN_GRID_COLUMNS, MAX_GRID_COLUMNS))
}

sealed interface ViewModeChange {
    data class SetMode(
        val mode: DisplayViewMode,
        val defaultConfig: ViewModeConfig,
    ) : ViewModeChange

    data class SetShowLabels(
        val showLabels: Boolean,
        val defaultConfig: ViewModeConfig,
    ) : ViewModeChange

    data class StepColumns(
        val delta: Int,
        val defaultConfig: ViewModeConfig,
        val defaultColumns: Int,
    ) : ViewModeChange
}

enum class CoverAspectBucket(val ratio: Float) {
    PORTRAIT(PORTRAIT_ASPECT_RATIO),
    SQUARE(SQUARE_ASPECT_RATIO),
    LANDSCAPE(LANDSCAPE_ASPECT_RATIO),
}

internal const val INBOX_VIDEO_VIEW_MODE_SCOPE_KEY = "inbox:kind:video"
internal const val MAX_VIEW_MODE_OVERRIDES = 200
internal const val POSTER_GRID_MIN_ARTWORK_COVERAGE = 0.5f
internal const val MIN_GRID_COLUMNS = 1
internal const val MAX_GRID_COLUMNS = 8

private const val PORTRAIT_ASPECT_RATIO = 2f / 3f
private const val SQUARE_ASPECT_RATIO = 1f
private const val LANDSCAPE_ASPECT_RATIO = 16f / 9f
private const val DOMINANT_KIND_NUMERATOR = 4
private const val DOMINANT_KIND_DENOMINATOR = 5
private const val DOMINANT_ASPECT_NUMERATOR = 17
private const val DOMINANT_ASPECT_DENOMINATOR = 20
private const val TARGET_LABELED_TILE_DP = 160
private const val TARGET_LABELED_LANDSCAPE_DP = 180
private const val TARGET_WALL_TILE_DP = 120
private const val TARGET_WALL_LANDSCAPE_DP = 175
private const val MIN_DEFAULT_LABELED_SQUARE_COLS = 2
private const val MIN_DEFAULT_WALL_SQUARE_COLS = 3
private const val MIN_DEFAULT_WALL_LANDSCAPE_COLS = 2
private const val OVERRIDE_ENTRY_SEPARATOR = "\n"
private const val OVERRIDE_KV_SEPARATOR = '='
private const val OVERRIDE_TOKEN_SEPARATOR = ","
private const val MODE_TOKEN_PREFIX = "m:"
private const val LABELS_TOKEN_PREFIX = "l:"
private const val COLUMNS_TOKEN_PREFIX = "c:"
private const val LEGACY_GALLERY_WIRE = "gallery"
private const val DEFAULT_DIARY_SCOPE_SUFFIX = "default"
private val FAVICON_PATH_MARKERS =
    listOf("favicon", "apple-touch-icon", "safari-pinned-tab", "mstile-")

internal fun listViewModeScopeKey(collectionId: String, kind: EntryKind? = null): String {
    val cleanId = collectionId.trim()
    return if (kind != null) "list:$cleanId:${kind.wireValue}" else "list:$cleanId"
}

internal fun feedsViewModeScopeKey(feedType: FeedType?): String =
    "feeds:${feedType?.wireValue ?: "all"}"

internal fun inboxFeedViewModeScopeKey(feedId: String): String = "inbox:feed:${feedId.trim()}"

internal fun inboxTagViewModeScopeKey(tag: String): String =
    "inbox:tag:${tag.trim().lowercase(Locale.ROOT)}"

internal fun inboxFormatViewModeScopeKey(formatFilter: InboxFormatFilter): String =
    when (formatFilter) {
        InboxFormatFilter.VIDEOS -> INBOX_VIDEO_VIEW_MODE_SCOPE_KEY
        InboxFormatFilter.ALL -> "inbox:all"
        InboxFormatFilter.PODCASTS -> "inbox:kind:podcast"
        InboxFormatFilter.ARTICLES -> "inbox:kind:article"
        InboxFormatFilter.PAPERS -> "inbox:kind:paper"
        InboxFormatFilter.AUDIO -> "inbox:kind:audio"
    }

internal fun starredViewScopeKey(filterKey: String): String =
    "starred:${filterKey.trim().ifEmpty { "all" }}"

internal fun wantQueueViewScopeKey(collectionId: String): String = "queue:${collectionId.trim()}"

internal fun diaryViewScopeKey(filterKey: String): String =
    "diary:${filterKey.trim().ifEmpty { DEFAULT_DIARY_SCOPE_SUFFIX }}"

internal fun boardsViewModeScopeKey(boardId: String): String = "boards:${boardId.trim()}"

internal fun defaultBoardsViewConfig(): ViewModeConfig =
    ViewModeConfig(mode = DisplayViewMode.LIST, showLabels = true)

internal fun resolveInboxViewModeScopeKey(
    selectedFeedId: String?,
    activeFormatFilter: InboxFormatFilter,
    selectedTag: String? = null,
): String =
    when {
        !selectedFeedId.isNullOrBlank() -> inboxFeedViewModeScopeKey(selectedFeedId)
        !selectedTag.isNullOrBlank() -> inboxTagViewModeScopeKey(selectedTag)
        else -> inboxFormatViewModeScopeKey(activeFormatFilter)
    }

internal fun sanitizeViewModeScopeKey(rawKey: String): String? {
    val clean = rawKey.trim()
    val valid =
        clean.isNotEmpty() &&
            clean.none { ch -> ch == OVERRIDE_KV_SEPARATOR || ch == '\n' || ch == '\r' }
    return clean.takeIf { valid }
}

internal fun normalizeViewModeOverrides(
    overrides: Map<String, ViewModeOverride>,
    maxEntries: Int = MAX_VIEW_MODE_OVERRIDES,
): Map<String, ViewModeOverride> {
    if (overrides.isEmpty() || maxEntries <= 0) return emptyMap()
    val cleaned = LinkedHashMap<String, ViewModeOverride>(overrides.size.coerceAtMost(maxEntries))
    overrides.forEach { (rawKey, override) ->
        val key = sanitizeViewModeScopeKey(rawKey)
        val norm = override.normalized()
        if (key != null && !norm.isEmpty) {
            cleaned[key] = norm
        }
    }
    if (cleaned.size <= maxEntries) return cleaned
    val dropCount = cleaned.size - maxEntries
    val trimmed = LinkedHashMap<String, ViewModeOverride>(maxEntries)
    cleaned.entries.drop(dropCount).forEach { (key, override) -> trimmed[key] = override }
    return trimmed
}

internal fun Map<String, ViewModeOverride>.withViewModeOverride(
    scopeKey: String,
    override: ViewModeOverride,
    maxEntries: Int = MAX_VIEW_MODE_OVERRIDES,
): Map<String, ViewModeOverride> {
    val cleanKey =
        sanitizeViewModeScopeKey(scopeKey)
            ?: return normalizeViewModeOverrides(this, maxEntries = maxEntries)
    val norm = override.normalized()
    if (norm.isEmpty) return withoutViewModeOverride(cleanKey, maxEntries = maxEntries)
    val next = LinkedHashMap<String, ViewModeOverride>(size + 1)
    forEach { (k, v) ->
        val normalized = sanitizeViewModeScopeKey(k)
        if (normalized != null && normalized != cleanKey) {
            next[normalized] = v
        }
    }
    next[cleanKey] = norm
    return normalizeViewModeOverrides(next, maxEntries = maxEntries)
}

internal fun Map<String, ViewModeOverride>.withoutViewModeOverride(
    scopeKey: String,
    maxEntries: Int = MAX_VIEW_MODE_OVERRIDES,
): Map<String, ViewModeOverride> {
    val cleanKey =
        sanitizeViewModeScopeKey(scopeKey)
            ?: return normalizeViewModeOverrides(this, maxEntries = maxEntries)
    val next = LinkedHashMap<String, ViewModeOverride>(size)
    forEach { (k, v) ->
        val normalized = sanitizeViewModeScopeKey(k)
        if (normalized != null && normalized != cleanKey) {
            next[normalized] = v
        }
    }
    return normalizeViewModeOverrides(next, maxEntries = maxEntries)
}

internal fun encodeViewModeOverrideValue(override: ViewModeOverride): String {
    val norm = override.normalized()
    if (norm.isEmpty) return ""
    return buildList {
            norm.mode?.let { add("$MODE_TOKEN_PREFIX${it.wireValue}") }
            norm.showLabels?.let { add("$LABELS_TOKEN_PREFIX${if (it) "1" else "0"}") }
            norm.columns?.let { add("$COLUMNS_TOKEN_PREFIX$it") }
        }
        .joinToString(OVERRIDE_TOKEN_SEPARATOR)
}

internal fun decodeViewModeOverrideValue(raw: String?): ViewModeOverride? {
    val clean = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (clean.isEmpty()) return null
    val legacy = decodeLegacyViewModeValue(clean)
    if (legacy != null) return legacy
    return decodeStructuredViewModeValue(clean)
}

private fun decodeLegacyViewModeValue(clean: String): ViewModeOverride? =
    when (clean) {
        DisplayViewMode.LIST.wireValue -> ViewModeOverride(mode = DisplayViewMode.LIST)
        DisplayViewMode.GRID.wireValue ->
            ViewModeOverride(mode = DisplayViewMode.GRID, showLabels = true)
        LEGACY_GALLERY_WIRE -> ViewModeOverride(mode = DisplayViewMode.GRID, showLabels = false)
        else -> null
    }

private fun decodeStructuredViewModeValue(clean: String): ViewModeOverride? {
    var mode: DisplayViewMode? = null
    var explicitLabels: Boolean? = null
    var legacyGalleryLabels = false
    var columns: Int? = null
    clean.split(OVERRIDE_TOKEN_SEPARATOR).forEach { rawToken ->
        val token = rawToken.trim()
        when {
            token.startsWith(MODE_TOKEN_PREFIX) -> {
                val value = token.removePrefix(MODE_TOKEN_PREFIX)
                if (value == LEGACY_GALLERY_WIRE) {
                    mode = DisplayViewMode.GRID
                    legacyGalleryLabels = true
                } else {
                    DisplayViewMode.fromWireValueOrNull(value)?.let {
                        mode = it
                        legacyGalleryLabels = false
                    }
                }
            }
            token.startsWith(LABELS_TOKEN_PREFIX) -> {
                parseLabelsToken(token.removePrefix(LABELS_TOKEN_PREFIX))?.let {
                    explicitLabels = it
                }
            }
            token.startsWith(COLUMNS_TOKEN_PREFIX) -> {
                token
                    .removePrefix(COLUMNS_TOKEN_PREFIX)
                    .toIntOrNull()
                    ?.takeIf { it in MIN_GRID_COLUMNS..MAX_GRID_COLUMNS }
                    ?.let { columns = it }
            }
        }
    }
    val resolvedLabels = explicitLabels ?: if (legacyGalleryLabels) false else null
    return ViewModeOverride(mode = mode, showLabels = resolvedLabels, columns = columns)
        .takeUnless { it.isEmpty }
}

private fun parseLabelsToken(value: String): Boolean? =
    when (value) {
        "1",
        "true" -> true
        "0",
        "false" -> false
        else -> null
    }

internal fun encodeViewModeOverrides(overrides: Map<String, ViewModeOverride>): String {
    val normalized = normalizeViewModeOverrides(overrides)
    if (normalized.isEmpty()) return ""
    return normalized.entries.joinToString(OVERRIDE_ENTRY_SEPARATOR) { (scope, override) ->
        "$scope$OVERRIDE_KV_SEPARATOR${encodeViewModeOverrideValue(override)}"
    }
}

internal fun decodeViewModeOverrides(raw: String?): Map<String, ViewModeOverride> {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return emptyMap()
    val decoded = LinkedHashMap<String, ViewModeOverride>()
    text.lineSequence().forEach { line ->
        val trimmed = line.trim()
        val sepIndex = trimmed.indexOf(OVERRIDE_KV_SEPARATOR)
        if (sepIndex > 0 && sepIndex < trimmed.lastIndex) {
            val key = sanitizeViewModeScopeKey(trimmed.substring(0, sepIndex))
            val override = decodeViewModeOverrideValue(trimmed.substring(sepIndex + 1))
            if (key != null && override != null) {
                decoded.remove(key)
                decoded[key] = override
            }
        }
    }
    return normalizeViewModeOverrides(decoded)
}

internal fun resolveViewModeConfig(
    defaultConfig: ViewModeConfig,
    override: ViewModeOverride?,
): ViewModeConfig {
    val clean = override?.normalized() ?: return defaultConfig
    return ViewModeConfig(
        mode = clean.mode ?: defaultConfig.mode,
        showLabels = clean.showLabels ?: defaultConfig.showLabels,
        columns = clean.columns ?: defaultConfig.columns,
    )
}

internal fun ViewModeOverride.pruneAgainstDefault(
    defaultConfig: ViewModeConfig,
    defaultColumns: Int? = null,
): ViewModeOverride? {
    val norm = normalized()
    val pruned =
        ViewModeOverride(
            mode = norm.mode?.takeUnless { it == defaultConfig.mode },
            showLabels = norm.showLabels?.takeUnless { it == defaultConfig.showLabels },
            columns = norm.columns?.takeIf { defaultColumns == null || it != defaultColumns },
        )
    return pruned.takeUnless { it.isEmpty }
}

internal fun ViewModeOverride?.withUpdatedMode(
    selectedMode: DisplayViewMode,
    defaultConfig: ViewModeConfig,
): ViewModeOverride? {
    val base = this?.normalized() ?: ViewModeOverride()
    return base.copy(mode = selectedMode).pruneAgainstDefault(defaultConfig)
}

internal fun ViewModeOverride?.withUpdatedShowLabels(
    showLabels: Boolean,
    defaultConfig: ViewModeConfig,
): ViewModeOverride? {
    val base = this?.normalized() ?: ViewModeOverride()
    return base.copy(showLabels = showLabels).pruneAgainstDefault(defaultConfig)
}

internal fun ViewModeOverride?.withUpdatedColumns(
    columns: Int,
    defaultConfig: ViewModeConfig,
    defaultColumns: Int,
): ViewModeOverride? {
    val clamped = columns.coerceIn(MIN_GRID_COLUMNS, MAX_GRID_COLUMNS)
    val base = this?.normalized() ?: ViewModeOverride()
    return base.copy(columns = clamped).pruneAgainstDefault(defaultConfig, defaultColumns)
}

internal fun applyViewModeChange(
    existing: ViewModeOverride?,
    change: ViewModeChange,
): ViewModeOverride? =
    when (change) {
        is ViewModeChange.SetMode -> existing.withUpdatedMode(change.mode, change.defaultConfig)
        is ViewModeChange.SetShowLabels ->
            existing.withUpdatedShowLabels(change.showLabels, change.defaultConfig)
        is ViewModeChange.StepColumns -> applyColumnStep(existing, change)
    }

private fun applyColumnStep(
    existing: ViewModeOverride?,
    change: ViewModeChange.StepColumns,
): ViewModeOverride? {
    val baseColumns =
        existing?.normalized()?.columns
            ?: change.defaultColumns.coerceIn(MIN_GRID_COLUMNS, MAX_GRID_COLUMNS)
    val nextColumns = (baseColumns + change.delta).coerceIn(MIN_GRID_COLUMNS, MAX_GRID_COLUMNS)
    return existing.withUpdatedColumns(
        columns = nextColumns,
        defaultConfig = change.defaultConfig,
        defaultColumns = change.defaultColumns,
    )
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

internal fun resolveCatalogDefaultViewConfig(
    dominantKind: EntryKind?,
    artworkCoverage: Float,
): ViewModeConfig =
    when (dominantKind) {
        EntryKind.ALBUM,
        EntryKind.ARTIST,
        EntryKind.CHANNEL,
        EntryKind.VIDEO -> ViewModeConfig(mode = DisplayViewMode.GRID, showLabels = true)
        EntryKind.PODCAST -> ViewModeConfig(mode = DisplayViewMode.GRID, showLabels = false)
        EntryKind.MOVIE,
        EntryKind.TV,
        EntryKind.BOOK,
        EntryKind.GAME ->
            if (artworkCoverage >= POSTER_GRID_MIN_ARTWORK_COVERAGE) {
                ViewModeConfig(mode = DisplayViewMode.GRID, showLabels = true)
            } else {
                ViewModeConfig(mode = DisplayViewMode.LIST, showLabels = true)
            }
        EntryKind.SONG,
        EntryKind.PODCAST_EPISODE,
        EntryKind.ARTICLE,
        EntryKind.PAPER,
        EntryKind.PUBLICATION,
        EntryKind.COLLECTION,
        null -> ViewModeConfig(mode = DisplayViewMode.LIST, showLabels = true)
    }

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

internal fun defaultStarredViewConfig(
    dominantKind: EntryKind?,
    artworkCoverage: Float,
    sqlKinds: List<EntryKind> = emptyList(),
): ViewModeConfig {
    if (dominantKind != null) {
        return resolveCatalogDefaultViewConfig(dominantKind, artworkCoverage)
    }
    return resolveSharedNonListVisualConfig(sqlKinds, artworkCoverage)
        ?: ViewModeConfig(mode = DisplayViewMode.LIST, showLabels = true)
}

private fun resolveSharedNonListVisualConfig(
    sqlKinds: List<EntryKind>,
    artworkCoverage: Float,
): ViewModeConfig? {
    if (sqlKinds.size <= 1) return null
    val distinctConfigs =
        sqlKinds.map { kind -> resolveCatalogDefaultViewConfig(kind, artworkCoverage) }.toSet()
    return distinctConfigs.singleOrNull()?.takeIf { it.mode != DisplayViewMode.LIST }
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

internal fun defaultWantQueueViewConfig(
    collectionId: String,
    slug: String,
    title: String,
    isDynamic: Boolean,
    kindCounts: List<Pair<EntryKind, Int>>,
    artworkCoverage: Float,
    singleRuleKind: EntryKind? = null,
): ViewModeConfig {
    if (isWantToReadCollection(collectionId, slug)) {
        return ViewModeConfig(mode = DisplayViewMode.LIST, showLabels = true)
    }
    val dominantKind =
        resolveWantQueueDominantKind(
            collectionId = collectionId,
            slug = slug,
            title = title,
            isDynamic = isDynamic,
            kindCounts = kindCounts,
            singleRuleKind = singleRuleKind,
        )
    return resolveCatalogDefaultViewConfig(dominantKind, artworkCoverage)
}

internal fun defaultDiaryViewConfig(): ViewModeConfig =
    ViewModeConfig(mode = DisplayViewMode.LIST, showLabels = true)

internal fun resolveFeedsDefaultViewConfig(feedType: FeedType?): ViewModeConfig =
    when (feedType) {
        FeedType.PODCAST -> ViewModeConfig(mode = DisplayViewMode.GRID, showLabels = false)
        FeedType.YOUTUBE -> ViewModeConfig(mode = DisplayViewMode.GRID, showLabels = true)
        null,
        FeedType.RSS,
        FeedType.ARXIV,
        FeedType.SAVED -> ViewModeConfig(mode = DisplayViewMode.LIST, showLabels = true)
    }

internal fun isLikelySmallFaviconUrl(url: String): Boolean {
    if (isNonThumbnailUrl(url)) return true
    val parsed = runCatching { URI(url.trim()) }.getOrNull() ?: return false
    val lowerHost = parsed.host?.trimEnd('.')?.lowercase(Locale.ROOT).orEmpty()
    val rawPath = parsed.rawPath.orEmpty().lowercase(Locale.ROOT)
    val decodedPath = runCatching {
        URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8")
    }
        .getOrDefault(rawPath)
        .lowercase(Locale.ROOT)
    val isFaviconProxy =
        lowerHost == "icons.duckduckgo.com" ||
            lowerHost.endsWith(".icons.duckduckgo.com") ||
            (lowerHost == "google.com" || lowerHost.endsWith(".google.com")) &&
                decodedPath.startsWith("/s2/favicons") ||
            (lowerHost == "gstatic.com" || lowerHost.endsWith(".gstatic.com")) &&
                "/faviconv2" in decodedPath
    return isFaviconProxy ||
        FAVICON_PATH_MARKERS.any { marker -> marker in rawPath || marker in decodedPath }
}

internal fun resolveFeedFullCoverUrl(feed: FeedItem): String? {
    if (feed.feedType != FeedType.PODCAST && feed.feedType != FeedType.YOUTUBE) return null
    return feed.thumbnailUrl?.trim()?.takeIf(::hasValidArtworkUrl)
}

internal fun resolveInboxDefaultViewConfig(
    selectedFeedType: FeedType?,
    activeFormatFilter: InboxFormatFilter,
): ViewModeConfig =
    when {
        activeFormatFilter == InboxFormatFilter.VIDEOS ->
            ViewModeConfig(mode = DisplayViewMode.GRID, showLabels = true)
        selectedFeedType == FeedType.YOUTUBE ->
            ViewModeConfig(mode = DisplayViewMode.GRID, showLabels = true)
        else -> ViewModeConfig(mode = DisplayViewMode.LIST, showLabels = true)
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
        activeFormatFilter == InboxFormatFilter.PODCASTS ||
            activeFormatFilter == InboxFormatFilter.AUDIO ||
            activeFormatFilter == InboxFormatFilter.PAPERS -> CoverAspectBucket.SQUARE
        selectedFeedType == FeedType.PODCAST || selectedFeedType == FeedType.ARXIV ->
            CoverAspectBucket.SQUARE
        else -> CoverAspectBucket.LANDSCAPE
    }

internal fun resolveDefaultGridColumns(
    availableWidthDp: Int,
    aspectBucket: CoverAspectBucket,
    showLabels: Boolean,
): Int {
    val safeWidth = availableWidthDp.coerceAtLeast(0)
    return if (showLabels) {
        if (aspectBucket == CoverAspectBucket.LANDSCAPE) {
            (safeWidth / TARGET_LABELED_LANDSCAPE_DP).coerceIn(MIN_GRID_COLUMNS, MAX_GRID_COLUMNS)
        } else {
            (safeWidth / TARGET_LABELED_TILE_DP).coerceIn(
                MIN_DEFAULT_LABELED_SQUARE_COLS,
                MAX_GRID_COLUMNS,
            )
        }
    } else {
        if (aspectBucket == CoverAspectBucket.LANDSCAPE) {
            (safeWidth / TARGET_WALL_LANDSCAPE_DP).coerceIn(
                MIN_DEFAULT_WALL_LANDSCAPE_COLS,
                MAX_GRID_COLUMNS,
            )
        } else {
            (safeWidth / TARGET_WALL_TILE_DP).coerceIn(
                MIN_DEFAULT_WALL_SQUARE_COLS,
                MAX_GRID_COLUMNS,
            )
        }
    }
}

internal fun resolveGridColumnCount(
    availableWidthDp: Int,
    config: ViewModeConfig,
    aspectBucket: CoverAspectBucket,
): Int =
    when (config.mode) {
        DisplayViewMode.LIST -> 1
        DisplayViewMode.GRID ->
            config.columns?.coerceIn(MIN_GRID_COLUMNS, MAX_GRID_COLUMNS)
                ?: resolveDefaultGridColumns(availableWidthDp, aspectBucket, config.showLabels)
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
    resolveRebroadcastBadgeLabel(entry)?.let(::add)
    resolveEntryStatusLabel(entry)?.let(::add)
    if (entry.isFavorite) add("Starred")
    if (entry.isCachedOffline) add("Offline")
}
    .joinToString(", ")

private fun resolveRebroadcastBadgeLabel(entry: InboxEntry): String? =
    when {
        entry.isUpdatedRebroadcast -> "Updated rebroadcast"
        entry.isRebroadcast -> "Rebroadcast"
        else -> null
    }

private fun resolveEntryStatusLabel(entry: InboxEntry): String? =
    when {
        entry.isFinished -> "Finished"
        entry.isDismissed -> "Dismissed"
        entry.isNew -> "New"
        else -> null
    }
