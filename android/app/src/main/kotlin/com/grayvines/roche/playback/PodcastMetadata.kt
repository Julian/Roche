package com.grayvines.roche.playback

import com.grayvines.roche.core.SYNC_MAX_URL_LEN
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.parseMetadataJsonObject
import kotlinx.serialization.json.JsonPrimitive
import uniffi.roche_core.PodcastChapter as CorePodcastChapter
import uniffi.roche_core.PodcastEpisodeMeta
import uniffi.roche_core_ffi.podcastExtractMetadataChapters

private const val METADATA_KEY_PODCASTINDEX_CHAPTER_URL = "podcastindex_chapter_url"
private const val METADATA_KEY_PODCASTINDEX_TRANSCRIPT_URL = "podcastindex_transcript_url"

internal data class PodcastEpisodeMetadataPatch(
    val chapters: List<PodcastChapter>? = null,
    val podcastIndexChapterUrl: String? = null,
    val podcastIndexTranscriptUrl: String? = null,
    val podcastIndexTranscriptType: String? = null,
    val enclosureMimeType: String? = null,
    val enclosureFileSize: Long? = null,
    val videoUrl: String? = null,
) {
    val isEmpty: Boolean
        get() =
            chapters.isNullOrEmpty() &&
                podcastIndexChapterUrl.isNullOrBlank() &&
                podcastIndexTranscriptUrl.isNullOrBlank() &&
                podcastIndexTranscriptType.isNullOrBlank() &&
                enclosureMimeType.isNullOrBlank() &&
                enclosureFileSize == null &&
                videoUrl.isNullOrBlank()
}

internal fun PodcastChapter.toCoreChapter(): CorePodcastChapter =
    CorePodcastChapter(
        title = title,
        startMs = startMs,
        link = link,
        imageUrl = imageUrl,
    )

internal fun List<CorePodcastChapter>.toDomainChapters(): List<PodcastChapter> =
    mapIndexed { idx, ch ->
        PodcastChapter(
            index = idx + 1,
            title = ch.title,
            startMs = ch.startMs,
            link = ch.link,
            imageUrl = ch.imageUrl,
        )
    }

internal fun PodcastEpisodeMetadataPatch.toCoreMeta(): PodcastEpisodeMeta =
    PodcastEpisodeMeta(
        chapters = chapters.orEmpty().map(PodcastChapter::toCoreChapter),
        podcastindexChapterUrl = podcastIndexChapterUrl,
        podcastindexTranscriptUrl = podcastIndexTranscriptUrl,
        podcastindexTranscriptType = podcastIndexTranscriptType,
        enclosureMimeType = enclosureMimeType,
        enclosureFileSize = enclosureFileSize,
        videoUrl = videoUrl,
    )

/** Parses structured `chapters` persisted inside `entries.metadataJson`, sorted by `startMs`. */
internal fun parseMetadataJsonChapters(metadataJson: String?): List<PodcastChapter> =
    metadataJson
        ?.takeIf { it.isNotBlank() }
        ?.let(::podcastExtractMetadataChapters)
        ?.toDomainChapters()
        .orEmpty()

internal fun extractPodcastChapterUrl(metadataJson: String?): String? =
    extractMetadataUrlString(metadataJson, METADATA_KEY_PODCASTINDEX_CHAPTER_URL)?.takeIf {
        it.length <= SYNC_MAX_URL_LEN && it.none(Char::isWhitespace) && isSyncablePublicUrl(it)
    }

internal fun extractPodcastTranscriptUrl(metadataJson: String?): String? =
    extractMetadataUrlString(metadataJson, METADATA_KEY_PODCASTINDEX_TRANSCRIPT_URL)?.takeIf {
        it.length <= SYNC_MAX_URL_LEN &&
            it.none { ch -> ch.isWhitespace() || ch.isISOControl() } &&
            isSyncableItemUrl(it)
    }

private fun extractMetadataUrlString(metadataJson: String?, key: String): String? {
    val obj = parseMetadataJsonObject(metadataJson) ?: return null
    val prim = obj[key] as? JsonPrimitive ?: return null
    if (!prim.isString) return null
    return prim.content.trim().takeIf { it.isNotEmpty() }
}
