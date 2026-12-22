package com.grayvines.roche.playback

import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.local.AudioQueuePlacement
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.model.VolumeBoost
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class VolumeBoostDspAndEngineTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `DSP profiles have ordered bands, monotonic speech boost, rumble cut, and safe limiter`() {
        val light = resolveVolumeBoostDspProfile(VolumeBoost.LIGHT_BOOST)!!
        val medium = resolveVolumeBoostDspProfile(VolumeBoost.MEDIUM_BOOST)!!
        val heavy = resolveVolumeBoostDspProfile(VolumeBoost.HEAVY_BOOST)!!

        val expectedPreEqCutoffs = listOf(100f, 250f, 1_000f, 3_500f, 20_000f)
        val expectedMbcCutoffs = listOf(250f, 4_000f, 20_000f)

        for (profile in listOf(light, medium, heavy)) {
            assertEquals(DSP_CHANNEL_COUNT, profile.channelCount)
            assertEquals(DSP_PRE_EQ_BAND_COUNT, profile.preEqBands.size)
            assertEquals(DSP_MBC_BAND_COUNT, profile.mbcBands.size)
            assertEquals(expectedPreEqCutoffs, profile.preEqBands.map { it.cutoffHz })
            assertEquals(expectedMbcCutoffs, profile.mbcBands.map { it.cutoffHz })
            assertTrue(profile.preEqBands.zipWithNext().all { (a, b) -> a.cutoffHz < b.cutoffHz })
            assertTrue(profile.mbcBands.zipWithNext().all { (a, b) -> a.cutoffHz < b.cutoffHz })
            // Speech bands (1kHz, 3.5kHz) are boosted while sub-bass rumble (100Hz) is cut.
            assertTrue(profile.preEqBands[0].gainDb < 0f)
            assertTrue(profile.preEqBands[2].gainDb > 0f)
            assertTrue(profile.preEqBands[3].gainDb > profile.preEqBands[2].gainDb)
            assertTrue(profile.preEqBands[3].gainDb > profile.preEqBands[0].gainDb)
            assertEquals(0f, profile.preEqBands[4].gainDb)
            // Speech MBC band gets higher makeup gain than low-frequency rumble band.
            assertTrue(profile.mbcBands[1].postGainDb > profile.mbcBands[0].postGainDb)
            assertEquals(0f, profile.mbcBands[0].postGainDb)
            // Limiter prevents clipping at -1 dBFS.
            assertTrue(profile.limiter.inUse)
            assertTrue(profile.limiter.enabled)
            assertEquals(0, profile.limiter.linkGroup)
            assertEquals(1f, profile.limiter.attackMs)
            assertEquals(60f, profile.limiter.releaseMs)
            assertEquals(10f, profile.limiter.ratio)
            assertEquals(-1f, profile.limiter.thresholdDb)
            assertEquals(0f, profile.limiter.postGainDb)
        }

        // Strict monotonicity across Light -> Medium -> High boost.
        assertEquals(
            listOf(1f, 2f, 3f),
            listOf(light.inputGainDb, medium.inputGainDb, heavy.inputGainDb),
        )
        assertTrue(light.preEqBands[0].gainDb > medium.preEqBands[0].gainDb)
        assertTrue(medium.preEqBands[0].gainDb > heavy.preEqBands[0].gainDb)
        assertTrue(light.preEqBands[3].gainDb < medium.preEqBands[3].gainDb)
        assertTrue(medium.preEqBands[3].gainDb < heavy.preEqBands[3].gainDb)
        assertEquals(
            listOf(2.5f, 3.0f, 3.5f),
            listOf(light, medium, heavy).map { it.mbcBands[1].ratio },
        )
        assertEquals(
            listOf(-22f, -24f, -26f),
            listOf(light, medium, heavy).map { it.mbcBands[1].thresholdDb },
        )
        assertEquals(
            listOf(2.5f, 5.0f, 7.5f),
            listOf(light, medium, heavy).map { it.mbcBands[1].postGainDb },
        )
        assertEquals(
            listOf(1.0f, 2.0f, 3.0f),
            listOf(light, medium, heavy).map { it.mbcBands[2].postGainDb },
        )
    }

    @Test
    fun `audio plan and fallback LoudnessEnhancer millibel math match AntennaPod presets`() {
        assertNull(resolveVolumeBoostDspProfile(VolumeBoost.OFF))
        assertNull(resolveVolumeBoostDspProfile(VolumeBoost.LIGHT_REDUCTION))
        assertNull(resolveVolumeBoostDspProfile(VolumeBoost.HEAVY_REDUCTION))

        assertEquals(0, computeLoudnessEnhancerGainMb(VolumeBoost.OFF))
        assertEquals(0, computeLoudnessEnhancerGainMb(VolumeBoost.LIGHT_REDUCTION))
        assertEquals(0, computeLoudnessEnhancerGainMb(VolumeBoost.HEAVY_REDUCTION))
        assertEquals(408, computeLoudnessEnhancerGainMb(VolumeBoost.LIGHT_BOOST))
        assertEquals(760, computeLoudnessEnhancerGainMb(VolumeBoost.MEDIUM_BOOST))
        assertEquals(1_113, computeLoudnessEnhancerGainMb(VolumeBoost.HEAVY_BOOST))

        assertEquals(1.0f, resolveVolumeBoostAudioPlan(VolumeBoost.OFF).playerVolume)
        assertEquals(0.5f, resolveVolumeBoostAudioPlan(VolumeBoost.LIGHT_REDUCTION).playerVolume)
        assertEquals(0.2f, resolveVolumeBoostAudioPlan(VolumeBoost.HEAVY_REDUCTION).playerVolume)
        assertEquals(1.0f, resolveVolumeBoostAudioPlan(VolumeBoost.LIGHT_BOOST).playerVolume)
        assertEquals(1.0f, resolveVolumeBoostAudioPlan(VolumeBoost.MEDIUM_BOOST).playerVolume)
        assertEquals(1.0f, resolveVolumeBoostAudioPlan(VolumeBoost.HEAVY_BOOST).playerVolume)
    }

    @Test
    fun `VolumeBoostEngine manages DynamicsProcessing lifecycle across presets, reductions, and session changes`() {
        val volumes = ArrayList<Float>()
        val createdDp = ArrayList<FakeDynamicsProcessingHandle>()
        val createdLe = ArrayList<FakeLoudnessEnhancerHandle>()
        val engine =
            VolumeBoostEngine(
                setPlayerVolume = { volumes.add(it) },
                createDynamicsProcessing = { sessionId, profile ->
                    FakeDynamicsProcessingHandle(sessionId, profile).also(createdDp::add)
                },
                createLoudnessEnhancer = { sessionId ->
                    FakeLoudnessEnhancerHandle(sessionId).also(createdLe::add)
                },
            )

        // Invalid session IDs defer effect creation while still applying volume.
        engine.setVolumeBoost(VolumeBoost.HEAVY_BOOST)
        engine.onAudioSessionIdChanged(0)
        engine.onAudioSessionIdChanged(-1)
        assertTrue(createdDp.isEmpty())
        assertEquals(1.0f, volumes.last())

        // Valid session attaches DynamicsProcessing with HEAVY_BOOST profile.
        engine.onAudioSessionIdChanged(42)
        assertEquals(1, createdDp.size)
        val firstDp = createdDp.single()
        assertEquals(42, firstDp.sessionId)
        assertTrue(firstDp.enabled)
        assertEquals(3.0f, firstDp.latestProfile.inputGainDb)
        assertTrue(createdLe.isEmpty())

        // Live switch to LIGHT_BOOST updates existing handle in place.
        engine.setVolumeBoost(VolumeBoost.LIGHT_BOOST)
        assertEquals(1, createdDp.size)
        assertEquals(1.0f, firstDp.latestProfile.inputGainDb)
        assertTrue(firstDp.enabled)
        assertEquals(1.0f, volumes.last())

        // Reduction disables DynamicsProcessing and attenuates player volume.
        engine.setVolumeBoost(VolumeBoost.LIGHT_REDUCTION)
        assertFalse(firstDp.enabled)
        assertEquals(0.5f, volumes.last())

        engine.setVolumeBoost(VolumeBoost.HEAVY_REDUCTION)
        assertFalse(firstDp.enabled)
        assertEquals(0.2f, volumes.last())

        engine.setVolumeBoost(VolumeBoost.OFF)
        assertFalse(firstDp.enabled)
        assertEquals(1.0f, volumes.last())

        // Re-enabling boost restores DynamicsProcessing and 1.0f volume.
        engine.setVolumeBoost(VolumeBoost.MEDIUM_BOOST)
        assertTrue(firstDp.enabled)
        assertEquals(2.0f, firstDp.latestProfile.inputGainDb)
        assertEquals(1.0f, volumes.last())

        // Changing audio session releases old effect and attaches new effect to session 99.
        engine.onAudioSessionIdChanged(99)
        assertTrue(firstDp.released)
        assertEquals(2, createdDp.size)
        val secondDp = createdDp[1]
        assertEquals(99, secondDp.sessionId)
        assertTrue(secondDp.enabled)
        assertFalse(secondDp.released)

        engine.release()
        assertTrue(secondDp.released)
    }

    @Test
    fun `VolumeBoostEngine falls back to LoudnessEnhancer when DynamicsProcessing fails and never throws`() {
        val volumes = ArrayList<Float>()
        var failDynamics = true
        var failLoudness = false
        var dpAttempts = 0
        val createdLe = ArrayList<FakeLoudnessEnhancerHandle>()
        val engine =
            VolumeBoostEngine(
                setPlayerVolume = { volumes.add(it) },
                createDynamicsProcessing = { sessionId, profile ->
                    dpAttempts++
                    if (failDynamics) error("HAL rejected DynamicsProcessing")
                    FakeDynamicsProcessingHandle(sessionId, profile)
                },
                createLoudnessEnhancer = { sessionId ->
                    if (failLoudness) error("HAL rejected LoudnessEnhancer")
                    FakeLoudnessEnhancerHandle(sessionId).also(createdLe::add)
                },
            )

        engine.setVolumeBoost(VolumeBoost.HEAVY_BOOST)
        engine.onAudioSessionIdChanged(7)
        assertEquals(1, dpAttempts)
        assertEquals(1, createdLe.size)
        val le = createdLe.single()
        assertEquals(7, le.sessionId)
        assertEquals(1_113, le.targetGainMb)
        assertTrue(le.enabled)

        // Subsequent preset changes on the same session reuse LoudnessEnhancer without retrying
        // broken DP.
        engine.setVolumeBoost(VolumeBoost.LIGHT_BOOST)
        assertEquals(1, dpAttempts)
        assertEquals(408, le.targetGainMb)
        assertTrue(le.enabled)

        // Switching to OFF disables LoudnessEnhancer and zeroes gain.
        engine.setVolumeBoost(VolumeBoost.OFF)
        assertFalse(le.enabled)
        assertEquals(0, le.targetGainMb)
        assertEquals(1.0f, volumes.last())

        // New audio session retries DynamicsProcessing cleanly if HAL recovers.
        failDynamics = false
        engine.setVolumeBoost(VolumeBoost.MEDIUM_BOOST)
        engine.onAudioSessionIdChanged(8)
        assertTrue(le.released)
        assertEquals(2, dpAttempts)

        // If BOTH effects throw on a third session, engine degrades safely without crashing.
        failDynamics = true
        failLoudness = true
        engine.onAudioSessionIdChanged(9)
        assertEquals(1.0f, volumes.last())
        engine.release()
    }

    @Test
    fun `VolumeBoostEngine falls back to LoudnessEnhancer when DynamicsProcessing setEnabled returns false`() {
        val createdDp = ArrayList<FakeDynamicsProcessingHandle>()
        val createdLe = ArrayList<FakeLoudnessEnhancerHandle>()
        val engine =
            VolumeBoostEngine(
                setPlayerVolume = {},
                createDynamicsProcessing = { sessionId, profile ->
                    FakeDynamicsProcessingHandle(sessionId, profile, failEnable = true)
                        .also(createdDp::add)
                },
                createLoudnessEnhancer = { sessionId ->
                    FakeLoudnessEnhancerHandle(sessionId).also(createdLe::add)
                },
            )

        engine.setVolumeBoost(VolumeBoost.MEDIUM_BOOST)
        engine.onAudioSessionIdChanged(55)
        assertEquals(1, createdDp.size)
        assertTrue(createdDp.single().released)
        assertEquals(1, createdLe.size)
        assertEquals(760, createdLe.single().targetGainMb)
        assertTrue(createdLe.single().enabled)
        engine.release()
    }

    @Test
    fun `resolveEffectiveVolumeBoost and orchestrator default to HEAVY_BOOST and apply live overrides`() =
        runTest {
            assertEquals(
                VolumeBoost.HEAVY_BOOST,
                resolveEffectiveVolumeBoost(null, VolumeBoost.HEAVY_BOOST),
            )
            assertEquals(
                VolumeBoost.OFF,
                resolveEffectiveVolumeBoost(VolumeBoost.OFF, VolumeBoost.HEAVY_BOOST),
            )

            val env = TestRocheEnv(tempDir, "volume_boost_orch.preferences_pb")
            try {
                val dao = env.database.dao()
                dao.upsertFeed(
                    FeedRow(
                        id = "pod-default",
                        title = "Default Pod",
                        url = "https://default.example.com/feed.xml",
                        feedType = "podcast",
                    ),
                    markDirty = false,
                )
                dao.upsertItem(buildAudioRow("ep-default", "pod-default"), markDirty = false)
                env.repository.audioQueue.enqueue("ep-default", AudioQueuePlacement.END)

                val backend = RecordingVolumeBoostBackend()
                val orchestrator = PodcastPlaybackOrchestrator(env.repository, env.settings)
                val controller = PodcastPlayerController(scope = backgroundScope, backend = backend)

                // Defaults to global HEAVY_BOOST when feed has no per-podcast override.
                assertTrue(orchestrator.playAudioEntry(controller, "ep-default"))
                assertEquals(VolumeBoost.HEAVY_BOOST, controller.state.value.volumeBoost)
                assertEquals(VolumeBoost.HEAVY_BOOST, controller.state.value.globalVolumeBoost)
                assertEquals(VolumeBoost.HEAVY_BOOST, backend.lastLoaded?.volumeBoost)

                // Per-podcast override updates active playback immediately.
                orchestrator.syncActiveFeedPlaybackSettings(
                    controller,
                    "pod-default",
                    PodcastFeedSettings(volumeBoost = VolumeBoost.LIGHT_REDUCTION),
                )
                assertEquals(VolumeBoost.LIGHT_REDUCTION, controller.state.value.volumeBoost)
                assertEquals(VolumeBoost.LIGHT_REDUCTION, backend.appliedVolumeBoost)

                // Clearing override back to Default (null) follows global default setting.
                env.settings.update { it.copy(defaultVolumeBoost = VolumeBoost.MEDIUM_BOOST) }
                orchestrator.syncActiveFeedPlaybackSettings(
                    controller,
                    "pod-default",
                    PodcastFeedSettings(volumeBoost = null),
                )
                assertEquals(VolumeBoost.MEDIUM_BOOST, controller.state.value.globalVolumeBoost)
                assertEquals(VolumeBoost.MEDIUM_BOOST, controller.state.value.volumeBoost)
                assertEquals(VolumeBoost.MEDIUM_BOOST, backend.appliedVolumeBoost)
                assertNotNull(backend.lastLoaded)

                controller.releaseController()
            } finally {
                env.close()
            }
        }

    private fun buildAudioRow(id: String, feedId: String): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = "Default Pod",
            title = "Episode $id",
            url = "https://default.example.com/$id",
            author = "Host",
            summary = "Summary",
            contentText = null,
            contentHtml = null,
            contentType = "audio",
            status = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-12-01T00:00:00Z",
            createdAt = "2026-12-01T00:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = "10:00",
            audioUrl = "https://cdn.example.com/$id.mp3",
            inboxState = "unread",
            entryKind = "podcast_episode",
        )
}

private class FakeDynamicsProcessingHandle(
    val sessionId: Int,
    initialProfile: VolumeBoostDspProfile,
    private val failEnable: Boolean = false,
) : DynamicsProcessingHandle {
    var latestProfile: VolumeBoostDspProfile = initialProfile
    var enabled: Boolean = false
    var released: Boolean = false

    override fun applyProfile(profile: VolumeBoostDspProfile): Boolean {
        latestProfile = profile
        return true
    }

    override fun setEnabled(enabled: Boolean): Boolean {
        if (enabled && failEnable) return false
        this.enabled = enabled
        return true
    }

    override fun release() {
        released = true
        enabled = false
    }
}

private class FakeLoudnessEnhancerHandle(val sessionId: Int) : LoudnessEnhancerHandle {
    var targetGainMb: Int = 0
    var enabled: Boolean = false
    var released: Boolean = false

    override fun applyTargetGainMb(gainMb: Int): Boolean {
        targetGainMb = gainMb
        return true
    }

    override fun setEnabled(enabled: Boolean): Boolean {
        this.enabled = enabled
        return true
    }

    override fun release() {
        released = true
        enabled = false
    }
}

private class RecordingVolumeBoostBackend : AudioPlayerBackend {
    var lastLoaded: AudioLoadRequest? = null
    var appliedVolumeBoost: VolumeBoost = VolumeBoost.DEFAULT_FOR_PODCAST
    private var playing: Boolean = false

    override fun loadAndPlay(request: AudioLoadRequest) {
        lastLoaded = request
        appliedVolumeBoost = request.volumeBoost
        playing = request.playWhenReady
    }

    override fun play() {
        playing = true
    }

    override fun pause() {
        playing = false
    }

    override fun seekTo(positionMs: Long) = Unit

    override fun setSpeed(speed: Float) = Unit

    override fun setVolumeBoost(boost: VolumeBoost) {
        appliedVolumeBoost = boost
    }

    override fun currentPositionMs(): Long = 0L

    override fun durationMs(): Long = 600_000L

    override fun isPlaying(): Boolean = playing

    override fun release() {
        playing = false
    }
}
