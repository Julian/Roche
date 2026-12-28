package com.grayvines.roche.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import uniffi.roche_core.RebroadcastCueStatus as CoreRebroadcastCueStatus
import uniffi.roche_core.RebroadcastLinkOrigin as CoreRebroadcastLinkOrigin
import uniffi.roche_core.RebroadcastTier as CoreRebroadcastTier

enum class RebroadcastLinkOrigin(val wireValue: String) {
    AUTO_MATCH("auto_match"),
    MANUAL("manual");

    internal fun toCore(): CoreRebroadcastLinkOrigin =
        when (this) {
            AUTO_MATCH -> CoreRebroadcastLinkOrigin.AUTO_MATCH
            MANUAL -> CoreRebroadcastLinkOrigin.MANUAL
        }

    companion object {
        fun fromWireValue(raw: String?): RebroadcastLinkOrigin =
            if (raw?.trim()?.lowercase() == "manual") {
                MANUAL
            } else {
                AUTO_MATCH
            }

        internal fun fromCore(core: CoreRebroadcastLinkOrigin): RebroadcastLinkOrigin =
            when (core) {
                CoreRebroadcastLinkOrigin.AUTO_MATCH -> AUTO_MATCH
                CoreRebroadcastLinkOrigin.MANUAL -> MANUAL
            }
    }
}

enum class RebroadcastTier(val wireValue: String) {
    IDENTITY_REUSE("identity_reuse"),
    TITLE_AND_STRUCTURE("title_and_structure"),
    CONTENT_FINGERPRINT("content_fingerprint");

    internal fun toCore(): CoreRebroadcastTier =
        when (this) {
            IDENTITY_REUSE -> CoreRebroadcastTier.IDENTITY_REUSE
            TITLE_AND_STRUCTURE -> CoreRebroadcastTier.TITLE_AND_STRUCTURE
            CONTENT_FINGERPRINT -> CoreRebroadcastTier.CONTENT_FINGERPRINT
        }

    companion object {
        fun fromWireValueOrNull(raw: String?): RebroadcastTier? =
            when (raw?.trim()?.lowercase()?.replace('-', '_')) {
                "identity_reuse" -> IDENTITY_REUSE
                "title_and_structure" -> TITLE_AND_STRUCTURE
                "content_fingerprint" -> CONTENT_FINGERPRINT
                else -> null
            }

        internal fun fromCore(core: CoreRebroadcastTier): RebroadcastTier =
            when (core) {
                CoreRebroadcastTier.IDENTITY_REUSE -> IDENTITY_REUSE
                CoreRebroadcastTier.TITLE_AND_STRUCTURE -> TITLE_AND_STRUCTURE
                CoreRebroadcastTier.CONTENT_FINGERPRINT -> CONTENT_FINGERPRINT
            }
    }
}

enum class RebroadcastCueStatus(val wireValue: String) {
    DETECTED("detected"),
    REJECTED("rejected");

    internal fun toCore(): CoreRebroadcastCueStatus =
        when (this) {
            DETECTED -> CoreRebroadcastCueStatus.DETECTED
            REJECTED -> CoreRebroadcastCueStatus.REJECTED
        }

    companion object {
        fun fromWireValue(raw: String?): RebroadcastCueStatus =
            if (raw?.trim()?.lowercase() == "rejected") REJECTED else DETECTED

        internal fun fromCore(core: CoreRebroadcastCueStatus): RebroadcastCueStatus =
            when (core) {
                CoreRebroadcastCueStatus.DETECTED -> DETECTED
                CoreRebroadcastCueStatus.REJECTED -> REJECTED
            }
    }
}

data class ReaderRebroadcastEdition(
    val entryId: String,
    val title: String,
    val publishedAt: String?,
    val duration: String?,
    val isCurrent: Boolean,
    val isLatest: Boolean,
    val isConsumed: Boolean,
    val hasUpdates: Boolean,
    val updateReasons: List<String> = emptyList(),
    val linkOrigin: RebroadcastLinkOrigin? = null,
)

data class ReaderNewerEditionHint(
    val entryId: String,
    val title: String,
    val publishedAt: String?,
    val hasUpdates: Boolean,
)

data class ReaderStandaloneRebroadcast(
    val cues: List<String> = emptyList(),
    val hasUpdates: Boolean = false,
    val updateReasons: List<String> = emptyList(),
    val originalAirHint: String? = null,
)

data class ReaderRebroadcastBundle(
    val requestedEntryId: String,
    val resolvedEntryId: String,
    val redirectedToLatest: Boolean,
    val originalPublishedAt: String?,
    val editions: List<ReaderRebroadcastEdition>,
    val newerUnconsumedEdition: ReaderNewerEditionHint? = null,
    val standalone: ReaderStandaloneRebroadcast? = null,
    val richerProseHtml: String? = null,
    val richerProseText: String? = null,
    val richerProseEntryId: String? = null,
    val richerProseBaseUrl: String? = null,
    val richerProsePublishedAt: String? = null,
    val carryOverProgress: Double = 0.0,
) {
    val hasEditionChain: Boolean
        get() = editions.size >= 2

    val currentEdition: ReaderRebroadcastEdition?
        get() = editions.firstOrNull { it.isCurrent }

    val originalEditionId: String?
        get() = editions.firstOrNull()?.entryId
}

data class RebroadcastScanOutcome(
    val usedServer: Boolean,
    val serverConfigured: Boolean = false,
    val linksCreated: Int = 0,
    val linksUpdated: Int = 0,
    val cuesCreated: Int = 0,
    val queueSwapped: Int = 0,
    val queuePruned: Int = 0,
    val syncWarning: String? = null,
)

internal fun parseJsonStringList(rawJson: String?): List<String> {
    if (rawJson.isNullOrBlank() || rawJson == "[]") return emptyList()
    val arr =
        runCatching { Json.parseToJsonElement(rawJson) as? JsonArray }.getOrNull()
            ?: return emptyList()
    return arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
}
