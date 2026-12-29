package com.grayvines.roche.playback.smarttube

import uniffi.roche_core.LoungePlayerStatus
import uniffi.roche_core_ffi.loungeComputeResumeStartSeconds
import uniffi.roche_core_ffi.loungeParseAvailabilityResponse
import uniffi.roche_core_ffi.loungeParseBindChunks
import uniffi.roche_core_ffi.loungeParseGetScreenResponse
import uniffi.roche_core_ffi.loungeParsePairingCode
import uniffi.roche_core_ffi.loungeParseTokenBatchResponse
import uniffi.roche_core_ffi.loungeParseYoutubeOembedResponse
import uniffi.roche_core_ffi.loungeYoutubeOembedUrl

internal data class ParsedYouTubeOembedMeta(
    val title: String,
    val authorName: String? = null,
)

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
    fun parsePairingCode(raw: String): String? = loungeParsePairingCode(raw)

    fun computeResumeStartSeconds(readProgress: Double, durationSeconds: Long?): Double =
        loungeComputeResumeStartSeconds(readProgress, durationSeconds)

    fun parseGetScreenResponse(
        body: String,
        nowMs: Long = System.currentTimeMillis(),
    ): ParsedLoungeScreen? =
        loungeParseGetScreenResponse(body, nowMs)?.let { parsed ->
            ParsedLoungeScreen(
                screenId = parsed.screenId,
                loungeToken = parsed.loungeToken,
                name = parsed.name,
                tokenExpiresAtMs = parsed.expirationMs,
            )
        }

    fun parseLoungeTokenBatchResponse(
        body: String,
        expectedScreenId: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): ParsedLoungeTokenRefresh? =
        loungeParseTokenBatchResponse(body, expectedScreenId, nowMs)?.let { parsed ->
            ParsedLoungeTokenRefresh(
                screenId = parsed.screenId,
                loungeToken = parsed.loungeToken,
                tokenExpiresAtMs = parsed.expirationMs,
            )
        }

    fun parseAvailabilityResponse(body: String, expectedScreenId: String? = null): Boolean =
        loungeParseAvailabilityResponse(body, expectedScreenId)

    fun youtubeOembedUrl(videoId: String): String? = loungeYoutubeOembedUrl(videoId)

    fun parseYouTubeOembedResponse(body: String): ParsedYouTubeOembedMeta? =
        loungeParseYoutubeOembedResponse(body)?.let { parsed ->
            ParsedYouTubeOembedMeta(title = parsed.title, authorName = parsed.authorName)
        }

    fun parseLoungeBindChunks(body: String): ParsedLoungeBindState {
        val parsed = loungeParseBindChunks(body)
        return ParsedLoungeBindState(
            sid = parsed.sid,
            gSessionId = parsed.gsessionid,
            videoId = parsed.videoId,
            currentTimeSec = parsed.currentTimeSec,
            durationSec = parsed.durationSec,
            playerStatus = parsed.playerStatus?.toSmartTubeStatus(),
            volume = parsed.volume?.toInt(),
            screenDisconnected = parsed.screenDisconnected,
            playbackCleared = parsed.playbackCleared,
        )
    }

    private fun LoungePlayerStatus.toSmartTubeStatus(): SmartTubePlayerStatus =
        when (this) {
            LoungePlayerStatus.PLAYING -> SmartTubePlayerStatus.PLAYING
            LoungePlayerStatus.PAUSED -> SmartTubePlayerStatus.PAUSED
            LoungePlayerStatus.BUFFERING -> SmartTubePlayerStatus.BUFFERING
            LoungePlayerStatus.IDLE -> SmartTubePlayerStatus.IDLE
        }
}
