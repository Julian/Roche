@file:Suppress("MatchingDeclarationName")

package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.isDirectAudioUrl
import com.grayvines.roche.core.isDirectVideoUrl
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.playback.PodcastChapter
import com.grayvines.roche.playback.PodcastEpisodeMetadataPatch
import com.grayvines.roche.playback.backfillPodcastMetadataJson
import com.grayvines.roche.playback.normalizePodcastChapters
import com.grayvines.roche.playback.parsePodloveTimestampMs
import com.grayvines.roche.playback.sanitizeMimeType
import java.util.Locale
import org.jsoup.nodes.Element

internal data class ParsedMediaEnclosure(
    val url: String,
    val mimeType: String? = null,
    val fileSize: Long? = null,
)

internal data class ResolvedCandidateMedia(
    val audioUrl: String?,
    val videoUrl: String?,
    val contentType: String,
    val duration: String?,
    val podcastMetadata: PodcastEpisodeMetadataPatch?,
) {
    val hasMedia: Boolean
        get() = audioUrl != null || videoUrl != null
}

private const val TAG_ENCLOSURE = "enclosure"
private const val TAG_CONTENT = "content"
private const val TAG_LINK = "link"
private const val TAG_CHAPTERS = "chapters"
private const val TAG_CHAPTER = "chapter"
private const val TAG_TRANSCRIPT = "transcript"
private const val ATTR_ENCLOSURE_URL = "url"
private const val ATTR_ENCLOSURE_HREF = "href"
private const val ATTR_ENCLOSURE_TYPE = "type"
private const val ATTR_ENCLOSURE_LENGTH = "length"
private const val ATTR_MEDIA_FILE_SIZE = "fileSize"
private const val ATTR_MEDIA_MEDIUM = "medium"
private const val ATTR_LINK_REL = "rel"
private const val ATTR_CHAPTER_START = "start"
private const val ATTR_CHAPTER_TITLE = "title"
private const val ATTR_CHAPTER_IMAGE = "image"
private const val MIME_PREFIX_AUDIO = "audio/"
private const val MIME_PREFIX_VIDEO = "video/"
private const val MEDIUM_AUDIO = "audio"
private const val MEDIUM_VIDEO = "video"

private val TRANSCRIPT_MIME_PREFERENCE =
    listOf(
        "text/vtt",
        "application/x-subrip",
        "application/srt",
        "text/srt",
        "application/json",
        "text/plain",
        "text/html",
    )

@Suppress("LongParameterList")
internal fun resolveCandidateMedia(
    element: Element,
    mediaGroup: Element?,
    feedUrl: String,
    feedType: String,
    resolvedUrl: String,
    audioEnc: ParsedMediaEnclosure?,
    videoEnc: ParsedMediaEnclosure?,
): ResolvedCandidateMedia {
    val isPodcastFeed = feedType.equals(FEED_TYPE_PODCAST, ignoreCase = true)
    val effectiveAudioUrl = audioEnc?.url ?: resolvedUrl.takeIf(::isDirectAudioUrl)
    val effectiveVideoUrl =
        videoEnc?.url ?: if (isPodcastFeed) resolvedUrl.takeIf(::isDirectVideoUrl) else null
    val effectiveType =
        resolveCandidateMediaType(
            feedType = feedType,
            resolvedUrl = resolvedUrl,
            audioUrl = effectiveAudioUrl,
            videoUrl = effectiveVideoUrl,
        )
    val duration =
        (effectiveAudioUrl ?: effectiveVideoUrl)?.let {
            extractPodcastDurationLabel(element, mediaGroup)
        }
    val podcastMeta =
        extractPodcastXmlMetadataPatch(element, feedUrl, audioEnc ?: videoEnc, effectiveVideoUrl)
    return ResolvedCandidateMedia(
        audioUrl = effectiveAudioUrl,
        videoUrl = effectiveVideoUrl,
        contentType = effectiveType,
        duration = duration,
        podcastMetadata = podcastMeta,
    )
}

internal fun extractAudioEnclosure(
    item: Element,
    baseUrl: String,
    mediaGroup: Element? = item.firstDirectChildElement("group"),
): ParsedMediaEnclosure? =
    findEnclosureTagMedia(item, baseUrl, ::isAudioMedia)
        ?: findMediaContentElement(item, baseUrl, MEDIUM_AUDIO, ::isAudioMedia)
        ?: mediaGroup?.let { findMediaContentElement(it, baseUrl, MEDIUM_AUDIO, ::isAudioMedia) }
        ?: findAtomLinkEnclosureMedia(item, baseUrl, ::isAudioMedia)

internal fun extractVideoEnclosure(
    item: Element,
    baseUrl: String,
    mediaGroup: Element? = item.firstDirectChildElement("group"),
): ParsedMediaEnclosure? =
    findEnclosureTagMedia(item, baseUrl, ::isVideoMedia)
        ?: findMediaContentElement(item, baseUrl, MEDIUM_VIDEO, ::isVideoMedia)
        ?: mediaGroup?.let { findMediaContentElement(it, baseUrl, MEDIUM_VIDEO, ::isVideoMedia) }
        ?: findAtomLinkEnclosureMedia(item, baseUrl, ::isVideoMedia)

private fun isAudioMedia(mimeType: String, rawUrl: String): Boolean =
    mimeType.startsWith(MIME_PREFIX_AUDIO) || isDirectAudioUrl(rawUrl)

private fun isVideoMedia(mimeType: String, rawUrl: String): Boolean =
    mimeType.startsWith(MIME_PREFIX_VIDEO) || isDirectVideoUrl(rawUrl)

private fun findEnclosureTagMedia(
    item: Element,
    baseUrl: String,
    matches: (String, String) -> Boolean,
): ParsedMediaEnclosure? =
    item.directChildElements(TAG_ENCLOSURE).firstNotNullOfOrNull { enc ->
        val rawUrl = enc.attr(ATTR_ENCLOSURE_URL).ifBlank { enc.attr(ATTR_ENCLOSURE_HREF) }.trim()
        val mime = enc.attr(ATTR_ENCLOSURE_TYPE).trim().lowercase(Locale.ROOT)
        if (rawUrl.isNotBlank() && matches(mime, rawUrl)) {
            resolveRelativeUrl(baseUrl, rawUrl)?.let { resolved ->
                ParsedMediaEnclosure(
                    url = resolved,
                    mimeType = sanitizeMimeType(mime),
                    fileSize = parsePositiveLongAttr(enc, ATTR_ENCLOSURE_LENGTH),
                )
            }
        } else {
            null
        }
    }

private fun findMediaContentElement(
    parent: Element,
    baseUrl: String,
    targetMedium: String,
    matches: (String, String) -> Boolean,
): ParsedMediaEnclosure? =
    parent.directChildElements(TAG_CONTENT).firstNotNullOfOrNull { media ->
        val rawUrl = media.attr(ATTR_ENCLOSURE_URL).trim()
        val medium = media.attr(ATTR_MEDIA_MEDIUM).trim().lowercase(Locale.ROOT)
        val mime = media.attr(ATTR_ENCLOSURE_TYPE).trim().lowercase(Locale.ROOT)
        if (rawUrl.isNotBlank() && (medium == targetMedium || matches(mime, rawUrl))) {
            resolveRelativeUrl(baseUrl, rawUrl)?.let { resolved ->
                ParsedMediaEnclosure(
                    url = resolved,
                    mimeType = sanitizeMimeType(mime),
                    fileSize =
                        parsePositiveLongAttr(media, ATTR_MEDIA_FILE_SIZE)
                            ?: parsePositiveLongAttr(media, ATTR_ENCLOSURE_LENGTH),
                )
            }
        } else {
            null
        }
    }

private fun findAtomLinkEnclosureMedia(
    item: Element,
    baseUrl: String,
    matches: (String, String) -> Boolean,
): ParsedMediaEnclosure? =
    item.directChildElements(TAG_LINK).firstNotNullOfOrNull { link ->
        val rel = link.attr(ATTR_LINK_REL).trim().lowercase(Locale.ROOT)
        val rawHref = link.attr(ATTR_ENCLOSURE_HREF).trim()
        val mime = link.attr(ATTR_ENCLOSURE_TYPE).trim().lowercase(Locale.ROOT)
        if (rel == TAG_ENCLOSURE && rawHref.isNotBlank() && matches(mime, rawHref)) {
            resolveRelativeUrl(baseUrl, rawHref)?.let { resolved ->
                ParsedMediaEnclosure(
                    url = resolved,
                    mimeType = sanitizeMimeType(mime),
                    fileSize = parsePositiveLongAttr(link, ATTR_ENCLOSURE_LENGTH),
                )
            }
        } else {
            null
        }
    }

private fun parsePositiveLongAttr(element: Element, attrName: String): Long? =
    element.attr(attrName).trim().toLongOrNull()?.takeIf { it > 0L }

internal fun extractPodloveChapters(item: Element, baseUrl: String): List<PodcastChapter> {
    val container =
        item.directChildElements(TAG_CHAPTERS).firstOrNull { el ->
            el.directChildElements(TAG_CHAPTER).isNotEmpty()
        } ?: return emptyList()
    return normalizePodcastChapters(
        container.directChildElements(TAG_CHAPTER).mapNotNull { ch ->
            parsePodloveChapterElement(ch, baseUrl)
        }
    )
}

private fun parsePodloveChapterElement(ch: Element, baseUrl: String): PodcastChapter? {
    val startMs = parsePodloveTimestampMs(ch.attr(ATTR_CHAPTER_START)) ?: return null
    val title = decodeHtmlText(ch.attr(ATTR_CHAPTER_TITLE)).trim()
    if (title.isEmpty()) return null
    val link =
        ch.attr(ATTR_ENCLOSURE_HREF)
            .trim()
            .takeIf { it.isNotEmpty() }
            ?.let { resolveRelativeUrl(baseUrl, it) }
    val imageUrl =
        ch.attr(ATTR_CHAPTER_IMAGE)
            .trim()
            .takeIf { it.isNotEmpty() }
            ?.let { resolveRelativeUrl(baseUrl, it) }
    return PodcastChapter(
        index = 0,
        title = title,
        startMs = startMs,
        link = link,
        imageUrl = imageUrl,
    )
}

internal fun extractPodcastIndexChapterUrl(item: Element, baseUrl: String): String? {
    val candidates =
        item.directChildElements(TAG_CHAPTERS).mapNotNull { el ->
            val rawUrl = el.attr(ATTR_ENCLOSURE_URL).trim()
            val resolved = if (rawUrl.isNotEmpty()) resolveRelativeUrl(baseUrl, rawUrl) else null
            resolved?.let { it to el.attr(ATTR_ENCLOSURE_TYPE).trim().lowercase(Locale.ROOT) }
        }
    return candidates.firstOrNull { (_, type) -> "json" in type }?.first
        ?: candidates.firstOrNull()?.first
}

internal fun extractPodcastIndexTranscript(
    item: Element,
    baseUrl: String,
): Pair<String, String?>? {
    val candidates =
        item.directChildElements(TAG_TRANSCRIPT).mapNotNull { el ->
            val rawUrl = el.attr(ATTR_ENCLOSURE_URL).trim()
            val resolved = if (rawUrl.isNotEmpty()) resolveRelativeUrl(baseUrl, rawUrl) else null
            resolved?.let {
                it to sanitizeMimeType(el.attr(ATTR_ENCLOSURE_TYPE).lowercase(Locale.ROOT))
            }
        }
    if (candidates.isEmpty()) return null
    for (preferredMime in TRANSCRIPT_MIME_PREFERENCE) {
        val match = candidates.firstOrNull { (_, mime) -> mime == preferredMime }
        if (match != null) return match
    }
    return candidates.first()
}

internal fun extractPodcastXmlMetadataPatch(
    item: Element,
    baseUrl: String,
    primaryEnclosure: ParsedMediaEnclosure?,
    videoUrl: String?,
): PodcastEpisodeMetadataPatch? {
    val podloveChapters = extractPodloveChapters(item, baseUrl)
    val chapterUrl = extractPodcastIndexChapterUrl(item, baseUrl)
    val transcript = extractPodcastIndexTranscript(item, baseUrl)
    val patch =
        PodcastEpisodeMetadataPatch(
            chapters = podloveChapters.takeIf { it.isNotEmpty() },
            podcastIndexChapterUrl = chapterUrl,
            podcastIndexTranscriptUrl = transcript?.first,
            podcastIndexTranscriptType = transcript?.second,
            enclosureMimeType = primaryEnclosure?.mimeType,
            enclosureFileSize = primaryEnclosure?.fileSize,
            videoUrl = videoUrl,
        )
    return patch.takeUnless { it.isEmpty }
}

internal fun mergePolledMetadataJson(
    existingJson: String,
    candidate: ParsedFeedCandidateItem,
    resolvedVideoUrl: String?,
    replaceVideoUrl: Boolean = false,
): String {
    val base = candidate.podcastMetadata
    val patch =
        when {
            base != null && resolvedVideoUrl != null && base.videoUrl != resolvedVideoUrl ->
                base.copy(videoUrl = resolvedVideoUrl)
            base != null -> base
            resolvedVideoUrl != null -> PodcastEpisodeMetadataPatch(videoUrl = resolvedVideoUrl)
            else -> null
        }
    return patch
        ?.takeUnless { it.isEmpty }
        ?.let { backfillPodcastMetadataJson(existingJson, it, replaceVideoUrl = replaceVideoUrl) }
        ?: existingJson
}

internal fun resolveMergedPolledUrl(
    existing: InboxItemRow,
    mergedAudioUrl: String?,
    mergedVideoUrl: String?,
    isUserEdited: Boolean,
): String {
    if (isUserEdited) return existing.url
    val existingUrlCanon = canonicalizeSyncUrl(existing.url)
    val audioRotated = isRotatedEnclosureUrl(existingUrlCanon, existing.audioUrl, mergedAudioUrl)
    val videoRotated = isRotatedEnclosureUrl(existingUrlCanon, existing.videoUrl, mergedVideoUrl)
    return when {
        audioRotated && mergedAudioUrl != null -> mergedAudioUrl
        videoRotated && mergedVideoUrl != null -> mergedVideoUrl
        else -> existing.url
    }
}

private fun isRotatedEnclosureUrl(
    existingUrlCanon: String,
    oldEnclosure: String?,
    newEnclosure: String?,
): Boolean {
    val oldClean = oldEnclosure?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    val newClean = newEnclosure?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    val oldCanon = canonicalizeSyncUrl(oldClean)
    return oldCanon != canonicalizeSyncUrl(newClean) && existingUrlCanon == oldCanon
}
