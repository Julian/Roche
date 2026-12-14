package com.grayvines.roche.playback

import uniffi.roche_core_ffi.FfiPodcastChapter
import uniffi.roche_core_ffi.FfiPodcastEpisodeMetaPatch
import uniffi.roche_core_ffi.podcastExtractMetadataChapters
import uniffi.roche_core_ffi.podcastNormalizeChapters
import uniffi.roche_core_ffi.podcastParseJsonChapters
import uniffi.roche_core_ffi.podcastParsePodloveTimestampMs
import uniffi.roche_core_ffi.podcastSanitizeMimeType

internal const val PODCAST_META_KEY_CHAPTERS = "chapters"
internal const val PODCAST_META_KEY_CHAPTER_URL = "podcastindex_chapter_url"
internal const val PODCAST_META_KEY_TRANSCRIPT_URL = "podcastindex_transcript_url"
internal const val PODCAST_META_KEY_TRANSCRIPT_TYPE = "podcastindex_transcript_type"
internal const val PODCAST_META_KEY_PLAYED_DURATION_MS = "played_duration_ms"
internal const val PODCAST_META_KEY_ENCLOSURE_MIME_TYPE = "enclosure_mime_type"
internal const val PODCAST_META_KEY_ENCLOSURE_FILE_SIZE = "enclosure_file_size"
internal const val PODCAST_META_KEY_VIDEO_URL = "video_url"

internal const val MAX_CHAPTER_START_MS = 31_536_000_000L
internal const val MAX_CHAPTER_COUNT = 500
internal const val MAX_CHAPTER_TITLE_CHARS = 512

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

internal fun PodcastChapter.toFfiChapter(): FfiPodcastChapter =
    FfiPodcastChapter(
        title = title,
        startMs = startMs,
        link = link,
        imageUrl = imageUrl,
    )

internal fun List<FfiPodcastChapter>.toDomainChapters(): List<PodcastChapter> =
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
        chapters = chapters.orEmpty().map(PodcastChapter::toFfiChapter),
        podcastindexChapterUrl = podcastIndexChapterUrl,
        podcastindexTranscriptUrl = podcastIndexTranscriptUrl,
        podcastindexTranscriptType = podcastIndexTranscriptType,
        playedDurationMs = playedDurationMs,
        enclosureMimeType = enclosureMimeType,
        enclosureFileSize = enclosureFileSize,
        videoUrl = videoUrl,
    )

internal fun sanitizeMimeType(raw: String?): String? = raw?.let(::podcastSanitizeMimeType)

/**
 * Parses a Podlove Simple Chapters Normal Play Time (NPT) timestamp (`HH:MM:SS.mmm`, `MM:SS.mmm`,
 * `SS.mmm`, or integer variants) into milliseconds with overflow protection and a 1-year cap.
 */
internal fun parsePodloveTimestampMs(raw: String): Long? = podcastParsePodloveTimestampMs(raw)

/**
 * Normalizes a list of chapters to match cross-stack bounds: trims & caps titles to 512 chars,
 * clamps to `0..31_536_000_000 ms`, validates `link`/`imageUrl`, sorts by `startMs`, deduplicates
 * by `startMs`, and caps at 500 entries.
 */
internal fun normalizePodcastChapters(chapters: List<PodcastChapter>): List<PodcastChapter> =
    podcastNormalizeChapters(chapters.map(PodcastChapter::toFfiChapter)).toDomainChapters()

/**
 * Parses Podcasting 2.0 JSON Chapters (`application/json+chapters`), validating `url` and `img`.
 */
internal fun parsePodcastJsonChapters(rawJson: String): List<PodcastChapter> =
    podcastParseJsonChapters(rawJson).toDomainChapters()

/** Parses structured `chapters` persisted inside `entries.metadataJson`, sorted by `startMs`. */
internal fun parseMetadataJsonChapters(metadataJson: String?): List<PodcastChapter> =
    metadataJson
        ?.takeIf { it.isNotBlank() }
        ?.let(::podcastExtractMetadataChapters)
        ?.toDomainChapters()
        .orEmpty()
