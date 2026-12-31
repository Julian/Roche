package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.SYNC_MAX_URL_LEN
import com.grayvines.roche.core.isPlaceholderFeedTitle
import com.grayvines.roche.core.isSubscriptionWrapperUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.selectRasterHttpsFaviconUrl
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.model.FeedType
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import uniffi.roche_core_ffi.feedDiscoverMetadata
import uniffi.roche_core_ffi.feedExtractOvercastItunesId

private const val ITUNES_LOOKUP_BASE_URL = "https://itunes.apple.com/lookup"
private const val MAX_ITUNES_LOOKUP_BYTES = 1024 * 1024
private const val ITUNES_LOOKUP_TIMEOUT_MS = 6_000L
private const val DIRECTORY_HTML_TIMEOUT_MS = 8_000L
private const val MAX_APPLE_PODCAST_ID_DIGITS = 20
private const val SPOTIFY_PODCAST_ERROR =
    "Spotify does not expose public RSS feed URLs for podcasts. Please paste the podcast's RSS feed URL or an Apple Podcasts link instead."

private val PODCAST_DIRECTORY_HOSTS =
    setOf(
        "podcasts.apple.com",
        "itunes.apple.com",
        "overcast.fm",
        "www.overcast.fm",
        "pca.st",
        "www.pca.st",
        "pocketcasts.com",
        "www.pocketcasts.com",
        "play.pocketcasts.com",
        "open.spotify.com",
        "play.spotify.com",
        "spotify.com",
        "www.spotify.com",
    )

private val SPOTIFY_HOSTS =
    setOf("open.spotify.com", "play.spotify.com", "spotify.com", "www.spotify.com")
private val APPLE_PODCAST_HOSTS = setOf("podcasts.apple.com", "itunes.apple.com")
private val OVERCAST_HOSTS = setOf("overcast.fm", "www.overcast.fm")
private val POCKET_CASTS_SHORT_HOSTS = setOf("pca.st", "www.pca.st")
private val POCKET_CASTS_WEB_HOSTS =
    setOf("pocketcasts.com", "www.pocketcasts.com", "play.pocketcasts.com")

internal sealed interface PodcastDirectoryUrl {
    data object Spotify : PodcastDirectoryUrl

    data class ApplePodcasts(val appleId: String) : PodcastDirectoryUrl

    data class OvercastItunes(val appleId: String) : PodcastDirectoryUrl

    data object OvercastShare : PodcastDirectoryUrl

    data object PocketCasts : PodcastDirectoryUrl
}

internal data class ItunesPodcastLookup(
    val feedUrl: String,
    val collectionName: String?,
    val artworkUrl: String?,
)

internal sealed interface ItunesLookupOutcome {
    data class Found(val lookup: ItunesPodcastLookup) : ItunesLookupOutcome

    data class SsrfBlocked(val message: String) : ItunesLookupOutcome

    data object NotFound : ItunesLookupOutcome
}

internal fun normalizedDirectoryHost(rawUrl: String): String? = runCatching {
    URI(rawUrl).host
}
    .getOrNull()
    ?.trim()
    ?.trimEnd('.')
    ?.lowercase(Locale.ROOT)
    ?.takeIf { it.isNotEmpty() }

internal fun isPodcastDirectoryHost(host: String?): Boolean =
    host?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT) in PODCAST_DIRECTORY_HOSTS

internal fun isSubscribablePodcastDirectoryUrl(rawUrl: String): Boolean =
    classifyPodcastDirectoryUrl(rawUrl)?.let { it != PodcastDirectoryUrl.Spotify } == true

internal fun classifyPodcastDirectoryUrl(rawUrl: String): PodcastDirectoryUrl? {
    val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    if (scheme != "http" && scheme != "https") return null
    val host = uri.host?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT) ?: return null
    return if (isSpotifyPodcastUrl(uri, host)) {
        PodcastDirectoryUrl.Spotify
    } else {
        extractApplePodcastsId(uri, host)?.let(PodcastDirectoryUrl::ApplePodcasts)
            ?: extractOvercastItunesId(uri, host)?.let(PodcastDirectoryUrl::OvercastItunes)
            ?: if (isOvercastShareUrl(uri, host)) {
                PodcastDirectoryUrl.OvercastShare
            } else if (isPocketCastsPodcastUrl(uri, host)) {
                PodcastDirectoryUrl.PocketCasts
            } else {
                null
            }
    }
}

private fun parseValidNumericPodcastId(rawDigits: String): String? {
    val valid =
        rawDigits.isNotEmpty() &&
            rawDigits.length <= MAX_APPLE_PODCAST_ID_DIGITS &&
            rawDigits.all { it in '0'..'9' } &&
            rawDigits.any { it != '0' }
    return rawDigits.takeIf { valid }
}

private fun stripPrefixIgnoreCase(text: String, prefix: String): String? =
    if (text.length >= prefix.length && text.startsWith(prefix, ignoreCase = true)) {
        text.substring(prefix.length)
    } else {
        null
    }

private fun nonEmptyPathSegments(uri: URI): List<String> =
    uri.path.orEmpty().split('/').filter { it.isNotEmpty() }

private fun isSpotifyPodcastUrl(uri: URI, host: String): Boolean {
    if (host !in SPOTIFY_HOSTS) return false
    val segments = nonEmptyPathSegments(uri)
    var idx = 0
    while (idx < segments.size) {
        val seg = segments[idx]
        if (seg.equals("embed", ignoreCase = true) || stripPrefixIgnoreCase(seg, "intl-") != null) {
            idx++
        } else {
            break
        }
    }
    val typeSeg = segments.getOrNull(idx) ?: return false
    val idSeg = segments.getOrNull(idx + 1)?.trim().orEmpty()
    val isShowOrEpisode =
        typeSeg.equals("show", ignoreCase = true) || typeSeg.equals("episode", ignoreCase = true)
    return isShowOrEpisode && idSeg.isNotEmpty()
}

private fun isPodcastPathSegment(segment: String): Boolean =
    segment.equals(SEGMENT_PODCAST, ignoreCase = true) ||
        segment.equals(SEGMENT_PODCASTS, ignoreCase = true)

private fun extractApplePodcastsId(uri: URI, host: String): String? {
    if (host !in APPLE_PODCAST_HOSTS) return null
    val segments = nonEmptyPathSegments(uri)
    val hasPodcastSeg = segments.any(::isPodcastPathSegment)
    val hasMt2Query =
        uri.rawQuery.orEmpty().split('&').any { pair ->
            val key = pair.substringBefore('=')
            val value = pair.substringAfter('=', "")
            key == "mt" && value == "2"
        }
    if (!hasPodcastSeg && !hasMt2Query) return null
    return segments.asReversed().firstNotNullOfOrNull { seg ->
        stripPrefixIgnoreCase(seg, "id")?.let(::parseValidNumericPodcastId)
    }
}

private fun extractOvercastItunesId(uri: URI, host: String): String? {
    if (host !in OVERCAST_HOSTS) return null
    val firstSeg = nonEmptyPathSegments(uri).firstOrNull() ?: return null
    return stripPrefixIgnoreCase(firstSeg, "itunes")?.let(::parseValidNumericPodcastId)
}

private fun isOvercastShareUrl(uri: URI, host: String): Boolean {
    if (host !in OVERCAST_HOSTS) return false
    val firstSeg = nonEmptyPathSegments(uri).firstOrNull() ?: return false
    return firstSeg.startsWith('+') && firstSeg.length > 1
}

private fun isPocketCastsPodcastUrl(uri: URI, host: String): Boolean {
    val segments = nonEmptyPathSegments(uri)
    return when (host) {
        in POCKET_CASTS_SHORT_HOSTS -> segments.isNotEmpty()
        in POCKET_CASTS_WEB_HOSTS ->
            segments.indexOfFirst(::isPodcastPathSegment).let { it != -1 && it + 1 < segments.size }
        else -> false
    }
}

internal fun extractOvercastItunesIdFromHtml(rawHtml: String, baseUrl: String): String? =
    feedExtractOvercastItunesId(rawHtml, baseUrl)

private const val SEGMENT_PODCAST = "podcast"
private const val SEGMENT_PODCASTS = "podcasts"

internal fun parseItunesLookupResponse(
    rawJson: String,
    expectedAppleId: String,
): ItunesLookupOutcome {
    val root =
        runCatching { Json.parseToJsonElement(rawJson).jsonObject }.getOrNull()
            ?: return ItunesLookupOutcome.NotFound
    val results =
        runCatching { root["results"]?.jsonArray }.getOrNull()
            ?: return ItunesLookupOutcome.NotFound
    for (element in results) {
        val item = runCatching { element.jsonObject }.getOrNull() ?: continue
        val outcome = parseSingleItunesLookupItem(item, expectedAppleId)
        if (outcome != null) return outcome
    }
    return ItunesLookupOutcome.NotFound
}

private fun parseSingleItunesLookupItem(
    item: JsonObject,
    expectedAppleId: String,
): ItunesLookupOutcome? {
    if (!matchesItunesPodcastItem(item, expectedAppleId)) return null
    val rawFeedUrl = item.optString("feedUrl") ?: return null
    if (rawFeedUrl.length > SYNC_MAX_URL_LEN) return ItunesLookupOutcome.NotFound
    if (!isSyncablePublicUrl(rawFeedUrl)) {
        return ItunesLookupOutcome.SsrfBlocked(
            "Apple Podcasts directory returned a disallowed feed URL"
        )
    }
    if (isSubscriptionWrapperUrl(rawFeedUrl)) return ItunesLookupOutcome.NotFound
    val collectionName =
        item.optString("collectionName")?.takeUnless { isPlaceholderFeedTitle(it, rawFeedUrl) }
    val rawArtwork = item.optString("artworkUrl600") ?: item.optString("artworkUrl100")
    val artworkUrl = selectRasterHttpsFaviconUrl(rawArtwork, rawFeedUrl)
    return ItunesLookupOutcome.Found(
        ItunesPodcastLookup(
            feedUrl = rawFeedUrl,
            collectionName = collectionName,
            artworkUrl = artworkUrl,
        )
    )
}

private fun matchesItunesPodcastItem(item: JsonObject, expectedAppleId: String): Boolean {
    val kind = item["kind"]
    val kindValid =
        kind == null ||
            kind is JsonNull ||
            item.optString("kind")?.equals("podcast", ignoreCase = true) == true
    val wrapper = item["wrapperType"]
    val wrapperValid =
        wrapper == null ||
            wrapper is JsonNull ||
            item.optString("wrapperType")?.let {
                it.equals("track", ignoreCase = true) || it.equals("collection", ignoreCase = true)
            } == true
    val collectionIdValid =
        item["collectionId"]?.let { matchesExpectedCollectionId(it, expectedAppleId) } ?: true
    return kindValid && wrapperValid && collectionIdValid
}

private fun matchesExpectedCollectionId(value: JsonElement, expectedAppleId: String): Boolean =
    when (value) {
        is JsonNull -> true
        is JsonPrimitive ->
            if (value.isString) {
                value.content.trim() == expectedAppleId
            } else {
                value.longOrNull?.toString() == expectedAppleId
            }
        else -> false
    }

private fun JsonObject.optString(key: String): String? {
    val prim = this[key] as? JsonPrimitive ?: return null
    if (!prim.isString) return null
    return prim.content.trim().takeIf { it.isNotEmpty() }
}

internal suspend fun discoverPodcastDirectoryFeed(
    publicWebFetcher: PublicWebFetcher,
    directory: PodcastDirectoryUrl,
    directoryUrl: String,
    explicitFeedType: FeedType?,
    inputHintFeedType: String?,
): DiscoveredFeedResult =
    when (directory) {
        PodcastDirectoryUrl.Spotify -> throw IllegalArgumentException(SPOTIFY_PODCAST_ERROR)
        is PodcastDirectoryUrl.ApplePodcasts ->
            resolveApplePodcastsDirectory(
                publicWebFetcher = publicWebFetcher,
                appleId = directory.appleId,
                explicitFeedType = explicitFeedType,
            )
        is PodcastDirectoryUrl.OvercastItunes ->
            resolveOvercastItunesDirectory(
                publicWebFetcher = publicWebFetcher,
                appleId = directory.appleId,
                directoryUrl = directoryUrl,
                explicitFeedType = explicitFeedType,
                inputHintFeedType = inputHintFeedType,
            )
        PodcastDirectoryUrl.OvercastShare ->
            resolveOvercastShareDirectory(
                publicWebFetcher = publicWebFetcher,
                directoryUrl = directoryUrl,
                explicitFeedType = explicitFeedType,
                inputHintFeedType = inputHintFeedType,
            )
        PodcastDirectoryUrl.PocketCasts ->
            resolvePocketCastsDirectory(
                publicWebFetcher = publicWebFetcher,
                directoryUrl = directoryUrl,
                explicitFeedType = explicitFeedType,
                inputHintFeedType = inputHintFeedType,
            )
    }

private suspend fun lookupApplePodcastById(
    publicWebFetcher: PublicWebFetcher,
    appleId: String,
): ItunesLookupOutcome {
    val encodedId = URLEncoder.encode(appleId, StandardCharsets.UTF_8.name())
    val lookupUrl = "$ITUNES_LOOKUP_BASE_URL?id=$encodedId&entity=podcast"
    val rawJson =
        withTimeoutOrNull(ITUNES_LOOKUP_TIMEOUT_MS) {
            publicWebFetcher.fetchJson(lookupUrl, maxBytes = MAX_ITUNES_LOOKUP_BYTES).getOrNull()
        } ?: return ItunesLookupOutcome.NotFound
    return parseItunesLookupResponse(rawJson, appleId)
}

private suspend fun resolveItunesLookupTarget(
    publicWebFetcher: PublicWebFetcher,
    lookup: ItunesPodcastLookup,
    explicitFeedType: FeedType?,
): DiscoveredFeedResult {
    val effectiveHint = if (explicitFeedType == null) FeedType.PODCAST.wireValue else null
    val resolved =
        probeDirectOrHtmlFeed(
            publicWebFetcher = publicWebFetcher,
            siteUrl = lookup.feedUrl,
            explicitFeedType = explicitFeedType,
            inputHintFeedType = effectiveHint,
            allowPageAsSiteUrl = true,
        )
    val resolvedType =
        explicitFeedType
            ?: when (resolved.resolvedFeedType) {
                FeedType.YOUTUBE,
                FeedType.ARXIV -> resolved.resolvedFeedType
                FeedType.RSS,
                FeedType.PODCAST,
                FeedType.SAVED -> FeedType.PODCAST
            }
    return resolved.copy(
        siteTitle = resolved.siteTitle?.takeIf { it.isNotBlank() } ?: lookup.collectionName,
        thumbnailUrl = resolved.thumbnailUrl?.takeIf { it.isNotBlank() } ?: lookup.artworkUrl,
        resolvedFeedType = resolvedType,
    )
}

private suspend fun resolveApplePodcastsDirectory(
    publicWebFetcher: PublicWebFetcher,
    appleId: String,
    explicitFeedType: FeedType?,
): DiscoveredFeedResult =
    when (val outcome = lookupApplePodcastById(publicWebFetcher, appleId)) {
        is ItunesLookupOutcome.Found ->
            resolveItunesLookupTarget(publicWebFetcher, outcome.lookup, explicitFeedType)
        is ItunesLookupOutcome.SsrfBlocked -> throw IllegalArgumentException(outcome.message)
        ItunesLookupOutcome.NotFound ->
            throw IllegalArgumentException(
                "Could not resolve a public RSS feed URL for Apple Podcasts show id$appleId. " +
                    "The show may not publish a public RSS feed."
            )
    }

private suspend fun resolveOvercastItunesDirectory(
    publicWebFetcher: PublicWebFetcher,
    appleId: String,
    directoryUrl: String,
    explicitFeedType: FeedType?,
    inputHintFeedType: String?,
): DiscoveredFeedResult {
    when (val outcome = lookupApplePodcastById(publicWebFetcher, appleId)) {
        is ItunesLookupOutcome.Found ->
            return resolveItunesLookupTarget(publicWebFetcher, outcome.lookup, explicitFeedType)
        is ItunesLookupOutcome.SsrfBlocked -> throw IllegalArgumentException(outcome.message)
        ItunesLookupOutcome.NotFound -> Unit
    }
    val (target, _) =
        discoverDirectoryHtmlPage(
            publicWebFetcher = publicWebFetcher,
            directoryUrl = directoryUrl,
            explicitFeedType = explicitFeedType,
            inputHintFeedType = inputHintFeedType,
            extractOvercastItunes = false,
        )
    return target
        ?: throw IllegalArgumentException(
            "Could not resolve a public RSS feed URL from Overcast page $directoryUrl. " +
                "Try pasting the podcast's RSS feed URL directly instead."
        )
}

private suspend fun resolveOvercastShareDirectory(
    publicWebFetcher: PublicWebFetcher,
    directoryUrl: String,
    explicitFeedType: FeedType?,
    inputHintFeedType: String?,
): DiscoveredFeedResult {
    val (target, linkedAppleId) =
        discoverDirectoryHtmlPage(
            publicWebFetcher = publicWebFetcher,
            directoryUrl = directoryUrl,
            explicitFeedType = explicitFeedType,
            inputHintFeedType = inputHintFeedType,
            extractOvercastItunes = true,
        )
    if (target != null) return target
    if (linkedAppleId != null) {
        when (val outcome = lookupApplePodcastById(publicWebFetcher, linkedAppleId)) {
            is ItunesLookupOutcome.Found ->
                return resolveItunesLookupTarget(publicWebFetcher, outcome.lookup, explicitFeedType)
            is ItunesLookupOutcome.SsrfBlocked -> throw IllegalArgumentException(outcome.message)
            ItunesLookupOutcome.NotFound -> Unit
        }
    }
    throw IllegalArgumentException(
        "Could not resolve a public RSS feed URL from Overcast page $directoryUrl. " +
            "Try pasting the podcast's RSS feed URL directly instead."
    )
}

private suspend fun resolvePocketCastsDirectory(
    publicWebFetcher: PublicWebFetcher,
    directoryUrl: String,
    explicitFeedType: FeedType?,
    inputHintFeedType: String?,
): DiscoveredFeedResult {
    val (target, _) =
        discoverDirectoryHtmlPage(
            publicWebFetcher = publicWebFetcher,
            directoryUrl = directoryUrl,
            explicitFeedType = explicitFeedType,
            inputHintFeedType = inputHintFeedType,
            extractOvercastItunes = false,
        )
    return target
        ?: throw IllegalArgumentException(
            "Could not find a public RSS feed URL on Pocket Casts page $directoryUrl. " +
                "Try pasting the podcast's RSS feed URL or an Apple Podcasts link instead."
        )
}

private suspend fun discoverDirectoryHtmlPage(
    publicWebFetcher: PublicWebFetcher,
    directoryUrl: String,
    explicitFeedType: FeedType?,
    inputHintFeedType: String?,
    extractOvercastItunes: Boolean,
): Pair<DiscoveredFeedResult?, String?> {
    val html =
        withTimeoutOrNull(DIRECTORY_HTML_TIMEOUT_MS) {
            publicWebFetcher.fetchHtml(directoryUrl).getOrNull()
        } ?: return null to null
    val meta = feedDiscoverMetadata(rawHtml = html, baseUrl = directoryUrl)
    val linkedAppleId =
        if (extractOvercastItunes) {
            extractOvercastItunesIdFromHtml(html, directoryUrl)
        } else {
            null
        }
    val pageHost = normalizedDirectoryHost(directoryUrl)
    val filteredCandidates =
        meta.candidates.filter { cand ->
            val host = normalizedDirectoryHost(cand)
            host != null && !isPodcastDirectoryHost(host) && host != pageHost
        }
    val effectiveHint =
        inputHintFeedType ?: if (explicitFeedType == null) FeedType.PODCAST.wireValue else null
    val target =
        probeCandidateListOrNull(
            publicWebFetcher = publicWebFetcher,
            effectiveSiteUrl = directoryUrl,
            isYoutubeHtmlPage = false,
            candidates = filteredCandidates,
            meta = meta,
            explicitWire = explicitFeedType?.wireValue,
            inputHintFeedType = effectiveHint,
            allowPodcastAutoDetect = explicitFeedType == null,
            allowPageAsSiteUrl = false,
        )
    return target to linkedAppleId
}
