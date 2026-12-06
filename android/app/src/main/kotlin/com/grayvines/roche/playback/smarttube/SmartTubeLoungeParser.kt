package com.grayvines.roche.playback.smarttube

import com.grayvines.roche.core.coreJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

private const val MIN_PAIRING_CODE_DIGITS = 9
private const val MAX_PAIRING_CODE_DIGITS = 16
private const val DEFAULT_TV_NAME = "SmartTube TV"
private const val DEFAULT_TOKEN_TTL_MS = 12L * 60L * 60L * 1_000L
private const val MIN_RESUME_PROGRESS = 0.01
private const val MAX_RESUME_PROGRESS = 0.98
private const val KEY_SCREEN_ID = "screenId"
private const val KEY_LOUNGE_TOKEN = "loungeToken"
private const val KEY_EXPIRATION = "expiration"

internal data class ParsedLoungeScreen(
    val screenId: String,
    val loungeToken: String,
    val name: String,
    val tokenExpiresAtMs: Long,
) {
    override fun toString(): String =
        "ParsedLoungeScreen(screenId=$screenId, loungeToken=<redacted>, " +
            "name=$name, tokenExpiresAtMs=$tokenExpiresAtMs)"
}

internal data class ParsedLoungeTokenRefresh(
    val screenId: String,
    val loungeToken: String,
    val tokenExpiresAtMs: Long,
) {
    override fun toString(): String =
        "ParsedLoungeTokenRefresh(screenId=$screenId, loungeToken=<redacted>, " +
            "tokenExpiresAtMs=$tokenExpiresAtMs)"
}

internal data class ParsedLoungeBindState(
    val sid: String? = null,
    val gSessionId: String? = null,
    val videoId: String? = null,
    val currentTimeSec: Double? = null,
    val durationSec: Double? = null,
    val playerStatus: SmartTubePlayerStatus? = null,
    val volume: Int? = null,
    val screenDisconnected: Boolean = false,
    val playbackCleared: Boolean = false,
) {
    override fun toString(): String =
        "ParsedLoungeBindState(sid=<redacted>, gSessionId=<redacted>, videoId=$videoId, " +
            "currentTimeSec=$currentTimeSec, durationSec=$durationSec, " +
            "playerStatus=$playerStatus, volume=$volume, " +
            "screenDisconnected=$screenDisconnected, playbackCleared=$playbackCleared)"
}

internal object SmartTubeLoungeParser {
    fun normalizePairingCode(raw: String): String =
        buildString(raw.length) {
            for (ch in raw) {
                if (!ch.isWhitespace() && ch != '-' && ch != '\u00A0') {
                    append(ch)
                }
            }
        }

    fun parsePairingCode(raw: String): String? {
        val normalized = normalizePairingCode(raw)
        val validLength = normalized.length in MIN_PAIRING_CODE_DIGITS..MAX_PAIRING_CODE_DIGITS
        return if (validLength && normalized.all { it in '0'..'9' }) normalized else null
    }

    fun computeResumeStartSeconds(readProgress: Double, durationSeconds: Long?): Double {
        if (durationSeconds == null || durationSeconds <= 0L) return 0.0
        if (!readProgress.isFinite() || readProgress !in MIN_RESUME_PROGRESS..MAX_RESUME_PROGRESS) {
            return 0.0
        }
        return durationSeconds.toDouble() * readProgress
    }

    fun parseGetScreenResponse(
        body: String,
        nowMs: Long = System.currentTimeMillis(),
    ): ParsedLoungeScreen? {
        val root = parseJsonObjectOrNull(body) ?: return null
        val screenObj = root["screen"]?.asJsonObjectOrNull() ?: root
        val screenId = screenObj.stringField(KEY_SCREEN_ID) ?: return null
        val loungeToken =
            screenObj.stringField(KEY_LOUNGE_TOKEN)
                ?: root.stringField(KEY_LOUNGE_TOKEN)
                ?: return null
        val name = screenObj.stringField("name") ?: DEFAULT_TV_NAME
        val expiration =
            screenObj.longField(KEY_EXPIRATION)
                ?: root.longField(KEY_EXPIRATION)
                ?: nowMs + DEFAULT_TOKEN_TTL_MS
        return ParsedLoungeScreen(
            screenId = screenId,
            loungeToken = loungeToken,
            name = name,
            tokenExpiresAtMs = expiration,
        )
    }

    fun parseLoungeTokenBatchResponse(
        body: String,
        expectedScreenId: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): ParsedLoungeTokenRefresh? {
        val root = parseJsonObjectOrNull(body) ?: return null
        val screens = root["screens"]?.asJsonArrayOrNull() ?: return null
        val target =
            screens
                .mapNotNull { it.asJsonObjectOrNull() }
                .firstOrNull { obj ->
                    expectedScreenId == null || obj.stringField(KEY_SCREEN_ID) == expectedScreenId
                }
        val screenId = target?.stringField(KEY_SCREEN_ID) ?: expectedScreenId ?: return null
        val loungeToken = target?.stringField(KEY_LOUNGE_TOKEN) ?: return null
        val expiration = target.longField(KEY_EXPIRATION) ?: nowMs + DEFAULT_TOKEN_TTL_MS
        return ParsedLoungeTokenRefresh(
            screenId = screenId,
            loungeToken = loungeToken,
            tokenExpiresAtMs = expiration,
        )
    }

    fun parseAvailabilityResponse(body: String, expectedScreenId: String? = null): Boolean {
        val root = parseJsonObjectOrNull(body) ?: return false
        val screens = root["screens"]?.asJsonArrayOrNull() ?: return false
        return screens
            .mapNotNull { it.asJsonObjectOrNull() }
            .any { obj ->
                val matchesScreen =
                    expectedScreenId == null || obj.stringField(KEY_SCREEN_ID) == expectedScreenId
                matchesScreen && obj.stringField("status").equals("online", ignoreCase = true)
            }
    }

    fun parseLoungeBindChunks(body: String): ParsedLoungeBindState = parseSmartTubeBindChunks(body)
}

internal fun parseJsonObjectOrNull(raw: String): JsonObject? = runCatching {
    coreJson.parseToJsonElement(raw.trim()).jsonObject
}
    .getOrNull()

internal fun parseJsonArrayOrNull(raw: String): JsonArray? = runCatching {
    coreJson.parseToJsonElement(raw.trim()).jsonArray
}
    .getOrNull()

internal fun JsonElement.asJsonObjectOrNull(): JsonObject? = this as? JsonObject

internal fun JsonElement.asJsonArrayOrNull(): JsonArray? = this as? JsonArray

internal fun JsonElement.asStringOrNull(): String? =
    (this as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

internal fun JsonObject.stringField(key: String): String? = this[key]?.asStringOrNull()

internal fun JsonObject.longField(key: String): Long? =
    (this[key] as? JsonPrimitive)?.let { prim ->
        prim.longOrNull ?: prim.contentOrNull?.trim()?.toLongOrNull()
    }

internal fun JsonObject.intField(key: String): Int? =
    (this[key] as? JsonPrimitive)?.let { prim ->
        prim.intOrNull ?: prim.contentOrNull?.trim()?.toIntOrNull()
    }

internal fun JsonObject.doubleField(key: String): Double? =
    (this[key] as? JsonPrimitive)?.let { prim ->
        prim.doubleOrNull ?: prim.contentOrNull?.trim()?.toDoubleOrNull()
    }
