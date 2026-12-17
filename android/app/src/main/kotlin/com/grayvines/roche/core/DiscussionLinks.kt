package com.grayvines.roche.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import uniffi.roche_core_ffi.FfiDiscussionLink
import uniffi.roche_core_ffi.discussionsExtractForEntry
import uniffi.roche_core_ffi.discussionsMergeIntoMetadata
import uniffi.roche_core_ffi.discussionsMergeJsonArrays
import uniffi.roche_core_ffi.discussionsMergeLists
import uniffi.roche_core_ffi.discussionsParseFromMetadata
import uniffi.roche_core_ffi.metadataExtractEditedHlc
import uniffi.roche_core_ffi.metadataIsUserEdited
import uniffi.roche_core_ffi.metadataMergeEntryJson
import uniffi.roche_core_ffi.metadataStampEditedHlc

internal const val METADATA_KEY_DISCUSSIONS = "discussions"
internal const val METADATA_KEY_EDITED_HLC = "edited_hlc"
private const val DISCUSSION_FIELD_EXTERNAL_ID = "external_id"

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

private fun mayContainDiscussionsKey(metadataJson: String?): Boolean {
    if (metadataJson.isNullOrBlank() || metadataJson == "{}") return false
    return metadataJson.contains(METADATA_KEY_DISCUSSIONS) || metadataJson.contains("\\u")
}

internal fun parseDiscussionLinks(metadataJson: String?): List<DiscussionLink> {
    if (!mayContainDiscussionsKey(metadataJson)) return emptyList()
    return metadataJson
        ?.let(::discussionsParseFromMetadata)
        ?.map(FfiDiscussionLink::toDomain)
        .orEmpty()
}

internal fun extractDiscussionsForEntry(
    metadataJson: String?,
    hackerNewsId: String? = null,
): List<DiscussionLink> {
    if (hackerNewsId.isNullOrBlank() && !mayContainDiscussionsKey(metadataJson)) {
        return emptyList()
    }
    return discussionsExtractForEntry(metadataJson.orEmpty(), hackerNewsId)
        .map(FfiDiscussionLink::toDomain)
}

internal fun mergeDiscussionLinkLists(
    existing: List<DiscussionLink>,
    incoming: List<DiscussionLink>,
): List<DiscussionLink> =
    discussionsMergeLists(
            existing.map(DiscussionLink::toFfi),
            incoming.map(DiscussionLink::toFfi),
        )
        .map(FfiDiscussionLink::toDomain)

internal fun mergeDiscussionIntoMetadata(
    existingMetadataJson: String?,
    link: DiscussionLink,
): String = discussionsMergeIntoMetadata(existingMetadataJson, link.toFfi())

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

internal fun mergeEntryMetadataJson(
    existingJson: String,
    incomingMeta: JsonObject?,
    incomingWins: Boolean,
): String = metadataMergeEntryJson(existingJson, incomingMeta?.toString(), incomingWins)

internal fun mergeDiscussionsJsonArrays(existing: JsonArray, incoming: JsonArray): JsonArray =
    coreJson.parseToJsonElement(
        discussionsMergeJsonArrays(existing.toString(), incoming.toString())
    ) as JsonArray

private fun DiscussionLink.toFfi(): FfiDiscussionLink =
    FfiDiscussionLink(source = source, url = url, externalId = externalId, label = label)

private fun FfiDiscussionLink.toDomain(): DiscussionLink =
    DiscussionLink(source = source, url = url, externalId = externalId, label = label)
