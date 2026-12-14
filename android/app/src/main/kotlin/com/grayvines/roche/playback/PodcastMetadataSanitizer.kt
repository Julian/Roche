package com.grayvines.roche.playback

import com.grayvines.roche.core.parseMetadataJsonObject
import kotlinx.serialization.json.JsonObject
import uniffi.roche_core_ffi.podcastBackfillMetadataJson
import uniffi.roche_core_ffi.podcastMergeMetadataJson
import uniffi.roche_core_ffi.podcastSanitizeMetadataJson

/**
 * Validates and re-normalizes podcast-related keys in a synced `entries.metadata` [JsonObject]:
 * strips private/loopback/non-HTTP(S) URLs, normalizes structured `chapters`, sanitizes MIME types,
 * and enforces non-negative integer counts, while preserving all unrelated metadata keys.
 */
internal fun sanitizePodcastMetadataObject(raw: JsonObject?): JsonObject? {
    if (raw == null) return null
    val sanitizedJson = podcastSanitizeMetadataJson(raw.toString()) ?: return null
    return parseMetadataJsonObject(sanitizedJson)
}

internal fun sanitizePodcastMetadataJson(rawJson: String?): String? =
    rawJson?.takeIf { it.isNotBlank() }?.let(::podcastSanitizeMetadataJson)

/**
 * Merges podcast-specific metadata fields into `entries.metadataJson` (overwriting present patch
 * keys) while preserving all unrelated keys (such as `discussions` and `edited_hlc`).
 */
internal fun mergePodcastMetadataJson(
    existingJson: String?,
    patch: PodcastEpisodeMetadataPatch,
): String = podcastMergeMetadataJson(existingJson = existingJson, patch = patch.toFfiPatch())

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
    return podcastBackfillMetadataJson(
        existingJson = fallback,
        patch = patch.toFfiPatch(),
        replaceVideoUrl = replaceVideoUrl,
    ) ?: fallback
}
