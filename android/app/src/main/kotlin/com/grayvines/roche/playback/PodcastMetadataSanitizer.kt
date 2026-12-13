package com.grayvines.roche.playback

import com.grayvines.roche.core.parseMetadataJsonObject
import com.grayvines.roche.core.sanitizePublicHttpUrl
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Validates and re-normalizes podcast-related keys in a synced `entries.metadata` [JsonObject]:
 * strips private/loopback/non-HTTP(S) URLs, normalizes structured `chapters`, sanitizes MIME types,
 * and enforces non-negative integer counts, while preserving all unrelated metadata keys.
 */
internal fun sanitizePodcastMetadataObject(raw: JsonObject?): JsonObject? {
    if (raw == null) return null
    val cleaned = LinkedHashMap<String, JsonElement>(raw.size)
    for ((key, value) in raw) {
        sanitizePodcastMetadataEntry(key, value)?.let { cleaned[key] = it }
    }
    if (PODCAST_META_KEY_TRANSCRIPT_URL in raw && PODCAST_META_KEY_TRANSCRIPT_URL !in cleaned) {
        cleaned.remove(PODCAST_META_KEY_TRANSCRIPT_TYPE)
    }
    return JsonObject(cleaned)
}

internal fun sanitizePodcastMetadataJson(rawJson: String?): String? {
    val parsed = parseMetadataJsonObject(rawJson) ?: return null
    return sanitizePodcastMetadataObject(parsed)?.toString()
}

private fun sanitizePodcastMetadataEntry(key: String, value: JsonElement): JsonElement? =
    when (key) {
        PODCAST_META_KEY_VIDEO_URL,
        PODCAST_META_KEY_CHAPTER_URL,
        PODCAST_META_KEY_TRANSCRIPT_URL -> {
            (value as? JsonPrimitive)
                ?.contentOrNull
                ?.let(::sanitizePublicHttpUrl)
                ?.let(::JsonPrimitive)
        }
        PODCAST_META_KEY_CHAPTERS -> {
            val chapters = parseChaptersFromJsonArray(value as? JsonArray)
            if (chapters.isNotEmpty()) encodeChaptersJsonArray(chapters) else null
        }
        PODCAST_META_KEY_TRANSCRIPT_TYPE,
        PODCAST_META_KEY_ENCLOSURE_MIME_TYPE -> {
            (value as? JsonPrimitive)?.contentOrNull?.let(::sanitizeMimeType)?.let(::JsonPrimitive)
        }
        PODCAST_META_KEY_ENCLOSURE_FILE_SIZE,
        PODCAST_META_KEY_PLAYED_DURATION_MS -> {
            (value as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0L }?.let(::JsonPrimitive)
        }
        else -> {
            value
        }
    }

/**
 * Merges podcast-specific metadata fields into `entries.metadataJson` (overwriting present patch
 * keys) while preserving all unrelated keys (such as `discussions` and `edited_hlc`).
 */
internal fun mergePodcastMetadataJson(
    existingJson: String?,
    patch: PodcastEpisodeMetadataPatch,
): String {
    val existingObj = parseMetadataJsonObject(existingJson) ?: JsonObject(emptyMap())
    if (patch.isEmpty) {
        return if (existingObj.isEmpty()) "{}" else existingObj.toString()
    }
    val updated = LinkedHashMap<String, JsonElement>(existingObj)
    applyPodcastPatch(updated, patch, overwriteExisting = true, replaceVideoUrl = true)
    return JsonObject(updated).toString()
}

/**
 * Fill-if-missing podcast metadata merge matching Rust `core/src/feeds/podcast.rs`: only populates
 * absent metadata keys (except `video_url` when [replaceVideoUrl] is true on DAI rotation), and
 * returns [existingJson] verbatim when nothing changed to avoid spurious dirty churn on re-poll.
 */
internal fun backfillPodcastMetadataJson(
    existingJson: String?,
    patch: PodcastEpisodeMetadataPatch,
    replaceVideoUrl: Boolean = false,
): String {
    val fallback = existingJson?.takeIf { it.isNotBlank() } ?: "{}"
    if (patch.isEmpty) return fallback
    val existingObj = parseMetadataJsonObject(fallback) ?: JsonObject(emptyMap())
    val updated = LinkedHashMap<String, JsonElement>(existingObj)
    val changed =
        applyPodcastPatch(
            target = updated,
            patch = patch,
            overwriteExisting = false,
            replaceVideoUrl = replaceVideoUrl,
        )
    return if (changed) JsonObject(updated).toString() else fallback
}

private fun applyPodcastPatch(
    target: MutableMap<String, JsonElement>,
    patch: PodcastEpisodeMetadataPatch,
    overwriteExisting: Boolean,
    replaceVideoUrl: Boolean,
): Boolean {
    var changed = applyChaptersPatch(target, patch.chapters, overwriteExisting)
    changed =
        applyUrlField(
            target = target,
            key = PODCAST_META_KEY_CHAPTER_URL,
            rawUrl = patch.podcastIndexChapterUrl,
            overwrite = overwriteExisting,
        ) || changed
    changed = applyTranscriptPatch(target, patch, overwriteExisting) || changed
    changed =
        applyLongField(
            target = target,
            key = PODCAST_META_KEY_PLAYED_DURATION_MS,
            value = patch.playedDurationMs?.takeIf { it >= 0L },
            overwrite = overwriteExisting,
        ) || changed
    changed =
        applyMimeField(
            target = target,
            key = PODCAST_META_KEY_ENCLOSURE_MIME_TYPE,
            rawMime = patch.enclosureMimeType,
            overwrite = overwriteExisting,
        ) || changed
    changed =
        applyLongField(
            target = target,
            key = PODCAST_META_KEY_ENCLOSURE_FILE_SIZE,
            value = patch.enclosureFileSize?.takeIf { it > 0L },
            overwrite = overwriteExisting,
        ) || changed
    changed =
        applyUrlField(
            target = target,
            key = PODCAST_META_KEY_VIDEO_URL,
            rawUrl = patch.videoUrl,
            overwrite = overwriteExisting || replaceVideoUrl,
        ) || changed
    return changed
}

private fun applyChaptersPatch(
    target: MutableMap<String, JsonElement>,
    chapters: List<PodcastChapter>?,
    overwrite: Boolean,
): Boolean {
    val cleanChapters =
        if (!overwrite && PODCAST_META_KEY_CHAPTERS in target) {
            emptyList()
        } else {
            normalizePodcastChapters(chapters.orEmpty())
        }
    val encoded = if (cleanChapters.isEmpty()) null else encodeChaptersJsonArray(cleanChapters)
    return putIfChanged(target, PODCAST_META_KEY_CHAPTERS, encoded)
}

private fun applyTranscriptPatch(
    target: MutableMap<String, JsonElement>,
    patch: PodcastEpisodeMetadataPatch,
    overwrite: Boolean,
): Boolean {
    val urlChanged =
        applyUrlField(
            target = target,
            key = PODCAST_META_KEY_TRANSCRIPT_URL,
            rawUrl = patch.podcastIndexTranscriptUrl,
            overwrite = overwrite,
        )
    val hasUrl = PODCAST_META_KEY_TRANSCRIPT_URL in target
    val typeChanged =
        hasUrl &&
            applyMimeField(
                target = target,
                key = PODCAST_META_KEY_TRANSCRIPT_TYPE,
                rawMime = patch.podcastIndexTranscriptType,
                overwrite = overwrite,
            )
    return urlChanged || typeChanged
}

private fun applyUrlField(
    target: MutableMap<String, JsonElement>,
    key: String,
    rawUrl: String?,
    overwrite: Boolean,
): Boolean {
    val next =
        if (!overwrite && key in target) {
            null
        } else {
            rawUrl?.let(::sanitizePublicHttpUrl)?.let(::JsonPrimitive)
        }
    return putIfChanged(target, key, next)
}

private fun applyMimeField(
    target: MutableMap<String, JsonElement>,
    key: String,
    rawMime: String?,
    overwrite: Boolean,
): Boolean {
    val next =
        if (!overwrite && key in target) {
            null
        } else {
            sanitizeMimeType(rawMime)?.let(::JsonPrimitive)
        }
    return putIfChanged(target, key, next)
}

private fun applyLongField(
    target: MutableMap<String, JsonElement>,
    key: String,
    value: Long?,
    overwrite: Boolean,
): Boolean {
    val blocked = !overwrite && key in target
    val next = if (value == null || blocked) null else JsonPrimitive(value)
    return putIfChanged(target, key, next)
}

private fun putIfChanged(
    target: MutableMap<String, JsonElement>,
    key: String,
    next: JsonElement?,
): Boolean {
    if (next == null || target[key] == next) return false
    target[key] = next
    return true
}
