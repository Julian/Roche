@file:Suppress("TooManyFunctions")

package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.canonicalYoutubeWatchUrl
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.core.encodeQueryValue
import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.formatDurationSecondsLabel
import com.grayvines.roche.core.formatUtcMillisIso
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.isValidYoutubeVideoId
import com.grayvines.roche.core.parseDurationToSecondsLong
import java.net.URI
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal const val DEFAULT_YT_CLIENT_VERSION = "2.20260101.00.00"
private const val CONTENT_TYPE_VIDEO = "video"
private const val KEY_CONTENT = "content"
private const val KEY_CONTENTS = "contents"
private const val KEY_TEXT = "text"
private const val KEY_RUNS = "runs"
private const val KEY_URL = "url"
private const val KEY_TITLE = "title"
private const val KEY_METADATA = "metadata"
private const val KEY_OVERLAYS = "overlays"
private const val KEY_BADGES = "badges"
private const val LABEL_SHORTS = "SHORTS"
private const val SLOT_RELOAD_HEADER = "RELOAD_CONTINUATION_SLOT_HEADER"
private const val MAX_JSON_WALK_DEPTH = 14
private const val MAX_YT_CONTINUATION_LEN = 4096
private const val MAX_RELATIVE_TIME_COUNT = 100_000L
private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3_600L
private const val SECONDS_PER_DAY = 86_400L
private const val DAYS_PER_WEEK = 7L
private const val DAYS_PER_MONTH = 30L
private const val DAYS_PER_YEAR = 365L
private const val RELATIVE_COUNT_GROUP = 1
private const val RELATIVE_UNIT_GROUP = 2
private const val YT_GO_TO_CHANNEL_PREFIX = "go to channel "

private val YT_INITIAL_DATA_MARKER_REGEX =
    Regex("""(?:var\s+ytInitialData|window\[\s*["']ytInitialData["']\s*\])\s*=\s*""")
private val INNERTUBE_API_KEY_REGEX = Regex(""""INNERTUBE_API_KEY"\s*:\s*"([^"]*)"""")
private val INNERTUBE_CLIENT_VER_REGEX = Regex(""""INNERTUBE_CLIENT_VERSION"\s*:\s*"([^"]*)"""")
private val YT_API_KEY_REGEX = Regex("""^[A-Za-z0-9_-]{1,256}$""")
private val YT_CLIENT_VERSION_REGEX = Regex("""^[A-Za-z0-9._-]{1,64}$""")
private val RELATIVE_TIME_REGEX =
    Regex(
        """(?:(?:streamed|premiered)\s+)?(\d+)\s*""" +
            """(seconds?|secs?|s|minutes?|mins?|months?|mos?|mo|m|hours?|hrs?|h|days?|d|weeks?|wks?|w|years?|yrs?|y)\s+ago""",
        RegexOption.IGNORE_CASE,
    )
private val VIEW_COUNT_REGEX = Regex("""\bviews?\b|\bwatching\b""", RegexOption.IGNORE_CASE)
private val REJECTED_LOCKUP_TYPES =
    setOf(
        "LOCKUP_CONTENT_TYPE_PLAYLIST",
        "LOCKUP_CONTENT_TYPE_CHANNEL",
        "LOCKUP_CONTENT_TYPE_RADIO",
        "LOCKUP_CONTENT_TYPE_PODCAST",
    )
private val NON_AUTHOR_EXACT_LABELS =
    setOf("live", "upcoming", "premiere", "premieres", "scheduled", "members only")
private val NON_AUTHOR_PREFIXES = listOf("scheduled ", "premieres ")

private val CONTAINER_KEYS =
    listOf(
        "richGridRenderer",
        "richGridRow",
        "richItemRenderer",
        "richSectionRenderer",
        "sectionListRenderer",
        "itemSectionRenderer",
        "playlistVideoListRenderer",
        "gridRenderer",
        "shelfRenderer",
        "expandedShelfContentsRenderer",
        KEY_CONTENT,
        KEY_CONTENTS,
        "items",
    )

internal data class YoutubeBrowsePage(
    val videos: List<ParsedFeedCandidateItem>,
    val continuation: String?,
    val apiKey: String?,
    val clientVersion: String?,
    val channelTitle: String? = null,
)

private data class OverlayBadgeInfo(
    val duration: String? = null,
    val hasShortsBadge: Boolean = false,
)

private class BrowseCollector(
    val now: Instant,
    val isPlaylist: Boolean,
    val defaultAuthor: String?,
) {
    val videos = ArrayList<ParsedFeedCandidateItem>()
    val seenIds = HashSet<String>()
    var continuation: String? = null

    fun addVideo(candidate: ParsedFeedCandidateItem?) {
        if (candidate == null) return
        val id = extractYoutubeVideoId(candidate.url) ?: candidate.url
        if (seenIds.add(id)) {
            videos.add(candidate)
        }
    }

    fun recordContinuation(token: String?) {
        val clean = token?.trim()
        if (continuation == null && isValidYoutubeContToken(clean)) {
            continuation = clean
        }
    }
}

internal fun isValidYoutubeApiKey(value: String?): Boolean =
    value != null && YT_API_KEY_REGEX.matches(value.trim())

internal fun isValidYoutubeClientVersion(value: String?): Boolean =
    value != null && YT_CLIENT_VERSION_REGEX.matches(value.trim())

internal fun isValidYoutubeContToken(value: String?): Boolean {
    val trimmed = value?.trim() ?: return false
    return trimmed.isNotEmpty() && trimmed.length <= MAX_YT_CONTINUATION_LEN
}

internal fun buildYoutubeBrowseContUrl(apiKey: String): String {
    val trimmed = apiKey.trim()
    require(isValidYoutubeApiKey(trimmed)) { "Invalid YouTube API key" }
    return "https://www.youtube.com/youtubei/v1/browse?key=${encodeQueryValue(trimmed)}"
}

internal fun buildYoutubeBrowsePostBody(
    continuation: String,
    clientVersion: String = DEFAULT_YT_CLIENT_VERSION,
): String {
    val cleanToken = continuation.trim()
    require(isValidYoutubeContToken(cleanToken)) { "Invalid YouTube continuation token" }
    val cleanVersion =
        clientVersion.trim().takeIf(::isValidYoutubeClientVersion) ?: DEFAULT_YT_CLIENT_VERSION
    return buildJsonObject {
        put(
            "context",
            buildJsonObject {
                put(
                    "client",
                    buildJsonObject {
                        put("clientName", "WEB")
                        put("clientVersion", cleanVersion)
                        put("hl", "en")
                        put("gl", "US")
                    },
                )
            },
        )
        put("continuation", cleanToken)
    }
        .toString()
}

private fun extractJsonStringForKey(
    html: String,
    regex: Regex,
    validator: (String) -> Boolean,
): String? =
    regex.findAll(html).firstNotNullOfOrNull { match ->
        match.groupValues.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() && validator(it) }
    }

internal fun extractInnertubeApiKey(html: String): String? =
    extractJsonStringForKey(html, INNERTUBE_API_KEY_REGEX, ::isValidYoutubeApiKey)

internal fun extractInnertubeClientVersion(html: String): String? =
    extractJsonStringForKey(html, INNERTUBE_CLIENT_VER_REGEX, ::isValidYoutubeClientVersion)

internal fun extractYtInitialDataJson(html: String): String? {
    for (match in YT_INITIAL_DATA_MARKER_REGEX.findAll(html)) {
        var idx = match.range.last + 1
        while (idx < html.length && html[idx].isWhitespace()) {
            idx++
        }
        if (idx < html.length && html[idx] == '{') {
            val extracted = scanBalancedJsonObject(html, idx)
            if (extracted != null) return extracted
        }
    }
    return null
}

internal fun scanBalancedJsonObject(source: String, startIdx: Int): String? {
    var depth = 0
    var inString = false
    var escaped = false
    for (idx in startIdx until source.length) {
        val ch = source[idx]
        if (inString) {
            inString = !(ch == '"' && !escaped)
            escaped = ch == '\\' && !escaped
        } else {
            if (ch == '"') {
                inString = true
            } else if (ch == '{') {
                depth++
            } else if (ch == '}') {
                depth--
                if (depth == 0) return source.substring(startIdx, idx + 1)
            }
        }
    }
    return null
}

internal fun parseYoutubeBrowseHtml(
    html: String,
    now: Instant = Instant.now(),
    isPlaylist: Boolean = false,
    defaultAuthor: String? = null,
): YoutubeBrowsePage {
    val initialJson =
        extractYtInitialDataJson(html) ?: error("Missing ytInitialData on YouTube page")
    val root =
        coreJson.parseToJsonElement(initialJson) as? JsonObject
            ?: error("Invalid ytInitialData JSON")
    val channelTitle = extractBrowsePageTitle(root, isPlaylist)
    val tabContent = findSelectedTabContent(root) ?: error("Missing YouTube video list content")
    val effectiveDefaultAuthor = defaultAuthor ?: if (isPlaylist) null else channelTitle
    val collector =
        BrowseCollector(now = now, isPlaylist = isPlaylist, defaultAuthor = effectiveDefaultAuthor)
    collectBrowseItems(tabContent, collector, depth = 0)
    return YoutubeBrowsePage(
        videos = collector.videos,
        continuation = collector.continuation,
        apiKey = extractInnertubeApiKey(html),
        clientVersion = extractInnertubeClientVersion(html) ?: DEFAULT_YT_CLIENT_VERSION,
        channelTitle = channelTitle,
    )
}

private fun extractBrowsePageTitle(root: JsonObject, isPlaylist: Boolean): String? {
    val metadata = root["metadata"] as? JsonObject
    val header = root["header"] as? JsonObject
    val microformat = root["microformat"] as? JsonObject
    val candidates =
        if (isPlaylist) {
            listOf(
                jsonStringAt(metadata, "playlistMetadataRenderer", KEY_TITLE),
                jsonStringAt(header, "playlistHeaderRenderer", KEY_TITLE, "simpleText"),
                jsonStringAt(header, "pageHeaderRenderer", "pageTitle"),
                jsonStringAt(microformat, "microformatDataRenderer", KEY_TITLE),
            )
        } else {
            listOf(
                jsonStringAt(metadata, "channelMetadataRenderer", KEY_TITLE),
                jsonStringAt(header, "pageHeaderRenderer", "pageTitle"),
                jsonStringAt(header, "c4TabbedHeaderRenderer", KEY_TITLE),
                jsonStringAt(microformat, "microformatDataRenderer", KEY_TITLE),
            )
        }
    return candidates.firstNotNullOfOrNull { raw -> raw?.let(::cleanYoutubeChannelTitle) }
}

private fun jsonStringAt(root: JsonObject?, vararg path: String): String? {
    var current: JsonElement? = root
    for (segment in path) {
        current = (current as? JsonObject)?.get(segment) ?: return null
    }
    return (current as? JsonPrimitive)?.contentOrNull
}

internal fun parseYoutubeContinuationJson(
    rawJson: String,
    now: Instant = Instant.now(),
    isPlaylist: Boolean = false,
    defaultAuthor: String? = null,
): YoutubeBrowsePage {
    val root =
        coreJson.parseToJsonElement(rawJson) as? JsonObject
            ?: error("Invalid YouTube continuation JSON")
    val collector =
        BrowseCollector(now = now, isPlaylist = isPlaylist, defaultAuthor = defaultAuthor)
    val actions =
        root.arr("onResponseReceivedActions").orEmpty() +
            root.arr("onResponseReceivedEndpoints").orEmpty()
    for (actionEl in actions) {
        val actionObj = actionEl as? JsonObject ?: continue
        val items = extractContActionItems(actionObj)
        if (items != null) {
            collectBrowseItems(items, collector, depth = 0)
        }
    }
    return YoutubeBrowsePage(
        videos = collector.videos,
        continuation = collector.continuation,
        apiKey = null,
        clientVersion = null,
    )
}

private fun extractContActionItems(actionObj: JsonObject): JsonArray? =
    actionObj.obj("appendContinuationItemsAction")?.arr("continuationItems")
        ?: actionObj
            .obj("reloadContinuationItemsCommand")
            ?.takeUnless { it.str("slot").equals(SLOT_RELOAD_HEADER, ignoreCase = true) }
            ?.arr("continuationItems")

internal fun parseRelativeYoutubeTime(raw: String?, now: Instant): String? {
    val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val match = RELATIVE_TIME_REGEX.find(clean) ?: return null
    val count =
        match.groupValues[RELATIVE_COUNT_GROUP].toLongOrNull()?.takeIf {
            it in 0L..MAX_RELATIVE_TIME_COUNT
        } ?: return null
    val unit = match.groupValues[RELATIVE_UNIT_GROUP].lowercase(Locale.ROOT)
    val deltaSeconds = relativeUnitToSeconds(unit) ?: return null
    val totalSeconds =
        runCatching { Math.multiplyExact(count, deltaSeconds) }.getOrNull() ?: return null
    val approxInstant =
        runCatching { now.minusSeconds(totalSeconds).truncatedTo(ChronoUnit.SECONDS) }.getOrNull()
            ?: return null
    return formatUtcMillisIso(approxInstant)
}

private fun relativeUnitToSeconds(unit: String): Long? =
    when (unit) {
        "s",
        "sec",
        "secs",
        "second",
        "seconds" -> 1L
        "m",
        "min",
        "mins",
        "minute",
        "minutes" -> SECONDS_PER_MINUTE
        "h",
        "hr",
        "hrs",
        "hour",
        "hours" -> SECONDS_PER_HOUR
        "d",
        "day",
        "days" -> SECONDS_PER_DAY
        "w",
        "wk",
        "wks",
        "week",
        "weeks" -> DAYS_PER_WEEK * SECONDS_PER_DAY
        "mo",
        "mos",
        "month",
        "months" -> DAYS_PER_MONTH * SECONDS_PER_DAY
        "y",
        "yr",
        "yrs",
        "year",
        "years" -> DAYS_PER_YEAR * SECONDS_PER_DAY
        else -> null
    }

private fun findSelectedTabContent(root: JsonObject): JsonElement? {
    val contents = root.obj(KEY_CONTENTS)
    val browse =
        contents?.obj("twoColumnBrowseResultsRenderer")
            ?: contents?.obj("singleColumnBrowseResultsRenderer")
    val tabs = browse?.arr("tabs").orEmpty()
    val tabRenderers = tabs.mapNotNull { (it as? JsonObject)?.obj("tabRenderer") }
    val selected =
        tabRenderers.firstOrNull { it.bool("selected") == true }
            ?: tabRenderers.firstOrNull { it.str(KEY_TITLE).equals("Videos", ignoreCase = true) }
            ?: tabRenderers.firstOrNull { it[KEY_CONTENT] != null }
    return selected?.get(KEY_CONTENT)
}

private fun collectBrowseItems(
    node: JsonElement,
    collector: BrowseCollector,
    depth: Int,
) {
    if (depth > MAX_JSON_WALK_DEPTH) return
    when (node) {
        is JsonArray -> node.forEach { child -> collectBrowseItems(child, collector, depth + 1) }
        is JsonObject -> collectBrowseObject(node, collector, depth)
        else -> Unit
    }
}

private fun collectBrowseObject(
    obj: JsonObject,
    collector: BrowseCollector,
    depth: Int,
) {
    val lockup = obj.obj("lockupViewModel")
    val legacyVideo =
        obj.obj("videoRenderer") ?: obj.obj("playlistVideoRenderer") ?: obj.obj("gridVideoRenderer")
    val continuationItem = obj.obj("continuationItemRenderer")
    when {
        lockup != null ->
            collector.addVideo(
                parseLockupViewModel(
                    lockup,
                    collector.now,
                    collector.isPlaylist,
                    collector.defaultAuthor,
                )
            )
        legacyVideo != null ->
            collector.addVideo(
                parseLegacyVideoRenderer(
                    legacyVideo,
                    collector.now,
                    collector.isPlaylist,
                    collector.defaultAuthor,
                )
            )
        continuationItem != null ->
            collector.recordContinuation(extractContinuationToken(continuationItem))
        else -> collectContainerChildren(obj, collector, depth)
    }
}

private fun collectContainerChildren(
    obj: JsonObject,
    collector: BrowseCollector,
    depth: Int,
) {
    val sectionList = obj.obj("sectionListRenderer")
    if (sectionList != null) {
        val playlistList = findPlaylistVideoList(sectionList)
        if (playlistList != null) {
            collectBrowseItems(playlistList, collector, depth + 1)
            return
        }
    }
    for (key in CONTAINER_KEYS) {
        obj[key]?.let { child -> collectBrowseItems(child, collector, depth + 1) }
    }
}

private fun findPlaylistVideoList(sectionList: JsonObject): JsonObject? {
    val sections = sectionList.arr(KEY_CONTENTS).orEmpty()
    for (sectionEl in sections) {
        val itemContents =
            (sectionEl as? JsonObject)?.obj("itemSectionRenderer")?.arr(KEY_CONTENTS).orEmpty()
        for (itemEl in itemContents) {
            val playlistRenderer = (itemEl as? JsonObject)?.obj("playlistVideoListRenderer")
            if (playlistRenderer != null) return playlistRenderer
        }
    }
    return null
}

private fun extractContinuationToken(continuationItem: JsonObject): String? {
    val fromEndpoint = continuationItem.obj("continuationEndpoint")?.let(::extractTokenFromEndpoint)
    if (fromEndpoint != null) return fromEndpoint
    val buttonCommand = continuationItem.obj("button")?.obj("buttonRenderer")?.obj("command")
    return buttonCommand?.let(::extractTokenFromEndpoint)
}

private fun extractTokenFromEndpoint(endpoint: JsonObject): String? {
    val direct = endpoint.obj("continuationCommand")?.str("token")?.takeIf { it.isNotBlank() }
    if (direct != null) return direct
    val commands = endpoint.obj("commandExecutorCommand")?.arr("commands").orEmpty()
    return commands.firstNotNullOfOrNull { cmdEl ->
        (cmdEl as? JsonObject)?.obj("continuationCommand")?.str("token")?.takeIf { it.isNotBlank() }
    }
}

private fun parseLockupViewModel(
    obj: JsonObject,
    now: Instant,
    isPlaylist: Boolean,
    defaultAuthor: String?,
): ParsedFeedCandidateItem? {
    val command = extractLockupCommand(obj)
    val navUrl = command?.obj("commandMetadata")?.obj("webCommandMetadata")?.str(KEY_URL)
    if (!isAllowedLockupVideo(obj, navUrl)) return null
    val videoId =
        obj.str("contentId")?.trim()?.takeIf(::isValidYoutubeVideoId)
            ?: navUrl?.let(::extractVideoIdFromNavUrl)
            ?: return null
    val overlayInfo = extractLockupOverlayInfo(obj)
    val isShort =
        obj.str("contentType").equals("LOCKUP_CONTENT_TYPE_SHORT", ignoreCase = true) ||
            command?.containsKey("reelWatchEndpoint") == true ||
            navUrl?.contains("/shorts/", ignoreCase = true) == true ||
            overlayInfo.hasShortsBadge
    val metaVm = obj.obj(KEY_METADATA)?.obj("lockupMetadataViewModel")
    val canonicalUrl = canonicalYoutubeWatchUrl(videoId)
    val title =
        metaVm?.obj(KEY_TITLE)?.str(KEY_CONTENT)?.trim()?.takeIf { it.isNotEmpty() } ?: canonicalUrl
    val rows =
        metaVm?.obj(KEY_METADATA)?.obj("contentMetadataViewModel")?.arr("metadataRows").orEmpty()
    val author = resolveLockupAuthor(metaVm, rows, isPlaylist, defaultAuthor)
    return ParsedFeedCandidateItem(
        title = title,
        url = canonicalUrl,
        author = author,
        publishedAt = extractLockupPublishedIso(rows, now),
        summary = "",
        contentHtml = null,
        thumbnailUrl = extractLockupThumbnail(obj, videoId),
        contentType = CONTENT_TYPE_VIDEO,
        duration = overlayInfo.duration,
        authors = listOfNotNull(author),
        isShort = isShort,
    )
}

private fun isAllowedLockupVideo(obj: JsonObject, navUrl: String?): Boolean {
    val contentType = obj.str("contentType")?.trim()?.uppercase(Locale.ROOT).orEmpty()
    if (contentType.isNotEmpty()) {
        val isRejectedType =
            contentType in REJECTED_LOCKUP_TYPES ||
                "VIDEO" !in contentType && "SHORT" !in contentType
        if (isRejectedType) return false
    }
    return !isNonVideoNavUrl(navUrl)
}

private fun isNonVideoNavUrl(navUrl: String?): Boolean {
    val trimmed = navUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    val path =
        if (
                trimmed.startsWith("http://", ignoreCase = true) ||
                    trimmed.startsWith("https://", ignoreCase = true)
            ) {
                runCatching { URI(trimmed).path.orEmpty() }.getOrDefault("")
            } else {
                trimmed
            }
            .lowercase(Locale.ROOT)
    return path.startsWith("/playlist") || path.startsWith("/channel/") || path.startsWith("/@")
}

private fun extractLockupCommand(obj: JsonObject): JsonObject? =
    obj.obj("rendererContext")?.obj("commandContext")?.obj("onTap")?.obj("innertubeCommand")

private fun resolveLockupAuthor(
    metaVm: JsonObject?,
    rows: List<JsonElement>,
    isPlaylist: Boolean,
    defaultAuthor: String?,
): String? {
    val avatarLabel = metaVm?.obj("image")?.obj("decoratedAvatarViewModel")?.str("a11yLabel")
    val fromAvatar = cleanAvatarChannelLabel(avatarLabel)
    if (fromAvatar != null) return fromAvatar
    val fromRows = if (isPlaylist) extractLockupRowAuthor(rows) else null
    return fromRows ?: if (!isPlaylist) defaultAuthor else null
}

private fun cleanAvatarChannelLabel(raw: String?): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val cleaned =
        if (trimmed.lowercase(Locale.ROOT).startsWith(YT_GO_TO_CHANNEL_PREFIX)) {
            trimmed.substring(YT_GO_TO_CHANNEL_PREFIX.length).trim()
        } else {
            trimmed
        }
    return cleaned.takeIf { it.isNotEmpty() }
}

private fun extractLockupRowAuthor(rows: List<JsonElement>): String? {
    val firstRow = rows.firstOrNull() as? JsonObject ?: return null
    val parts = firstRow.arr("metadataParts").orEmpty()
    val firstText =
        (parts.firstOrNull() as? JsonObject)?.obj(KEY_TEXT)?.str(KEY_CONTENT)?.trim()?.takeIf {
            it.isNotEmpty()
        } ?: return null
    return if (isNonAuthorMetadataLabel(firstText)) null else firstText
}

private fun isNonAuthorMetadataLabel(text: String): Boolean {
    val lower = text.trim().lowercase(Locale.ROOT)
    return lower in NON_AUTHOR_EXACT_LABELS ||
        NON_AUTHOR_PREFIXES.any { lower.startsWith(it) } ||
        VIEW_COUNT_REGEX.containsMatchIn(text) ||
        RELATIVE_TIME_REGEX.containsMatchIn(text)
}

private fun extractLockupPublishedIso(rows: List<JsonElement>, now: Instant): String? {
    for (rowEl in rows) {
        val parts = (rowEl as? JsonObject)?.arr("metadataParts").orEmpty()
        for (partEl in parts) {
            val part = partEl as? JsonObject ?: continue
            val parsed =
                parseRelativeYoutubeTime(part.str("accessibilityLabel"), now)
                    ?: parseRelativeYoutubeTime(part.obj(KEY_TEXT)?.str(KEY_CONTENT), now)
            if (parsed != null) return parsed
        }
    }
    return null
}

private fun extractLockupThumbnail(obj: JsonObject, videoId: String): String {
    val sources =
        obj.obj("contentImage")?.obj("thumbnailViewModel")?.obj("image")?.arr("sources").orEmpty()
    return pickLargestThumbnailUrl(sources) ?: fallbackYoutubeThumbnail(videoId)
}

private fun extractLockupOverlayInfo(obj: JsonObject): OverlayBadgeInfo {
    val overlays = obj.obj("contentImage")?.obj("thumbnailViewModel")?.arr(KEY_OVERLAYS).orEmpty()
    var duration: String? = null
    var hasShorts = false
    for (overlayEl in overlays) {
        val overlayObj = overlayEl as? JsonObject ?: continue
        val badges =
            overlayObj.obj("thumbnailBottomOverlayViewModel")?.arr(KEY_BADGES).orEmpty() +
                overlayObj.obj("thumbnailOverlayBadgeViewModel")?.arr("thumbnailBadges").orEmpty()
        for (badgeEl in badges) {
            val badgeVm = (badgeEl as? JsonObject)?.obj("thumbnailBadgeViewModel") ?: continue
            val badgeText = badgeVm.str(KEY_TEXT)
            val badgeStyle = badgeVm.str("badgeStyle").orEmpty()
            if (
                badgeText.equals(LABEL_SHORTS, ignoreCase = true) ||
                    badgeStyle.contains(LABEL_SHORTS, ignoreCase = true)
            ) {
                hasShorts = true
            } else if (duration == null) {
                duration = parseClockDurationLabel(badgeText)
            }
        }
    }
    return OverlayBadgeInfo(duration = duration, hasShortsBadge = hasShorts)
}

private fun parseLegacyVideoRenderer(
    obj: JsonObject,
    now: Instant,
    isPlaylist: Boolean,
    defaultAuthor: String?,
): ParsedFeedCandidateItem? {
    if (obj.bool("isPlayable") == false) return null
    val videoId = obj.str("videoId")?.trim()?.takeIf(::isValidYoutubeVideoId) ?: return null
    val nav = obj.obj("navigationEndpoint")
    val navUrl = nav?.obj("commandMetadata")?.obj("webCommandMetadata")?.str(KEY_URL)
    val overlayInfo = extractLegacyOverlayInfo(obj)
    val isShort =
        nav?.containsKey("reelWatchEndpoint") == true ||
            navUrl?.contains("/shorts/", ignoreCase = true) == true ||
            overlayInfo.hasShortsBadge
    val canonicalUrl = canonicalYoutubeWatchUrl(videoId)
    val title = extractYtText(obj[KEY_TITLE]) ?: canonicalUrl
    val author =
        extractYtText(obj["shortBylineText"])
            ?: extractYtText(obj["ownerText"])
            ?: extractYtText(obj["longBylineText"])
            ?: if (!isPlaylist) defaultAuthor else null
    val thumbnails = obj.obj("thumbnail")?.arr("thumbnails").orEmpty()
    return ParsedFeedCandidateItem(
        title = title,
        url = canonicalUrl,
        author = author,
        publishedAt = extractLegacyPublishedIso(obj, now),
        summary = "",
        contentHtml = null,
        thumbnailUrl = pickLargestThumbnailUrl(thumbnails) ?: fallbackYoutubeThumbnail(videoId),
        contentType = CONTENT_TYPE_VIDEO,
        duration = extractLegacyDuration(obj, overlayInfo.duration),
        authors = listOfNotNull(author),
        isShort = isShort,
    )
}

private fun extractLegacyPublishedIso(obj: JsonObject, now: Instant): String? {
    val direct = parseRelativeYoutubeTime(extractYtText(obj["publishedTimeText"]), now)
    if (direct != null) return direct
    val infoRuns = obj.obj("videoInfo")?.arr(KEY_RUNS).orEmpty()
    return infoRuns.firstNotNullOfOrNull { runEl ->
        parseRelativeYoutubeTime((runEl as? JsonObject)?.str(KEY_TEXT), now)
    }
}

private fun extractLegacyDuration(obj: JsonObject, overlayDuration: String?): String? =
    parseClockDurationLabel(extractYtText(obj["lengthText"]))
        ?: obj.longValue("lengthSeconds")?.let(::formatDurationSecondsLabel)
        ?: overlayDuration

private fun extractLegacyOverlayInfo(obj: JsonObject): OverlayBadgeInfo {
    val overlays = obj.arr("thumbnailOverlays").orEmpty()
    var duration: String? = null
    var hasShorts = false
    for (overlayEl in overlays) {
        val status =
            (overlayEl as? JsonObject)?.obj("thumbnailOverlayTimeStatusRenderer") ?: continue
        val style = status.str("style").orEmpty()
        val label = extractYtText(status[KEY_TEXT])
        if (
            style.equals(LABEL_SHORTS, ignoreCase = true) ||
                label.equals(LABEL_SHORTS, ignoreCase = true)
        ) {
            hasShorts = true
        } else if (duration == null) {
            duration = parseClockDurationLabel(label)
        }
    }
    return OverlayBadgeInfo(duration = duration, hasShortsBadge = hasShorts)
}

private fun parseClockDurationLabel(raw: String?): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() && ':' in it } ?: return null
    val seconds = parseDurationToSecondsLong(trimmed) ?: return null
    return formatDurationSecondsLabel(seconds)
}

private fun pickLargestThumbnailUrl(sources: List<JsonElement>): String? {
    val valid = sources.mapNotNull { el ->
        val obj = el as? JsonObject
        val url = obj?.str(KEY_URL)?.trim()?.takeIf(::isSyncablePublicUrl)
        url?.let { it to (obj.int("width") ?: 0) }
    }
    if (valid.isEmpty()) return null
    val maxWidth = valid.maxOf { it.second }
    return if (maxWidth > 0) {
        valid.lastOrNull { it.second == maxWidth }?.first
    } else {
        valid.last().first
    }
}

private fun fallbackYoutubeThumbnail(videoId: String): String =
    "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"

private fun extractVideoIdFromNavUrl(navUrl: String): String? {
    val fullUrl =
        if (
            navUrl.startsWith("http://", ignoreCase = true) ||
                navUrl.startsWith("https://", ignoreCase = true)
        ) {
            navUrl
        } else {
            val normalizedPath = if (navUrl.startsWith("/")) navUrl else "/$navUrl"
            "https://www.youtube.com$normalizedPath"
        }
    return extractYoutubeVideoId(fullUrl)
}

private fun extractYtText(element: JsonElement?): String? {
    val obj = element as? JsonObject ?: return null
    val simple = obj.str("simpleText")?.trim()?.takeIf { it.isNotEmpty() }
    if (simple != null) return simple
    val runs = obj.arr(KEY_RUNS).orEmpty()
    val combined = runs.mapNotNull { (it as? JsonObject)?.str(KEY_TEXT) }.joinToString("").trim()
    return combined.takeIf { it.isNotEmpty() }
}

private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

private fun JsonObject.longValue(key: String): Long? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    return primitive.longOrNull ?: primitive.contentOrNull?.trim()?.toLongOrNull()
}

private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
