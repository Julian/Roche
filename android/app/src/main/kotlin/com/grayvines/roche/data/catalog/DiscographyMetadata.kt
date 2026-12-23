package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.coreJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import uniffi.roche_core_ffi.catalogCanonicalReleaseType
import uniffi.roche_core_ffi.catalogClassifyAndCleanReleaseTitle
import uniffi.roche_core_ffi.catalogNormalizeAlbumMatchKey
import uniffi.roche_core_ffi.catalogReleaseTypeSortRank

private const val KEY_RELEASE_TYPE = "release_type"
private const val KEY_SUBTITLE = "subtitle"

internal fun parseCanonicalReleaseType(raw: String?): String? =
    raw?.let(::catalogCanonicalReleaseType)

internal fun buildReleaseTypeMetadataJson(releaseType: String?): String {
    val canonical = parseCanonicalReleaseType(releaseType) ?: return "{}"
    return JsonObject(mapOf(KEY_RELEASE_TYPE to JsonPrimitive(canonical))).toString()
}

internal fun extractArtistSubtitle(metadataJson: String): String? {
    val obj = runCatching { coreJson.parseToJsonElement(metadataJson) as? JsonObject }.getOrNull()
    return (obj?.get(KEY_SUBTITLE) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf {
        it.isNotEmpty()
    }
}

internal fun extractReleaseType(metadataJson: String, title: String = ""): String {
    val obj = runCatching { coreJson.parseToJsonElement(metadataJson) as? JsonObject }.getOrNull()
    val explicit =
        parseCanonicalReleaseType((obj?.get(KEY_RELEASE_TYPE) as? JsonPrimitive)?.contentOrNull)
    return explicit ?: inferReleaseTypeFromTitle(title)
}

internal fun inferReleaseTypeFromTitle(rawTitle: String): String =
    catalogClassifyAndCleanReleaseTitle(rawTitle).releaseType

internal fun normalizeDiscographyTitleKey(rawTitle: String): String =
    catalogNormalizeAlbumMatchKey(rawTitle)

internal fun releaseTypeSortRank(releaseType: String): Int =
    catalogReleaseTypeSortRank(releaseType).toInt()
