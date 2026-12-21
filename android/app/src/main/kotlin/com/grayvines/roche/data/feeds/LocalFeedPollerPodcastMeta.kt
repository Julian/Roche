package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.clearEntryFetchError
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.playback.PodcastEpisodeMetadataPatch
import com.grayvines.roche.playback.backfillPodcastMetadataJson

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
    val updated =
        patch
            ?.takeUnless { it.isEmpty }
            ?.let {
                backfillPodcastMetadataJson(existingJson, it, replaceVideoUrl = replaceVideoUrl)
            }
    val merged = updated ?: existingJson
    return if (!candidate.contentHtml.isNullOrBlank()) clearEntryFetchError(merged) else merged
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
