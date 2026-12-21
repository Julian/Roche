package com.grayvines.roche.playback

import com.grayvines.roche.model.VolumeBoost
import kotlin.math.log10
import kotlin.math.roundToInt

internal const val DSP_CHANNEL_COUNT = 2
internal const val DSP_PRE_EQ_BAND_COUNT = 5
internal const val DSP_MBC_BAND_COUNT = 3
internal const val DSP_POST_EQ_BAND_COUNT = 0

private const val FULL_PLAYER_VOLUME = 1.0f
private const val MILLIBELS_PER_DECADE = 2_000.0

private const val PRE_EQ_CUTOFF_SUB_HZ = 100f
private const val PRE_EQ_CUTOFF_LOW_HZ = 250f
private const val PRE_EQ_CUTOFF_MID_HZ = 1_000f
private const val PRE_EQ_CUTOFF_PRESENCE_HZ = 3_500f
private const val PRE_EQ_CUTOFF_AIR_HZ = 20_000f

private const val PRE_EQ_LIGHT_SUB_DB = -2.0f
private const val PRE_EQ_LIGHT_LOW_DB = -0.5f
private const val PRE_EQ_LIGHT_MID_DB = 0.8f
private const val PRE_EQ_LIGHT_PRESENCE_DB = 1.5f
private const val PRE_EQ_MEDIUM_SUB_DB = -3.0f
private const val PRE_EQ_MEDIUM_LOW_DB = -1.0f
private const val PRE_EQ_MEDIUM_MID_DB = 1.5f
private const val PRE_EQ_MEDIUM_PRESENCE_DB = 2.5f
private const val PRE_EQ_HEAVY_SUB_DB = -4.0f
private const val PRE_EQ_HEAVY_LOW_DB = -1.5f
private const val PRE_EQ_HEAVY_MID_DB = 2.0f
private const val PRE_EQ_HEAVY_PRESENCE_DB = 3.5f
private const val ZERO_GAIN_DB = 0.0f

private const val MBC_CUTOFF_LOW_HZ = 250f
private const val MBC_CUTOFF_SPEECH_HZ = 4_000f
private const val MBC_CUTOFF_HIGH_HZ = 20_000f

private const val MBC_KNEE_WIDTH_DB = 6.0f
private const val MBC_NOISE_GATE_THRESHOLD_DB = -65.0f
private const val MBC_EXPANDER_RATIO = 1.0f
private const val MBC_LOW_RATIO = 2.0f
private const val MBC_LOW_THRESHOLD_DB = -22.0f
private const val MBC_LOW_ATTACK_MS = 15.0f
private const val MBC_LOW_RELEASE_MS = 150.0f

private const val MBC_SPEECH_ATTACK_MS = 10.0f
private const val MBC_SPEECH_RELEASE_MS = 120.0f
private const val MBC_SPEECH_LIGHT_RATIO = 2.5f
private const val MBC_SPEECH_LIGHT_THRESHOLD_DB = -22.0f
private const val MBC_SPEECH_LIGHT_POST_GAIN_DB = 2.5f
private const val MBC_SPEECH_MEDIUM_RATIO = 3.0f
private const val MBC_SPEECH_MEDIUM_THRESHOLD_DB = -24.0f
private const val MBC_SPEECH_MEDIUM_POST_GAIN_DB = 5.0f
private const val MBC_SPEECH_HEAVY_RATIO = 3.5f
private const val MBC_SPEECH_HEAVY_THRESHOLD_DB = -26.0f
private const val MBC_SPEECH_HEAVY_POST_GAIN_DB = 7.5f

private const val MBC_HIGH_RATIO = 2.5f
private const val MBC_HIGH_THRESHOLD_DB = -22.0f
private const val MBC_HIGH_ATTACK_MS = 8.0f
private const val MBC_HIGH_RELEASE_MS = 100.0f
private const val MBC_HIGH_LIGHT_POST_GAIN_DB = 1.0f
private const val MBC_HIGH_MEDIUM_POST_GAIN_DB = 2.0f
private const val MBC_HIGH_HEAVY_POST_GAIN_DB = 3.0f

private const val INPUT_GAIN_LIGHT_DB = 1.0f
private const val INPUT_GAIN_MEDIUM_DB = 2.0f
private const val INPUT_GAIN_HEAVY_DB = 3.0f

private const val LIMITER_LINK_GROUP = 0
private const val LIMITER_ATTACK_MS = 1.0f
private const val LIMITER_RELEASE_MS = 60.0f
private const val LIMITER_RATIO = 10.0f
private const val LIMITER_THRESHOLD_DB = -1.0f

internal data class PreEqBandSpec(
    val cutoffHz: Float,
    val gainDb: Float,
    val enabled: Boolean = true,
)

internal data class MbcBandSpec(
    val cutoffHz: Float,
    val attackMs: Float,
    val releaseMs: Float,
    val ratio: Float,
    val thresholdDb: Float,
    val kneeWidthDb: Float,
    val noiseGateThresholdDb: Float,
    val expanderRatio: Float,
    val preGainDb: Float,
    val postGainDb: Float,
    val enabled: Boolean = true,
)

internal data class LimiterSpec(
    val inUse: Boolean = true,
    val enabled: Boolean = true,
    val linkGroup: Int = LIMITER_LINK_GROUP,
    val attackMs: Float = LIMITER_ATTACK_MS,
    val releaseMs: Float = LIMITER_RELEASE_MS,
    val ratio: Float = LIMITER_RATIO,
    val thresholdDb: Float = LIMITER_THRESHOLD_DB,
    val postGainDb: Float = ZERO_GAIN_DB,
)

internal data class VolumeBoostDspProfile(
    val channelCount: Int = DSP_CHANNEL_COUNT,
    val inputGainDb: Float,
    val preEqBands: List<PreEqBandSpec>,
    val mbcBands: List<MbcBandSpec>,
    val limiter: LimiterSpec = LimiterSpec(),
)

internal data class VolumeBoostAudioPlan(
    val boost: VolumeBoost,
    val playerVolume: Float,
    val dspProfile: VolumeBoostDspProfile?,
    val fallbackLoudnessGainMb: Int,
)

internal fun computeLoudnessEnhancerGainMb(boost: VolumeBoost): Int =
    if (boost.isBoost) {
        (log10(boost.adaptionFactor.toDouble()) * MILLIBELS_PER_DECADE).roundToInt()
    } else {
        0
    }

internal fun resolveVolumeBoostDspProfile(boost: VolumeBoost): VolumeBoostDspProfile? =
    when (boost) {
        VolumeBoost.LIGHT_BOOST ->
            buildBoostDspProfile(
                inputGainDb = INPUT_GAIN_LIGHT_DB,
                preEqBands =
                    buildPreEqBands(
                        subDb = PRE_EQ_LIGHT_SUB_DB,
                        lowDb = PRE_EQ_LIGHT_LOW_DB,
                        midDb = PRE_EQ_LIGHT_MID_DB,
                        presenceDb = PRE_EQ_LIGHT_PRESENCE_DB,
                    ),
                speechRatio = MBC_SPEECH_LIGHT_RATIO,
                speechThresholdDb = MBC_SPEECH_LIGHT_THRESHOLD_DB,
                speechPostGainDb = MBC_SPEECH_LIGHT_POST_GAIN_DB,
                highPostGainDb = MBC_HIGH_LIGHT_POST_GAIN_DB,
            )
        VolumeBoost.MEDIUM_BOOST ->
            buildBoostDspProfile(
                inputGainDb = INPUT_GAIN_MEDIUM_DB,
                preEqBands =
                    buildPreEqBands(
                        subDb = PRE_EQ_MEDIUM_SUB_DB,
                        lowDb = PRE_EQ_MEDIUM_LOW_DB,
                        midDb = PRE_EQ_MEDIUM_MID_DB,
                        presenceDb = PRE_EQ_MEDIUM_PRESENCE_DB,
                    ),
                speechRatio = MBC_SPEECH_MEDIUM_RATIO,
                speechThresholdDb = MBC_SPEECH_MEDIUM_THRESHOLD_DB,
                speechPostGainDb = MBC_SPEECH_MEDIUM_POST_GAIN_DB,
                highPostGainDb = MBC_HIGH_MEDIUM_POST_GAIN_DB,
            )
        VolumeBoost.HEAVY_BOOST ->
            buildBoostDspProfile(
                inputGainDb = INPUT_GAIN_HEAVY_DB,
                preEqBands =
                    buildPreEqBands(
                        subDb = PRE_EQ_HEAVY_SUB_DB,
                        lowDb = PRE_EQ_HEAVY_LOW_DB,
                        midDb = PRE_EQ_HEAVY_MID_DB,
                        presenceDb = PRE_EQ_HEAVY_PRESENCE_DB,
                    ),
                speechRatio = MBC_SPEECH_HEAVY_RATIO,
                speechThresholdDb = MBC_SPEECH_HEAVY_THRESHOLD_DB,
                speechPostGainDb = MBC_SPEECH_HEAVY_POST_GAIN_DB,
                highPostGainDb = MBC_HIGH_HEAVY_POST_GAIN_DB,
            )
        VolumeBoost.OFF,
        VolumeBoost.LIGHT_REDUCTION,
        VolumeBoost.HEAVY_REDUCTION -> null
    }

internal fun resolveVolumeBoostAudioPlan(boost: VolumeBoost): VolumeBoostAudioPlan {
    val profile = resolveVolumeBoostDspProfile(boost)
    return VolumeBoostAudioPlan(
        boost = boost,
        playerVolume = if (boost.isBoost) FULL_PLAYER_VOLUME else boost.adaptionFactor,
        dspProfile = profile,
        fallbackLoudnessGainMb = computeLoudnessEnhancerGainMb(boost),
    )
}

private fun buildPreEqBands(
    subDb: Float,
    lowDb: Float,
    midDb: Float,
    presenceDb: Float,
): List<PreEqBandSpec> =
    listOf(
        PreEqBandSpec(cutoffHz = PRE_EQ_CUTOFF_SUB_HZ, gainDb = subDb),
        PreEqBandSpec(cutoffHz = PRE_EQ_CUTOFF_LOW_HZ, gainDb = lowDb),
        PreEqBandSpec(cutoffHz = PRE_EQ_CUTOFF_MID_HZ, gainDb = midDb),
        PreEqBandSpec(cutoffHz = PRE_EQ_CUTOFF_PRESENCE_HZ, gainDb = presenceDb),
        PreEqBandSpec(cutoffHz = PRE_EQ_CUTOFF_AIR_HZ, gainDb = ZERO_GAIN_DB),
    )

private fun buildBoostDspProfile(
    inputGainDb: Float,
    preEqBands: List<PreEqBandSpec>,
    speechRatio: Float,
    speechThresholdDb: Float,
    speechPostGainDb: Float,
    highPostGainDb: Float,
): VolumeBoostDspProfile =
    VolumeBoostDspProfile(
        channelCount = DSP_CHANNEL_COUNT,
        inputGainDb = inputGainDb,
        preEqBands = preEqBands,
        mbcBands =
            listOf(
                MbcBandSpec(
                    cutoffHz = MBC_CUTOFF_LOW_HZ,
                    attackMs = MBC_LOW_ATTACK_MS,
                    releaseMs = MBC_LOW_RELEASE_MS,
                    ratio = MBC_LOW_RATIO,
                    thresholdDb = MBC_LOW_THRESHOLD_DB,
                    kneeWidthDb = MBC_KNEE_WIDTH_DB,
                    noiseGateThresholdDb = MBC_NOISE_GATE_THRESHOLD_DB,
                    expanderRatio = MBC_EXPANDER_RATIO,
                    preGainDb = ZERO_GAIN_DB,
                    postGainDb = ZERO_GAIN_DB,
                ),
                MbcBandSpec(
                    cutoffHz = MBC_CUTOFF_SPEECH_HZ,
                    attackMs = MBC_SPEECH_ATTACK_MS,
                    releaseMs = MBC_SPEECH_RELEASE_MS,
                    ratio = speechRatio,
                    thresholdDb = speechThresholdDb,
                    kneeWidthDb = MBC_KNEE_WIDTH_DB,
                    noiseGateThresholdDb = MBC_NOISE_GATE_THRESHOLD_DB,
                    expanderRatio = MBC_EXPANDER_RATIO,
                    preGainDb = ZERO_GAIN_DB,
                    postGainDb = speechPostGainDb,
                ),
                MbcBandSpec(
                    cutoffHz = MBC_CUTOFF_HIGH_HZ,
                    attackMs = MBC_HIGH_ATTACK_MS,
                    releaseMs = MBC_HIGH_RELEASE_MS,
                    ratio = MBC_HIGH_RATIO,
                    thresholdDb = MBC_HIGH_THRESHOLD_DB,
                    kneeWidthDb = MBC_KNEE_WIDTH_DB,
                    noiseGateThresholdDb = MBC_NOISE_GATE_THRESHOLD_DB,
                    expanderRatio = MBC_EXPANDER_RATIO,
                    preGainDb = ZERO_GAIN_DB,
                    postGainDb = highPostGainDb,
                ),
            ),
        limiter = LimiterSpec(),
    )
