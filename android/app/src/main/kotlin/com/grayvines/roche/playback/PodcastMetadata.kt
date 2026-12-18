package com.grayvines.roche.playback

import uniffi.roche_core.PodcastChapter as CorePodcastChapter
import uniffi.roche_core_ffi.FfiPodcastEpisodeMetaPatch
import uniffi.roche_core_ffi.podcastExtractMetadataChapters

internal const val PODCAST_META_KEY_CHAPTERS = "chapters"
internal const val PODCAST_META_KEY_CHAPTER_URL = "podcastindex_chapter_url"
internal const val PODCAST_META_KEY_TRANSCRIPT_URL = "podcastindex_transcript_url"
internal const val PODCAST_META_KEY_TRANSCRIPT_TYPE = "podcastindex_transcript_type"
internal const val PODCAST_META_KEY_PLAYED_DURATION_MS = "played_duration_ms"
internal const val PODCAST_META_KEY_ENCLOSURE_MIME_TYPE = "enclosure_mime_type"
internal const val PODCAST_META_KEY_ENCLOSURE_FILE_SIZE = "enclosure_file_size"
internal const val PODCAST_META_KEY_VIDEO_URL = "video_url"

internal data class PodcastEpisodeMetadataPatch(
    val chapters: List<PodcastChapter>? = null,
    val podcastIndexChapterUrl: String? = null,
    val podcastIndexTranscriptUrl: String? = null,
    val podcastIndexTranscriptType: String? = null,
    val playedDurationMs: Long? = null,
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
                playedDurationMs == null &&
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

internal fun PodcastEpisodeMetadataPatch.toFfiPatch(): FfiPodcastEpisodeMetaPatch =
    FfiPodcastEpisodeMetaPatch(
        chapters = chapters.orEmpty().map(PodcastChapter::toCoreChapter),
        podcastindexChapterUrl = podcastIndexChapterUrl,
        podcastindexTranscriptUrl = podcastIndexTranscriptUrl,
        podcastindexTranscriptType = podcastIndexTranscriptType,
        playedDurationMs = playedDurationMs,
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
