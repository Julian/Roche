package com.grayvines.roche.playback.smarttube

import com.grayvines.roche.playback.formatPlaybackClock
import kotlinx.serialization.Serializable

private const val DEFAULT_SMARTTUBE_VOLUME = 50
private const val MS_PER_SECOND = 1_000L

@Serializable
data class PairedSmartTubeDevice(
    val id: String,
    val name: String,
    val screenId: String,
    val loungeToken: String,
    val tokenExpiresAtMs: Long,
) {
    override fun toString(): String =
        "PairedSmartTubeDevice(id=$id, name=$name, screenId=$screenId, " +
            "loungeToken=<redacted>, tokenExpiresAtMs=$tokenExpiresAtMs)"
}

enum class SmartTubePlayerStatus {
    IDLE,
    PLAYING,
    PAUSED,
    BUFFERING,
}

enum class SmartTubePlaybackOrigin {
    ROCHE,
    EXTERNAL,
}

data class SmartTubePlaybackState(
    val status: SmartTubePlayerStatus = SmartTubePlayerStatus.IDLE,
    val videoId: String? = null,
    val entryId: String? = null,
    val title: String = "",
    val channel: String = "",
    val currentTimeSec: Double = 0.0,
    val durationSec: Double = 0.0,
    val origin: SmartTubePlaybackOrigin = SmartTubePlaybackOrigin.ROCHE,
) {
    val isActive: Boolean
        get() = !videoId.isNullOrBlank() && status != SmartTubePlayerStatus.IDLE

    val isExternal: Boolean
        get() = isActive && origin == SmartTubePlaybackOrigin.EXTERNAL

    val isPlaying: Boolean
        get() = status == SmartTubePlayerStatus.PLAYING

    val isBuffering: Boolean
        get() = status == SmartTubePlayerStatus.BUFFERING

    val progressFraction: Float
        get() =
            if (durationSec <= 0.0) {
                0f
            } else {
                (currentTimeSec / durationSec).toFloat().coerceIn(0f, 1f)
            }

    val formattedElapsed: String
        get() = formatPlaybackClock((currentTimeSec.coerceAtLeast(0.0) * MS_PER_SECOND).toLong())

    val formattedDuration: String
        get() = formatPlaybackClock((durationSec.coerceAtLeast(0.0) * MS_PER_SECOND).toLong())

    val formattedClockSummary: String?
        get() =
            when {
                durationSec > 0.0 -> "$formattedElapsed / $formattedDuration"
                currentTimeSec > 0.0 -> formattedElapsed
                else -> null
            }
}

data class SmartTubeUiState(
    val devices: List<PairedSmartTubeDevice> = emptyList(),
    val connectedDeviceId: String? = null,
    val availabilityByDeviceId: Map<String, Boolean> = emptyMap(),
    val playbackByDeviceId: Map<String, SmartTubePlaybackState> = emptyMap(),
    val playback: SmartTubePlaybackState = SmartTubePlaybackState(),
    val volume: Int = DEFAULT_SMARTTUBE_VOLUME,
    val isPairing: Boolean = false,
    val isConnecting: Boolean = false,
    val isRefreshingAvailability: Boolean = false,
    val lastError: String? = null,
    val pairSuccessCount: Long = 0L,
) {
    val connectedDevice: PairedSmartTubeDevice?
        get() = connectedDeviceId?.let { id -> devices.firstOrNull { it.id == id } }

    val isConnected: Boolean
        get() = connectedDevice != null

    val isCastingVideo: Boolean
        get() = isConnected && playback.isActive
}

data class SmartTubeVideoRequest(
    val entryId: String? = null,
    val url: String,
    val title: String,
    val channel: String? = null,
    val readProgress: Double = 0.0,
    val durationSeconds: Long? = null,
)
