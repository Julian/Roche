package com.grayvines.roche.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import uniffi.roche_core.DiscussionLink as CoreDiscussionLink
import uniffi.roche_core_ffi.discussionsExtractForEntry
import uniffi.roche_core_ffi.discussionsMergeIntoMetadata
import uniffi.roche_core_ffi.discussionsMergeLists
import uniffi.roche_core_ffi.metadataExtractEditedHlc
import uniffi.roche_core_ffi.metadataExtractUserEditedFeedSettings
import uniffi.roche_core_ffi.metadataIsUserEdited
import uniffi.roche_core_ffi.metadataMergeEntryJson
import uniffi.roche_core_ffi.metadataStampEditedHlc
import uniffi.roche_core_ffi.metadataStampUserEditedFeedSettings

internal const val METADATA_KEY_DISCUSSIONS = "discussions"
internal const val METADATA_KEY_EDITED_HLC = "edited_hlc"
internal const val METADATA_KEY_USER_EDITED_FEED_SETTINGS = "user_edited_feed_settings"
private const val DISCUSSION_FIELD_EXTERNAL_ID = "external_id"

internal object FeedSettingKeys {
    const val AUTO_DOWNLOAD_EPISODES = "auto_download_episodes"
    const val CUSTOM_PLAYBACK_SPEED = "custom_playback_speed"
    const val EXCLUDE_FILTER = "exclude_filter"
    const val FEED_TITLE = "feed_title"
    const val FEED_TYPE = "feed_type"
    const val INCLUDE_FILTER = "include_filter"
    const val MIN_DURATION_SECS = "min_duration_secs"
    const val NEW_EPISODES_ACTION = "new_episodes_action"
    const val SKIP_ENDING_SECS = "skip_ending_secs"
    const val SKIP_INTRO_SECS = "skip_intro_secs"
    const val SKIP_SILENCE = "skip_silence"
    const val VOLUME_BOOST = "volume_boost"
}

@Serializable
data class DiscussionLink(
    val source: String,
    val url: String,
    @SerialName(DISCUSSION_FIELD_EXTERNAL_ID) val externalId: String? = null,
    val label: String? = null,
) {
    val displayLabel: String
        get() = label?.trim()?.takeIf { it.isNotEmpty() } ?: externalIdentifierLabel(source)
}

internal fun parseMetadataJsonObject(rawMetadataJson: String?): JsonObject? {
    val trimmed = rawMetadataJson?.trim().orEmpty()
    if (trimmed.isEmpty() || trimmed == "{}") return null
    return runCatching { coreJson.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
}

internal fun mayContainDiscussionsKey(metadataJson: String?): Boolean {
    if (metadataJson.isNullOrBlank() || metadataJson == "{}") return false
    return metadataJson.contains(METADATA_KEY_DISCUSSIONS) || metadataJson.contains("\\u")
}

internal fun hasDiscussionsInMetadata(metadataJson: String?): Boolean {
    if (!mayContainDiscussionsKey(metadataJson)) return false
    val obj = parseMetadataJsonObject(metadataJson) ?: return false
    val arr = obj[METADATA_KEY_DISCUSSIONS] as? JsonArray ?: return false
    return arr.isNotEmpty()
}

internal fun extractDiscussionsForEntry(
    metadataJson: String?,
    hackerNewsId: String? = null,
): List<DiscussionLink> {
    if (hackerNewsId.isNullOrBlank() && !mayContainDiscussionsKey(metadataJson)) {
        return emptyList()
    }
    return discussionsExtractForEntry(metadataJson.orEmpty(), hackerNewsId)
        .map(CoreDiscussionLink::toDomain)
}

internal fun mergeDiscussionLinkLists(
    existing: List<DiscussionLink>,
    incoming: List<DiscussionLink>,
): List<DiscussionLink> =
    discussionsMergeLists(
            existing.map(DiscussionLink::toCore),
            incoming.map(DiscussionLink::toCore),
        )
        .map(CoreDiscussionLink::toDomain)

internal fun mergeDiscussionIntoMetadata(
    existingMetadataJson: String?,
    link: DiscussionLink,
): String = discussionsMergeIntoMetadata(existingMetadataJson, link.toCore())

internal fun extractEntryEditedHlc(metaObj: JsonObject?): String? =
    (metaObj?.get(METADATA_KEY_EDITED_HLC) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf {
        it.isNotEmpty()
    }

internal fun extractEntryEditedHlc(metadataJson: String?): String? =
    metadataJson?.let(::metadataExtractEditedHlc)

internal fun isEntryUserEdited(metadataJson: String?): Boolean =
    metadataJson?.let(::metadataIsUserEdited) == true

internal fun stampEntryEditedHlc(metadataJson: String?, hlc: String): String =
    metadataStampEditedHlc(metadataJson, hlc)

internal fun mayContainUserEditedFeedSettingsKey(metadataJson: String?): Boolean {
    if (metadataJson.isNullOrBlank() || metadataJson == "{}") return false
    return metadataJson.contains(METADATA_KEY_USER_EDITED_FEED_SETTINGS) ||
        metadataJson.contains("\\u")
}

internal fun extractUserEditedFeedSettings(metadataJson: String?): List<String> {
    if (!mayContainUserEditedFeedSettingsKey(metadataJson)) return emptyList()
    return metadataExtractUserEditedFeedSettings(metadataJson.orEmpty())
}

internal fun stampUserEditedFeedSettings(metadataJson: String?, fields: List<String>): String =
    metadataStampUserEditedFeedSettings(metadataJson, fields)

internal fun mergeEntryMetadataJson(
    existingJson: String,
    incomingMeta: JsonObject?,
    incomingWins: Boolean,
): String = metadataMergeEntryJson(existingJson, incomingMeta?.toString(), incomingWins)

private fun DiscussionLink.toCore(): CoreDiscussionLink =
    CoreDiscussionLink(source = source, url = url, externalId = externalId, label = label)

private fun CoreDiscussionLink.toDomain(): DiscussionLink =
    DiscussionLink(source = source, url = url, externalId = externalId, label = label)
