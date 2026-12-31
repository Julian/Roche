package com.grayvines.roche.model

import java.util.Locale
import kotlin.math.roundToLong
import uniffi.roche_core.NewEpisodesAction as CoreNewEpisodesAction
import uniffi.roche_core.PodcastFeedSettings as CorePodcastFeedSettings
import uniffi.roche_core.VolumeBoost as CoreVolumeBoost
import uniffi.roche_core_ffi.podcastSanitizeFeedSettings

private const val MIN_PODCAST_PLAYBACK_SPEED = 0.5
private const val MAX_PODCAST_PLAYBACK_SPEED = 3.5
private const val PLAYBACK_SPEED_ROUND_SCALE = 100.0
internal const val MAX_PODCAST_SKIP_SECONDS = 3_600
internal const val MAX_PODCAST_FILTER_LENGTH = 1_024
internal const val MAX_PODCAST_MIN_DURATION_SECONDS = 86_400

private val UNICODE_EXTRA_WHITESPACE: Set<Char> =
    setOf(
        '\u0085',
        '\u00A0',
        '\u1680',
        '\u2000',
        '\u2001',
        '\u2002',
        '\u2003',
        '\u2004',
        '\u2005',
        '\u2006',
        '\u2007',
        '\u2008',
        '\u2009',
        '\u200A',
        '\u2028',
        '\u2029',
        '\u202F',
        '\u205F',
        '\u3000',
    )

private const val VOLUME_FACTOR_OFF = 1.0f
private const val VOLUME_FACTOR_LIGHT_REDUCTION = 0.5f
private const val VOLUME_FACTOR_HEAVY_REDUCTION = 0.2f
private const val VOLUME_FACTOR_LIGHT_BOOST = 1.6f
private const val VOLUME_FACTOR_MEDIUM_BOOST = 2.4f
private const val VOLUME_FACTOR_HEAVY_BOOST = 3.6f

enum class NewEpisodesAction(val wireValue: String, val label: String) {
    INBOX("inbox", "Inbox only"),
    QUEUE_TOP("queue_top", "Add to top of Up Next"),
    QUEUE_BOTTOM("queue_bottom", "Add to bottom of Up Next");

    companion object {
        fun fromWireValue(raw: String?): NewEpisodesAction =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: INBOX
    }
}

enum class VolumeBoost(
    val wireValue: String,
    val label: String,
    val adaptionFactor: Float,
) {
    OFF("off", "Off", VOLUME_FACTOR_OFF),
    LIGHT_REDUCTION("light_reduction", "Light reduction", VOLUME_FACTOR_LIGHT_REDUCTION),
    HEAVY_REDUCTION("heavy_reduction", "Heavy reduction", VOLUME_FACTOR_HEAVY_REDUCTION),
    LIGHT_BOOST("light_boost", "Light boost", VOLUME_FACTOR_LIGHT_BOOST),
    MEDIUM_BOOST("medium_boost", "Medium boost", VOLUME_FACTOR_MEDIUM_BOOST),
    HEAVY_BOOST("heavy_boost", "High boost", VOLUME_FACTOR_HEAVY_BOOST);

    val isBoost: Boolean
        get() = adaptionFactor > VOLUME_FACTOR_OFF

    companion object {
        val DEFAULT_FOR_PODCAST: VolumeBoost = HEAVY_BOOST
        const val WIRE_DEFAULT: String = "default"

        fun fromWireValueOrNull(raw: String?): VolumeBoost? =
            raw?.trim()
                ?.lowercase(Locale.ROOT)
                ?.replace('-', '_')
                ?.takeIf { it.isNotEmpty() && it != WIRE_DEFAULT }
                ?.let { normalized -> entries.firstOrNull { it.wireValue == normalized } }

        fun fromWireValueOrDefault(raw: String?): VolumeBoost =
            fromWireValueOrNull(raw) ?: DEFAULT_FOR_PODCAST

        fun toSyncWireValue(boost: VolumeBoost?): String = boost?.wireValue ?: WIRE_DEFAULT
    }
}

data class PodcastFeedSettings(
    val autoDownloadEpisodes: Boolean = false,
    val customPlaybackSpeed: Float? = null,
    val skipIntroSecs: Int = 0,
    val skipEndingSecs: Int = 0,
    val skipSilence: Boolean? = null,
    val volumeBoost: VolumeBoost? = null,
    val newEpisodesAction: NewEpisodesAction = NewEpisodesAction.INBOX,
    val includeFilter: String = "",
    val excludeFilter: String = "",
    val minDurationSecs: Int? = null,
) {
    val hasNonDefaultSettings: Boolean
        get() =
            autoDownloadEpisodes ||
                customPlaybackSpeed != null ||
                skipIntroSecs > 0 ||
                skipEndingSecs > 0 ||
                skipSilence != null ||
                volumeBoost != null ||
                newEpisodesAction != NewEpisodesAction.INBOX ||
                includeFilter.isNotBlank() ||
                excludeFilter.isNotBlank() ||
                minDurationSecs != null
}

internal fun NewEpisodesAction.toCore(): CoreNewEpisodesAction =
    when (this) {
        NewEpisodesAction.INBOX -> CoreNewEpisodesAction.INBOX
        NewEpisodesAction.QUEUE_TOP -> CoreNewEpisodesAction.QUEUE_TOP
        NewEpisodesAction.QUEUE_BOTTOM -> CoreNewEpisodesAction.QUEUE_BOTTOM
    }

internal fun CoreNewEpisodesAction.toDomain(): NewEpisodesAction =
    when (this) {
        CoreNewEpisodesAction.INBOX -> NewEpisodesAction.INBOX
        CoreNewEpisodesAction.QUEUE_TOP -> NewEpisodesAction.QUEUE_TOP
        CoreNewEpisodesAction.QUEUE_BOTTOM -> NewEpisodesAction.QUEUE_BOTTOM
    }

internal fun VolumeBoost.toCore(): CoreVolumeBoost =
    when (this) {
        VolumeBoost.OFF -> CoreVolumeBoost.OFF
        VolumeBoost.LIGHT_REDUCTION -> CoreVolumeBoost.LIGHT_REDUCTION
        VolumeBoost.HEAVY_REDUCTION -> CoreVolumeBoost.HEAVY_REDUCTION
        VolumeBoost.LIGHT_BOOST -> CoreVolumeBoost.LIGHT_BOOST
        VolumeBoost.MEDIUM_BOOST -> CoreVolumeBoost.MEDIUM_BOOST
        VolumeBoost.HEAVY_BOOST -> CoreVolumeBoost.HEAVY_BOOST
    }

internal fun CoreVolumeBoost.toDomain(): VolumeBoost =
    when (this) {
        CoreVolumeBoost.OFF -> VolumeBoost.OFF
        CoreVolumeBoost.LIGHT_REDUCTION -> VolumeBoost.LIGHT_REDUCTION
        CoreVolumeBoost.HEAVY_REDUCTION -> VolumeBoost.HEAVY_REDUCTION
        CoreVolumeBoost.LIGHT_BOOST -> VolumeBoost.LIGHT_BOOST
        CoreVolumeBoost.MEDIUM_BOOST -> VolumeBoost.MEDIUM_BOOST
        CoreVolumeBoost.HEAVY_BOOST -> VolumeBoost.HEAVY_BOOST
    }

internal fun roundPlaybackSpeedForFfi(raw: Float?): Double? {
    val value = raw?.toDouble()?.takeIf(Double::isFinite) ?: return null
    val clamped = value.coerceIn(MIN_PODCAST_PLAYBACK_SPEED, MAX_PODCAST_PLAYBACK_SPEED)
    return (clamped * PLAYBACK_SPEED_ROUND_SCALE).roundToLong() / PLAYBACK_SPEED_ROUND_SCALE
}

internal fun PodcastFeedSettings.toCore(): CorePodcastFeedSettings =
    CorePodcastFeedSettings(
        autoDownloadEpisodes = autoDownloadEpisodes,
        customPlaybackSpeed = roundPlaybackSpeedForFfi(customPlaybackSpeed),
        skipIntroSecs = skipIntroSecs.toLong(),
        skipEndingSecs = skipEndingSecs.toLong(),
        skipSilence = skipSilence,
        volumeBoost = volumeBoost?.toCore(),
        newEpisodesAction = newEpisodesAction.toCore(),
        includeFilter = includeFilter,
        excludeFilter = excludeFilter,
        minDurationSecs = minDurationSecs?.toLong(),
    )

internal fun CorePodcastFeedSettings.toDomain(): PodcastFeedSettings =
    PodcastFeedSettings(
        autoDownloadEpisodes = autoDownloadEpisodes,
        customPlaybackSpeed = customPlaybackSpeed?.toFloat(),
        skipIntroSecs = skipIntroSecs.toInt(),
        skipEndingSecs = skipEndingSecs.toInt(),
        skipSilence = skipSilence,
        volumeBoost = volumeBoost?.toDomain(),
        newEpisodesAction = newEpisodesAction.toDomain(),
        includeFilter = includeFilter,
        excludeFilter = excludeFilter,
        minDurationSecs = minDurationSecs?.toInt(),
    )

fun PodcastFeedSettings.normalized(): PodcastFeedSettings =
    podcastSanitizeFeedSettings(toCore()).toDomain()

internal fun sanitizePodcastPlaybackSpeed(raw: Float?): Float? =
    roundPlaybackSpeedForFfi(raw)?.toFloat()

internal fun sanitizePodcastSkipSeconds(raw: Int): Int = raw.coerceIn(0, MAX_PODCAST_SKIP_SECONDS)

internal fun sanitizePodcastFilter(raw: String?): String {
    if (raw.isNullOrEmpty()) return ""
    val trimmed = raw.trim(::isRustUnicodeWhitespace)
    return if (
        trimmed.length <= MAX_PODCAST_FILTER_LENGTH ||
            trimmed.codePointCount(0, trimmed.length) <= MAX_PODCAST_FILTER_LENGTH
    ) {
        trimmed
    } else {
        trimmed.substring(0, trimmed.offsetByCodePoints(0, MAX_PODCAST_FILTER_LENGTH))
    }
}

internal fun sanitizePodcastMinDuration(raw: Int?): Int? =
    raw?.takeIf { it > 0 }?.coerceAtMost(MAX_PODCAST_MIN_DURATION_SECONDS)

private fun isRustUnicodeWhitespace(ch: Char): Boolean =
    when {
        ch == ' ' || ch in '\t'..'\r' -> true
        ch < '\u0085' -> false
        else -> ch in UNICODE_EXTRA_WHITESPACE
    }

val FeedItem.podcastSettings: PodcastFeedSettings
    get() =
        PodcastFeedSettings(
            autoDownloadEpisodes = autoDownloadEpisodes,
            customPlaybackSpeed = customPlaybackSpeed,
            skipIntroSecs = skipIntroSecs,
            skipEndingSecs = skipEndingSecs,
            skipSilence = skipSilence,
            volumeBoost = volumeBoost,
            newEpisodesAction = newEpisodesAction,
            includeFilter = includeFilter,
            excludeFilter = excludeFilter,
            minDurationSecs = minDurationSecs,
        )
