package com.grayvines.roche.core

import java.util.Locale
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import uniffi.roche_core.FoundInSource as CoreFoundInSource
import uniffi.roche_core_ffi.foundInExtractForEntry
import uniffi.roche_core_ffi.foundInIsSelfReference
import uniffi.roche_core_ffi.foundInMergeIntoMetadata

internal const val METADATA_KEY_FOUND_IN = "found_in"
private const val FOUND_IN_FIELD_ENTRY_ID = "entry_id"
private const val FOUND_IN_FIELD_SOURCE_NAME = "source_name"
private const val FOUND_IN_FIELD_SAVED_AT = "saved_at"
private const val SAVED_LINK_FALLBACK_LABEL = "Saved Link"
private val URL_LIKE_SCHEME_PREFIXES =
    listOf("http://", "https://", "feed://", "mailto:", LOCAL_PDF_SCHEME, LOCAL_EPUB_SCHEME)

@Serializable
data class FoundInSource(
    @SerialName(FOUND_IN_FIELD_ENTRY_ID) val entryId: String? = null,
    val title: String,
    val url: String? = null,
    @SerialName(FOUND_IN_FIELD_SOURCE_NAME) val sourceName: String? = null,
    @SerialName(FOUND_IN_FIELD_SAVED_AT) val savedAt: String? = null,
)

data class ResolvedFoundInLink(
    val source: FoundInSource,
    val targetEntryId: String? = null,
)

internal fun mayContainFoundInKey(metadataJson: String?): Boolean {
    if (metadataJson.isNullOrBlank() || metadataJson == "{}") return false
    return metadataJson.contains(METADATA_KEY_FOUND_IN) || metadataJson.contains("\\u")
}

internal fun extractFoundInSources(metadataJson: String?): List<FoundInSource> {
    if (!mayContainFoundInKey(metadataJson)) {
        return emptyList()
    }
    return foundInExtractForEntry(metadataJson.orEmpty()).map(CoreFoundInSource::toDomain)
}

internal fun mergeFoundInIntoMetadata(
    metadataJson: String?,
    source: FoundInSource,
): String = foundInMergeIntoMetadata(metadataJson.orEmpty(), source.toCore())

internal fun mergeFoundInSourceLists(sources: List<FoundInSource>): List<FoundInSource> {
    if (sources.isEmpty()) return emptyList()
    var mergedJson = "{}"
    for (source in sources) {
        mergedJson = foundInMergeIntoMetadata(mergedJson, source.toCore())
    }
    return extractFoundInSources(mergedJson)
}

internal fun isSelfFoundInReference(
    source: FoundInSource,
    targetEntryId: String?,
    targetUrl: String?,
): Boolean = foundInIsSelfReference(source.toCore(), targetEntryId, targetUrl)

internal fun sanitizeFoundInExternalUrl(rawUrl: String?): String? {
    val trimmed =
        rawUrl?.trim()?.takeIf { it.isNotEmpty() && !isLocalDocumentUrl(it) } ?: return null
    val sanitized = sanitizePublicHttpUrl(trimmed) ?: return null
    return sanitized.takeIf(::isSyncablePublicUrl)
}

internal fun isUrlLikeSourceName(raw: String, feedUrl: String? = null): Boolean {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return false
    val lower = trimmed.lowercase(Locale.ROOT)
    if (URL_LIKE_SCHEME_PREFIXES.any { lower.startsWith(it) }) return true
    return !feedUrl.isNullOrBlank() && isUrlPlaceholderFeedTitle(trimmed, feedUrl)
}

internal fun cleanFoundInSourceName(raw: String?, feedUrl: String? = null): String? {
    val cleaned = raw?.let(::stripInlineMathDelimiters)?.trim().orEmpty()
    if (cleaned.isEmpty() || cleaned.equals(SAVED_LINK_FALLBACK_LABEL, ignoreCase = true)) {
        return null
    }
    return cleaned.takeUnless { isUrlLikeSourceName(it, feedUrl) }
}

internal fun stripArxivVersion(arxivId: String): String {
    val trimmed = arxivId.trim()
    val vIdx = trimmed.lastIndexOfAny(charArrayOf('v', 'V'))
    if (vIdx <= 0 || vIdx >= trimmed.lastIndex) return trimmed
    val suffix = trimmed.substring(vIdx + 1)
    return if (suffix.all { it in '0'..'9' }) trimmed.substring(0, vIdx) else trimmed
}

internal fun buildFoundInSource(
    entryId: String?,
    title: String,
    url: String?,
    sourceName: String?,
    savedAt: String? = null,
    feedUrl: String? = null,
): FoundInSource? {
    val cleanTitle = stripInlineMathDelimiters(title).trim()
    if (cleanTitle.isEmpty()) return null
    val cleanEntryId = entryId?.trim()?.takeIf { it.isNotEmpty() }
    val cleanUrl = sanitizeFoundInExternalUrl(url)
    if (cleanEntryId == null && cleanUrl == null) return null
    val cleanSourceName = cleanFoundInSourceName(sourceName, feedUrl = feedUrl)
    val cleanSavedAt = savedAt?.trim()?.takeIf { it.isNotEmpty() }
    return FoundInSource(
        entryId = cleanEntryId,
        title = cleanTitle,
        url = cleanUrl,
        sourceName = cleanSourceName,
        savedAt = cleanSavedAt,
    )
}

internal fun List<FoundInSource>.containsFoundInSource(candidate: FoundInSource?): Boolean {
    if (candidate == null || isEmpty()) return false
    val candId = candidate.entryId?.trim()?.takeIf { it.isNotEmpty() }
    val candKey = candidate.url?.let(::canonicalizeUrlMatchKey)
    val candCanon = candidate.url?.let(::canonicalizeSyncUrl)?.takeIf { it.isNotEmpty() }
    return any { existing ->
        val existingId = existing.entryId?.trim()?.takeIf { it.isNotEmpty() }
        if (candId != null && existingId != null) {
            candId == existingId
        } else {
            urlsMatchCanonical(existing.url, candKey, candCanon)
        }
    }
}

private fun urlsMatchCanonical(
    existingUrl: String?,
    candidateMatchKey: String?,
    candidateCanonUrl: String?,
): Boolean {
    val cleanExisting = existingUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    if (candidateMatchKey != null && canonicalizeUrlMatchKey(cleanExisting) == candidateMatchKey) {
        return true
    }
    return candidateCanonUrl != null && canonicalizeSyncUrl(cleanExisting) == candidateCanonUrl
}

private fun FoundInSource.toCore(): CoreFoundInSource =
    CoreFoundInSource(
        entryId = entryId,
        title = title,
        url = url,
        sourceName = sourceName,
        savedAt = savedAt,
    )

private fun CoreFoundInSource.toDomain(): FoundInSource =
    FoundInSource(
        entryId = entryId,
        title = title,
        url = url,
        sourceName = sourceName,
        savedAt = savedAt,
    )
