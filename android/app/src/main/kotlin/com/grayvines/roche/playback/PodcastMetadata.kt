package com.grayvines.roche.playback

import com.grayvines.roche.core.coreJson
import com.grayvines.roche.core.parseMetadataJsonObject
import com.grayvines.roche.core.sanitizePublicHttpUrl
import kotlin.math.roundToLong
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

internal const val PODCAST_META_KEY_CHAPTERS = "chapters"
internal const val PODCAST_META_KEY_CHAPTER_URL = "podcastindex_chapter_url"
internal const val PODCAST_META_KEY_TRANSCRIPT_URL = "podcastindex_transcript_url"
internal const val PODCAST_META_KEY_TRANSCRIPT_TYPE = "podcastindex_transcript_type"
internal const val PODCAST_META_KEY_PLAYED_DURATION_MS = "played_duration_ms"
internal const val PODCAST_META_KEY_ENCLOSURE_MIME_TYPE = "enclosure_mime_type"
internal const val PODCAST_META_KEY_ENCLOSURE_FILE_SIZE = "enclosure_file_size"
internal const val PODCAST_META_KEY_VIDEO_URL = "video_url"

internal const val MAX_CHAPTER_START_SECS = 31_536_000.0
internal const val MAX_CHAPTER_START_SECS_LONG = 31_536_000L
internal const val MAX_CHAPTER_START_MS = 31_536_000_000L
internal const val MAX_CHAPTER_COUNT = 500
internal const val MAX_CHAPTER_TITLE_CHARS = 512
internal const val MAX_MIME_TYPE_CHARS = 128

private const val CHAPTER_FIELD_TITLE = "title"
private const val CHAPTER_FIELD_START_MS = "start_ms"
private const val CHAPTER_FIELD_LINK = "link"
private const val CHAPTER_FIELD_IMAGE_URL = "image_url"

private const val JSON_CHAPTER_START_TIME = "startTime"
private const val JSON_CHAPTER_URL = "url"
private const val JSON_CHAPTER_IMG = "img"
private const val JSON_CHAPTER_TOC = "toc"

private const val MILLIS_PER_SECOND = 1_000L
private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3_600L
private const val MAX_MINUTE_OR_SECOND = 59L
private const val MAX_NPT_HOURS = MAX_CHAPTER_START_SECS_LONG / SECONDS_PER_HOUR
private const val MAX_NPT_MINUTES = MAX_CHAPTER_START_SECS_LONG / SECONDS_PER_MINUTE
private const val MILLIS_DIGITS = 3
private const val TWO_TIME_PARTS = 2
private const val THREE_TIME_PARTS = 3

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

internal fun sanitizeMimeType(raw: String?): String? =
    raw?.trim()
        ?.takeIf { it.isNotEmpty() && it.none(Char::isISOControl) }
        ?.take(MAX_MIME_TYPE_CHARS)

/**
 * Parses a Podlove Simple Chapters Normal Play Time (NPT) timestamp (`HH:MM:SS.mmm`, `MM:SS.mmm`,
 * `SS.mmm`, or integer variants) into milliseconds with overflow protection and a 1-year cap.
 */
internal fun parsePodloveTimestampMs(raw: String): Long? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val dotIdx = trimmed.indexOf('.')
    val mainPart = if (dotIdx >= 0) trimmed.substring(0, dotIdx) else trimmed
    val fracMs =
        if (dotIdx >= 0) {
            parseFractionalMillis(trimmed.substring(dotIdx + 1)) ?: return null
        } else {
            0L
        }
    val totalSecs = parseNptClockSeconds(mainPart) ?: return null
    val totalMs = totalSecs * MILLIS_PER_SECOND + fracMs
    return totalMs.takeIf { it in 0L..MAX_CHAPTER_START_MS }
}

private fun parseFractionalMillis(rawFrac: String): Long? {
    if (rawFrac.isEmpty() || !rawFrac.all { it in '0'..'9' }) return null
    val padded = rawFrac.take(MILLIS_DIGITS).padEnd(MILLIS_DIGITS, '0')
    return padded.toLongOrNull()
}

private fun parseNptClockSeconds(mainPart: String): Long? {
    val parts = mainPart.split(':')
    if (parts.any { it.isEmpty() || !it.all { ch -> ch in '0'..'9' } }) return null
    val totalSecs =
        when (parts.size) {
            1 -> parts[0].toLongOrNull()?.takeIf { it in 0L..MAX_CHAPTER_START_SECS_LONG }
            TWO_TIME_PARTS -> parseTwoPartNptSeconds(parts)
            THREE_TIME_PARTS -> parseThreePartNptSeconds(parts)
            else -> null
        }
    return totalSecs?.takeIf { it in 0L..MAX_CHAPTER_START_SECS_LONG }
}

private fun parseTwoPartNptSeconds(parts: List<String>): Long? {
    val mins = parts[0].toLongOrNull()?.takeIf { it in 0L..MAX_NPT_MINUTES }
    val secs = parts[1].toLongOrNull()?.takeIf { it in 0L..MAX_MINUTE_OR_SECOND }
    return if (mins != null && secs != null) mins * SECONDS_PER_MINUTE + secs else null
}

private fun parseThreePartNptSeconds(parts: List<String>): Long? {
    val hrs = parts[0].toLongOrNull()?.takeIf { it in 0L..MAX_NPT_HOURS }
    val mins = parts[1].toLongOrNull()?.takeIf { it in 0L..MAX_MINUTE_OR_SECOND }
    val secs = parts[2].toLongOrNull()?.takeIf { it in 0L..MAX_MINUTE_OR_SECOND }
    return if (hrs != null && mins != null && secs != null) {
        hrs * SECONDS_PER_HOUR + mins * SECONDS_PER_MINUTE + secs
    } else {
        null
    }
}

/**
 * Normalizes a list of chapters to match cross-stack bounds: trims & caps titles to 512 chars,
 * clamps to `0..31_536_000_000 ms`, validates `link`/`imageUrl` against [sanitizePublicHttpUrl],
 * sorts by `startMs`, deduplicates by `startMs`, and caps at 500 entries.
 */
internal fun normalizePodcastChapters(chapters: List<PodcastChapter>): List<PodcastChapter> =
    chapters
        .mapNotNull { ch ->
            val cleanTitle = ch.title.trim().take(MAX_CHAPTER_TITLE_CHARS)
            if (cleanTitle.isEmpty() || ch.startMs !in 0L..MAX_CHAPTER_START_MS) {
                null
            } else {
                ch.copy(
                    title = cleanTitle,
                    link = ch.link?.let(::sanitizePublicHttpUrl),
                    imageUrl = ch.imageUrl?.let(::sanitizePublicHttpUrl),
                )
            }
        }
        .sortedBy { it.startMs }
        .distinctBy { it.startMs }
        .take(MAX_CHAPTER_COUNT)
        .mapIndexed { idx, ch -> ch.copy(index = idx + 1) }

internal fun encodeChaptersJsonArray(chapters: List<PodcastChapter>): JsonArray =
    JsonArray(
        chapters.map { ch ->
            buildJsonObject {
                put(CHAPTER_FIELD_TITLE, JsonPrimitive(ch.title))
                put(CHAPTER_FIELD_START_MS, JsonPrimitive(ch.startMs))
                ch.link?.let { put(CHAPTER_FIELD_LINK, JsonPrimitive(it)) }
                ch.imageUrl?.let { put(CHAPTER_FIELD_IMAGE_URL, JsonPrimitive(it)) }
            }
        }
    )

/**
 * Parses Podcasting 2.0 JSON Chapters (`application/json+chapters`), validating `url` and `img`
 * against [sanitizePublicHttpUrl] (`isSyncablePublicUrl`).
 */
internal fun parsePodcastJsonChapters(rawJson: String): List<PodcastChapter> {
    val root =
        runCatching { coreJson.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
            ?: return emptyList()
    val rawArray = root[PODCAST_META_KEY_CHAPTERS] as? JsonArray ?: return emptyList()
    return normalizePodcastChapters(rawArray.mapNotNull(::parseSinglePodcastJsonChapter))
}

private fun parseSinglePodcastJsonChapter(element: JsonElement): PodcastChapter? {
    val obj = element as? JsonObject ?: return null
    if ((obj[JSON_CHAPTER_TOC] as? JsonPrimitive)?.booleanOrNull == false) return null
    val title = obj.cleanStringField(CHAPTER_FIELD_TITLE) ?: return null
    val startSecs =
        (obj[JSON_CHAPTER_START_TIME] as? JsonPrimitive)?.doubleOrNull?.takeIf {
            it.isFinite() && it in 0.0..MAX_CHAPTER_START_SECS
        } ?: return null
    val startMs = (startSecs * MILLIS_PER_SECOND).roundToLong().coerceIn(0L, MAX_CHAPTER_START_MS)
    val link = obj.cleanStringField(JSON_CHAPTER_URL)?.let(::sanitizePublicHttpUrl)
    val imageUrl = obj.cleanStringField(JSON_CHAPTER_IMG)?.let(::sanitizePublicHttpUrl)
    return PodcastChapter(
        index = 0,
        title = title,
        startMs = startMs,
        link = link,
        imageUrl = imageUrl,
    )
}

/** Parses structured `chapters` persisted inside `entries.metadataJson`, sorted by `startMs`. */
internal fun parseMetadataJsonChapters(metadataJson: String?): List<PodcastChapter> {
    val root = parseMetadataJsonObject(metadataJson) ?: return emptyList()
    return parseChaptersFromJsonArray(root[PODCAST_META_KEY_CHAPTERS] as? JsonArray)
}

internal fun parseChaptersFromJsonArray(rawArray: JsonArray?): List<PodcastChapter> {
    if (rawArray == null) return emptyList()
    return normalizePodcastChapters(rawArray.mapNotNull(::parseStoredMetadataChapter))
}

private fun parseStoredMetadataChapter(element: JsonElement): PodcastChapter? {
    val obj = element as? JsonObject ?: return null
    val title = obj.cleanStringField(CHAPTER_FIELD_TITLE) ?: return null
    val startMs =
        (obj[CHAPTER_FIELD_START_MS] as? JsonPrimitive)?.longOrNull?.takeIf {
            it in 0L..MAX_CHAPTER_START_MS
        } ?: return null
    val link = obj.cleanStringField(CHAPTER_FIELD_LINK)?.let(::sanitizePublicHttpUrl)
    val imageUrl = obj.cleanStringField(CHAPTER_FIELD_IMAGE_URL)?.let(::sanitizePublicHttpUrl)
    return PodcastChapter(
        index = 0,
        title = title,
        startMs = startMs,
        link = link,
        imageUrl = imageUrl,
    )
}

private fun JsonObject.cleanStringField(field: String): String? =
    (this[field] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
