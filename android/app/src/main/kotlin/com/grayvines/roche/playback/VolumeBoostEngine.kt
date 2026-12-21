package com.grayvines.roche.playback

import android.media.AudioManager
import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.LoudnessEnhancer
import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.model.VolumeBoost

private const val VOLUME_BOOST_LOG_TAG = "VolumeBoostEngine"
private const val AUDIO_EFFECT_PRIORITY = 0

internal interface DynamicsProcessingHandle {
    fun applyProfile(profile: VolumeBoostDspProfile): Boolean

    fun setEnabled(enabled: Boolean): Boolean

    fun release()
}

internal interface LoudnessEnhancerHandle {
    fun applyTargetGainMb(gainMb: Int): Boolean

    fun setEnabled(enabled: Boolean): Boolean

    fun release()
}

internal fun isValidAudioSessionId(audioSessionId: Int): Boolean =
    audioSessionId > 0 && audioSessionId != AudioManager.AUDIO_SESSION_ID_GENERATE

internal class VolumeBoostEngine(
    private val setPlayerVolume: (Float) -> Unit,
    private val createDynamicsProcessing: (Int, VolumeBoostDspProfile) -> DynamicsProcessingHandle =
        ::createAndroidDynamicsProcessingHandle,
    private val createLoudnessEnhancer: (Int) -> LoudnessEnhancerHandle =
        ::createAndroidLoudnessEnhancerHandle,
) {
    private var currentBoost: VolumeBoost = VolumeBoost.DEFAULT_FOR_PODCAST
    private var activeAudioSessionId: Int = AudioManager.AUDIO_SESSION_ID_GENERATE
    private var dynamicsProcessing: DynamicsProcessingHandle? = null
    private var dynamicsFailedForSession: Boolean = false
    private var loudnessEnhancer: LoudnessEnhancerHandle? = null

    fun setVolumeBoost(boost: VolumeBoost) {
        currentBoost = boost
        applyCurrentState()
    }

    fun onAudioSessionIdChanged(audioSessionId: Int) {
        if (audioSessionId == activeAudioSessionId) return
        releaseEffects()
        dynamicsFailedForSession = false
        activeAudioSessionId = audioSessionId
        applyCurrentState()
    }

    fun release() {
        releaseEffects()
        dynamicsFailedForSession = false
        activeAudioSessionId = AudioManager.AUDIO_SESSION_ID_GENERATE
    }

    private fun applyCurrentState() {
        val plan = resolveVolumeBoostAudioPlan(currentBoost)
        runCatching { setPlayerVolume(plan.playerVolume) }
            .onFailure { RocheLog.warn(VOLUME_BOOST_LOG_TAG, "Failed to set player volume", it) }
        val profile = plan.dspProfile
        when {
            profile == null -> disableEffects()
            !isValidAudioSessionId(activeAudioSessionId) -> Unit
            !dynamicsFailedForSession && applyDynamicsProcessing(activeAudioSessionId, profile) ->
                disableOrReleaseLoudnessEnhancer()
            else -> applyLoudnessEnhancerFallback(activeAudioSessionId, plan.fallbackLoudnessGainMb)
        }
    }

    private fun applyDynamicsProcessing(
        audioSessionId: Int,
        profile: VolumeBoostDspProfile,
    ): Boolean {
        val handle =
            dynamicsProcessing
                ?: runCatching { createDynamicsProcessing(audioSessionId, profile) }
                    .onFailure {
                        RocheLog.warn(
                            VOLUME_BOOST_LOG_TAG,
                            "DynamicsProcessing unavailable on session $audioSessionId",
                            it,
                        )
                    }
                    .getOrNull()
        if (handle == null) {
            dynamicsFailedForSession = true
            return false
        }
        val wasExisting = dynamicsProcessing != null
        dynamicsProcessing = handle
        val applied =
            runCatching {
                    (!wasExisting || handle.applyProfile(profile)) && handle.setEnabled(true)
                }
                .onFailure {
                    RocheLog.warn(
                        VOLUME_BOOST_LOG_TAG,
                        "DynamicsProcessing update failed; falling back to LoudnessEnhancer",
                        it,
                    )
                }
                .getOrDefault(false)
        if (!applied) {
            dynamicsFailedForSession = true
            releaseDynamicsProcessing()
        }
        return applied
    }

    private fun applyLoudnessEnhancerFallback(audioSessionId: Int, targetGainMb: Int) {
        val handle =
            loudnessEnhancer
                ?: runCatching { createLoudnessEnhancer(audioSessionId) }
                    .onFailure {
                        RocheLog.warn(
                            VOLUME_BOOST_LOG_TAG,
                            "LoudnessEnhancer unavailable on session $audioSessionId",
                            it,
                        )
                    }
                    .getOrNull()
                ?: return
        loudnessEnhancer = handle
        val applied =
            runCatching { handle.applyTargetGainMb(targetGainMb) && handle.setEnabled(true) }
                .onFailure {
                    RocheLog.warn(
                        VOLUME_BOOST_LOG_TAG,
                        "Failed to configure LoudnessEnhancer fallback",
                        it,
                    )
                }
                .getOrDefault(false)
        if (!applied) {
            releaseLoudnessEnhancer()
        }
    }

    private fun disableEffects() {
        disableOrReleaseDynamicsProcessing()
        disableOrReleaseLoudnessEnhancer()
    }

    private fun disableOrReleaseDynamicsProcessing() {
        val handle = dynamicsProcessing ?: return
        val disabled =
            runCatching { handle.setEnabled(false) }
                .onFailure {
                    RocheLog.warn(VOLUME_BOOST_LOG_TAG, "Failed to disable DynamicsProcessing", it)
                }
                .getOrDefault(false)
        if (!disabled) {
            releaseDynamicsProcessing()
        }
    }

    private fun disableOrReleaseLoudnessEnhancer() {
        val handle = loudnessEnhancer ?: return
        val disabled =
            runCatching { handle.applyTargetGainMb(0) && handle.setEnabled(false) }
                .onFailure {
                    RocheLog.warn(VOLUME_BOOST_LOG_TAG, "Failed to disable LoudnessEnhancer", it)
                }
                .getOrDefault(false)
        if (!disabled) {
            releaseLoudnessEnhancer()
        }
    }

    private fun releaseEffects() {
        releaseDynamicsProcessing()
        releaseLoudnessEnhancer()
    }

    private fun releaseDynamicsProcessing() {
        val handle = dynamicsProcessing ?: return
        dynamicsProcessing = null
        runCatching { handle.release() }
            .onFailure {
                RocheLog.warn(VOLUME_BOOST_LOG_TAG, "Failed to release DynamicsProcessing", it)
            }
    }

    private fun releaseLoudnessEnhancer() {
        val handle = loudnessEnhancer ?: return
        loudnessEnhancer = null
        runCatching { handle.release() }
            .onFailure {
                RocheLog.warn(VOLUME_BOOST_LOG_TAG, "Failed to release LoudnessEnhancer", it)
            }
    }
}

private fun createAndroidDynamicsProcessingHandle(
    audioSessionId: Int,
    profile: VolumeBoostDspProfile,
): DynamicsProcessingHandle {
    val config = buildDynamicsProcessingConfig(profile)
    val effect = DynamicsProcessing(AUDIO_EFFECT_PRIORITY, audioSessionId, config)
    return AndroidDynamicsProcessingHandle(effect)
}

private fun buildDynamicsProcessingConfig(
    profile: VolumeBoostDspProfile
): DynamicsProcessing.Config =
    DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
            profile.channelCount,
            /* preEqInUse = */ true,
            DSP_PRE_EQ_BAND_COUNT,
            /* mbcInUse = */ true,
            DSP_MBC_BAND_COUNT,
            /* postEqInUse = */ false,
            DSP_POST_EQ_BAND_COUNT,
            /* limiterInUse = */ profile.limiter.inUse,
        )
        .setInputGainAllChannelsTo(profile.inputGainDb)
        .setPreEqAllChannelsTo(buildDynamicsPreEq(profile.preEqBands))
        .setMbcAllChannelsTo(buildDynamicsMbc(profile.mbcBands))
        .setLimiterAllChannelsTo(buildDynamicsLimiter(profile.limiter))
        .build()

private fun buildDynamicsPreEq(bands: List<PreEqBandSpec>): DynamicsProcessing.Eq {
    val eq = DynamicsProcessing.Eq(/* inUse = */ true, /* enabled = */ true, bands.size)
    bands.forEachIndexed { index, band ->
        eq.setBand(index, DynamicsProcessing.EqBand(band.enabled, band.cutoffHz, band.gainDb))
    }
    return eq
}

private fun buildDynamicsMbc(bands: List<MbcBandSpec>): DynamicsProcessing.Mbc {
    val mbc = DynamicsProcessing.Mbc(/* inUse = */ true, /* enabled = */ true, bands.size)
    bands.forEachIndexed { index, band ->
        mbc.setBand(
            index,
            DynamicsProcessing.MbcBand(
                band.enabled,
                band.cutoffHz,
                band.attackMs,
                band.releaseMs,
                band.ratio,
                band.thresholdDb,
                band.kneeWidthDb,
                band.noiseGateThresholdDb,
                band.expanderRatio,
                band.preGainDb,
                band.postGainDb,
            ),
        )
    }
    return mbc
}

private fun buildDynamicsLimiter(limiter: LimiterSpec): DynamicsProcessing.Limiter =
    DynamicsProcessing.Limiter(
        limiter.inUse,
        limiter.enabled,
        limiter.linkGroup,
        limiter.attackMs,
        limiter.releaseMs,
        limiter.ratio,
        limiter.thresholdDb,
        limiter.postGainDb,
    )

private class AndroidDynamicsProcessingHandle(
    private val effect: DynamicsProcessing,
) : DynamicsProcessingHandle {
    override fun applyProfile(profile: VolumeBoostDspProfile): Boolean {
        effect.setInputGainAllChannelsTo(profile.inputGainDb)
        effect.setPreEqAllChannelsTo(buildDynamicsPreEq(profile.preEqBands))
        effect.setMbcAllChannelsTo(buildDynamicsMbc(profile.mbcBands))
        effect.setLimiterAllChannelsTo(buildDynamicsLimiter(profile.limiter))
        return true
    }

    override fun setEnabled(enabled: Boolean): Boolean =
        effect.setEnabled(enabled) == AudioEffect.SUCCESS

    override fun release() {
        effect.release()
    }
}

private fun createAndroidLoudnessEnhancerHandle(audioSessionId: Int): LoudnessEnhancerHandle =
    AndroidLoudnessEnhancerHandle(LoudnessEnhancer(audioSessionId))

private class AndroidLoudnessEnhancerHandle(
    private val effect: LoudnessEnhancer,
) : LoudnessEnhancerHandle {
    override fun applyTargetGainMb(gainMb: Int): Boolean {
        effect.setTargetGain(gainMb)
        return true
    }

    override fun setEnabled(enabled: Boolean): Boolean =
        effect.setEnabled(enabled) == AudioEffect.SUCCESS

    override fun release() {
        effect.release()
    }
}
