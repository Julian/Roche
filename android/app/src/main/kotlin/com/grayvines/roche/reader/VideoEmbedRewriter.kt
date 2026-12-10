@file:Suppress("MatchingDeclarationName")

package com.grayvines.roche.reader

import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.isValidYoutubeVideoId
import com.grayvines.roche.core.resolveArticleImageUrl
import java.net.URI
import java.util.Locale
import org.jsoup.nodes.Element

internal const val VIDEO_EMBED_FIGURE_CLASS = "video-embed"

private data class RecognizedVideoEmbed(
    val watchUrl: String,
    val posterUrl: String?,
    val providerLabel: String,
    val title: String?,
)

internal fun rewriteVideoEmbeds(root: Element, baseUrl: String) {
    for (element in root.select(VIDEO_EMBED_SOURCE_SELECTOR).toList()) {
        if (element.parent() == null) continue
        val embed = recognizeVideoEmbed(element, baseUrl)
        if (embed != null) {
            element.replaceWith(buildVideoEmbedFigure(embed))
        } else {
            element.remove()
        }
    }
}

private fun recognizeVideoEmbed(element: Element, baseUrl: String): RecognizedVideoEmbed? =
    when (element.normalName()) {
        TAG_LITE_YOUTUBE -> recognizeLiteYoutube(element, baseUrl)
        TAG_LITE_VIMEO -> recognizeLiteVimeo(element, baseUrl)
        TAG_IFRAME -> recognizeVideoIframe(element, baseUrl)
        else -> null
    }

private fun recognizeLiteYoutube(element: Element, baseUrl: String): RecognizedVideoEmbed? {
    val videoId = element.attr(ATTR_VIDEOID).trim()
    if (
        !isValidYoutubeVideoId(videoId) ||
            videoId.equals(YOUTUBE_PLAYLIST_SENTINEL, ignoreCase = true)
    ) {
        return null
    }
    val posterUrl =
        resolveSafePosterUrl(element.attr(ATTR_POSTER), baseUrl)
            ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
    return RecognizedVideoEmbed(
        watchUrl = "https://www.youtube.com/watch?v=$videoId",
        posterUrl = posterUrl,
        providerLabel = PROVIDER_YOUTUBE,
        title = extractCleanVideoEmbedTitle(element),
    )
}

private fun recognizeLiteVimeo(element: Element, baseUrl: String): RecognizedVideoEmbed? {
    val videoId = element.attr(ATTR_VIDEOID).trim()
    if (!VIMEO_ID_REGEX.matches(videoId)) return null
    val posterUrl = resolveSafePosterUrl(element.attr(ATTR_POSTER), baseUrl)
    return RecognizedVideoEmbed(
        watchUrl = "https://vimeo.com/$videoId",
        posterUrl = posterUrl,
        providerLabel = PROVIDER_VIMEO,
        title = extractCleanVideoEmbedTitle(element),
    )
}

private fun recognizeVideoIframe(element: Element, baseUrl: String): RecognizedVideoEmbed? {
    val title = extractCleanVideoEmbedTitle(element)
    return IFRAME_SRC_ATTRS.firstNotNullOfOrNull { attr ->
        val rawSrc =
            element.attr(attr).trim().takeIf {
                it.isNotEmpty() && !it.equals(ABOUT_BLANK, ignoreCase = true)
            }
        val uri = rawSrc?.let { parseEmbedIframeUri(it, baseUrl) }
        val host = uri?.host?.trimEnd('.')?.lowercase(Locale.US)
        val segments = uri?.rawPath.orEmpty().split('/').filter { it.isNotEmpty() }
        when {
            host in YOUTUBE_EMBED_HOSTS -> recognizeYoutubeIframeSegments(segments, title)
            host == VIMEO_PLAYER_HOST -> recognizeVimeoIframeSegments(segments, title)
            else -> null
        }
    }
}

private fun recognizeYoutubeIframeSegments(
    segments: List<String>,
    title: String?,
): RecognizedVideoEmbed? {
    val prefix = segments.getOrNull(0)?.lowercase(Locale.US)
    val candidate = segments.getOrNull(1)
    val valid =
        prefix in YOUTUBE_EMBED_PATH_PREFIXES &&
            candidate != null &&
            isValidYoutubeVideoId(candidate) &&
            !candidate.equals(YOUTUBE_PLAYLIST_SENTINEL, ignoreCase = true)
    return if (valid) {
        RecognizedVideoEmbed(
            watchUrl = "https://www.youtube.com/watch?v=$candidate",
            posterUrl = "https://i.ytimg.com/vi/$candidate/hqdefault.jpg",
            providerLabel = PROVIDER_YOUTUBE,
            title = title,
        )
    } else {
        null
    }
}

private fun recognizeVimeoIframeSegments(
    segments: List<String>,
    title: String?,
): RecognizedVideoEmbed? {
    val prefix = segments.getOrNull(0)?.lowercase(Locale.US)
    val candidate = segments.getOrNull(1)
    val valid = prefix == "video" && candidate != null && VIMEO_ID_REGEX.matches(candidate)
    return if (valid) {
        RecognizedVideoEmbed(
            watchUrl = "https://vimeo.com/$candidate",
            posterUrl = null,
            providerLabel = PROVIDER_VIMEO,
            title = title,
        )
    } else {
        null
    }
}

private fun parseEmbedIframeUri(rawSrc: String, baseUrl: String): URI? {
    val candidate = if (rawSrc.startsWith("//")) "https:$rawSrc" else rawSrc
    val parsed = runCatching { resolveEmbedUri(candidate, baseUrl) }.getOrNull() ?: return null
    val scheme = parsed.scheme?.lowercase(Locale.US)
    return parsed.takeIf { scheme == "http" || scheme == "https" }
}

private fun resolveEmbedUri(candidate: String, baseUrl: String): URI? {
    val direct = URI(candidate)
    return when {
        direct.isAbsolute -> direct
        baseUrl.isNotBlank() -> URI(baseUrl.trim()).resolve(direct)
        else -> null
    }
}

private fun resolveSafePosterUrl(rawPoster: String, baseUrl: String): String? {
    val trimmed = rawPoster.trim()
    if (trimmed.isEmpty()) return null
    val resolved =
        resolveArticleImageUrl(trimmed, baseUrl.takeIf { it.isNotBlank() }) ?: return null
    return resolved.takeIf(::isSyncablePublicUrl)
}

private fun extractCleanVideoEmbedTitle(element: Element): String? =
    VIDEO_TITLE_ATTRS.firstNotNullOfOrNull { attr ->
        val collapsed =
            element
                .attr(attr)
                .trim()
                .split(VIDEO_WHITESPACE_REGEX)
                .filter { it.isNotEmpty() }
                .joinToString(" ")
        val lower = collapsed.lowercase(Locale.US)
        collapsed
            .takeIf { it.isNotEmpty() && lower !in GENERIC_VIDEO_TITLES }
            ?.take(MAX_VIDEO_TITLE_LEN)
    }

private fun buildVideoEmbedFigure(embed: RecognizedVideoEmbed): Element {
    val defaultAction = "Watch on ${embed.providerLabel}"
    val captionText = if (embed.title != null) "${embed.title} · $defaultAction" else defaultAction
    val altText = embed.title ?: defaultAction

    val figure = Element("figure").addClass(VIDEO_EMBED_FIGURE_CLASS)
    if (embed.posterUrl != null) {
        val link = Element("a").attr("href", embed.watchUrl)
        val img = Element("img").attr("src", embed.posterUrl).attr("alt", altText)
        link.appendChild(img)
        figure.appendChild(link)
    }
    val figcaption = Element("figcaption")
    val captionLink = Element("a").attr("href", embed.watchUrl).text(captionText)
    figcaption.appendChild(captionLink)
    figure.appendChild(figcaption)
    return figure
}

private const val TAG_IFRAME = "iframe"
private const val TAG_LITE_YOUTUBE = "lite-youtube"
private const val TAG_LITE_VIMEO = "lite-vimeo"
private const val VIDEO_EMBED_SOURCE_SELECTOR = "$TAG_LITE_YOUTUBE, $TAG_LITE_VIMEO, $TAG_IFRAME"
private const val ATTR_VIDEOID = "videoid"
private const val ATTR_POSTER = "poster"
private const val ABOUT_BLANK = "about:blank"
private const val PROVIDER_YOUTUBE = "YouTube"
private const val PROVIDER_VIMEO = "Vimeo"
private const val VIMEO_PLAYER_HOST = "player.vimeo.com"
private const val YOUTUBE_PLAYLIST_SENTINEL = "videoseries"
private const val MAX_VIDEO_TITLE_LEN = 160

private val IFRAME_SRC_ATTRS = listOf("src", "data-src", "data-lazy-src")
private val VIDEO_TITLE_ATTRS = listOf("title", "playlabel", "data-title")
private val YOUTUBE_EMBED_PATH_PREFIXES = setOf("embed", "v", "shorts")
private val YOUTUBE_EMBED_HOSTS =
    setOf(
        "youtube.com",
        "www.youtube.com",
        "m.youtube.com",
        "youtube-nocookie.com",
        "www.youtube-nocookie.com",
    )
private val GENERIC_VIDEO_TITLES =
    setOf(
        "play",
        "play video",
        "video",
        "video player",
        "embedded video",
        "youtube video player",
        "vimeo video player",
    )
private val VIMEO_ID_REGEX = Regex("""^\d{1,16}$""")
private val VIDEO_WHITESPACE_REGEX = Regex("""\s+""")
