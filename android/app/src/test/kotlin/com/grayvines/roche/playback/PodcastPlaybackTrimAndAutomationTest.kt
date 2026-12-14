package com.grayvines.roche.playback

import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.local.AudioQueuePlacement
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.ui.components.reconcilePendingTextEmit
import com.grayvines.roche.ui.player.computeOneTapTrimPreview
import com.grayvines.roche.ui.player.formatTrimSecondsLabel
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PodcastPlaybackTrimAndAutomationTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `skipIntroSecs applies on fresh start respects safety clamp defers onPrepared and never retriggers`() =
        runTest {
            val backend = FakeTrimAudioBackend()
            val controller = PodcastPlayerController(scope = backgroundScope, backend = backend)

            // 1. Fresh start with known duration skips intro immediately
            val fresh = sampleEpisode("ep-1", duration = "10:00", readProgress = 0.0)
            controller.playEntry(
                fresh,
                "https://cdn.example.com/1.mp3",
                1.0f,
                false,
                skipIntroSecs = 45,
            )
            assertEquals(45_000L, controller.state.value.positionMs)
            assertEquals(45_000L, backend.lastLoaded?.initialPositionMs)

            // Manual seek to 0:00 never re-triggers skip intro
            controller.seekToMs(0L)
            assertEquals(0L, controller.state.value.positionMs)
            assertEquals(0L, backend.currentPositionMs())

            // 2. Resumed progress (>= 0.01) does NOT apply skipIntroSecs
            val resumed = sampleEpisode("ep-2", duration = "10:00", readProgress = 0.25)
            controller.playEntry(
                resumed,
                "https://cdn.example.com/2.mp3",
                1.0f,
                false,
                skipIntroSecs = 45,
            )
            assertEquals(150_000L, controller.state.value.positionMs)

            // 3. Short trailer safety guard (30s ep, 28s intro -> <5s left -> starts at 0)
            val trailer = sampleEpisode("ep-3", duration = "0:30", readProgress = 0.0)
            controller.playEntry(
                trailer,
                "https://cdn.example.com/3.mp3",
                1.0f,
                false,
                skipIntroSecs = 28,
            )
            assertEquals(0L, controller.state.value.positionMs)

            // 4. Unknown duration defers skipIntro until handleBackendPrepared
            val unknownDur = sampleEpisode("ep-4", duration = null, readProgress = 0.0)
            controller.playEntry(
                unknownDur,
                "https://cdn.example.com/4.mp3",
                1.0f,
                false,
                skipIntroSecs = 30,
            )
            assertEquals(0L, controller.state.value.positionMs)
            controller.handleBackendPrepared("ep-4", 600_000L)
            assertEquals(30_000L, controller.state.value.positionMs)
            assertEquals(30_000L, backend.lastSeekMs)
            controller.cancelAutoTickerForTest()
            controller.releaseController()
        }

    @Test
    fun `skipEndingSecs completes early bypasses on manual scrub into outro and guards short trailers`() =
        runTest {
            val backend = FakeTrimAudioBackend()
            val completedIds = ArrayList<String>()
            val messages = ArrayList<String>()
            val controller =
                PodcastPlayerController(
                    scope = backgroundScope,
                    backend = backend,
                    onEpisodeCompleted = { _, id -> completedIds.add(id) },
                    onPlaybackError = { messages.add(it) },
                )

            // Episode 10:00 (600s), skipEnding = 30s -> threshold 570s
            val ep = sampleEpisode("ep-1", duration = "10:00", readProgress = 0.0)
            controller.playEntry(
                ep,
                "https://cdn.example.com/1.mp3",
                1.0f,
                false,
                skipEndingSecs = 30,
            )
            controller.handleBackendPrepared("ep-1", 600_000L)
            controller.cancelAutoTickerForTest()

            // Manual scrub into outro (580s) bypasses outro skip
            controller.seekToMs(580_000L)
            backend.positionMs = 585_000L
            assertTrue(controller.advanceSingleTick(1))
            assertTrue(completedIds.isEmpty())

            // Seeking back before threshold re-arms outro skip
            controller.seekToMs(500_000L)
            backend.positionMs = 570_000L
            assertFalse(controller.advanceSingleTick(2))
            assertEquals(listOf("ep-1"), completedIds)
            assertEquals(listOf("Skipped 30s outro"), messages)

            // Short trailer safety guard (duration 20s, skipEnding 20s -> never triggers early)
            completedIds.clear()
            val shortEp = sampleEpisode("ep-2", duration = "0:20", readProgress = 0.0)
            controller.playEntry(
                shortEp,
                "https://cdn.example.com/2.mp3",
                1.0f,
                false,
                skipEndingSecs = 20,
            )
            controller.handleBackendPrepared("ep-2", 20_000L)
            controller.cancelAutoTickerForTest()
            backend.positionMs = 18_000L
            assertTrue(controller.advanceSingleTick(3))
            assertTrue(completedIds.isEmpty())
            controller.releaseController()
        }

    @Test
    fun `orchestrator enforces per-podcast skipSilence override live updates and outro transition`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                seedTrimPodcast(env)
                val backend = FakeTrimAudioBackend()
                val messages = ArrayList<String>()
                val orchestrator = PodcastPlaybackOrchestrator(env.repository, env.settings)
                val controller =
                    PodcastPlayerController(
                        scope = backgroundScope,
                        backend = backend,
                        onPlaybackError = { messages.add(it) },
                    )
                controller.hasBackgroundObserver = true

                // Per-podcast skipSilence=true overrides global false; skipIntro=20s applied
                assertTrue(orchestrator.playAudioEntry(controller, "ep-1"))
                assertTrue(controller.state.value.skipSilenceEnabled)
                assertFalse(controller.state.value.globalSkipSilenceEnabled)
                assertEquals(20_000L, controller.state.value.positionMs)
                assertEquals(listOf("Skipped 20s intro"), messages)
                messages.clear()

                // Live feed settings update applies speed + skipSilence, null falls back
                orchestrator.syncActiveFeedPlaybackSettings(
                    controller,
                    "pod-1",
                    PodcastFeedSettings(
                        customPlaybackSpeed = 1.75f,
                        skipSilence = false,
                        skipEndingSecs = 40,
                    ),
                )
                assertEquals(1.75f, controller.state.value.playbackSpeed)
                assertFalse(controller.state.value.skipSilenceEnabled)

                env.settings.update {
                    it.copy(defaultPlaybackSpeed = 1.25f, skipSilenceEnabled = true)
                }
                orchestrator.syncActiveFeedPlaybackSettings(
                    controller,
                    "pod-1",
                    PodcastFeedSettings(
                        customPlaybackSpeed = null,
                        skipSilence = null,
                        skipEndingSecs = 30,
                    ),
                )
                assertEquals(1.25f, controller.state.value.playbackSpeed)
                assertTrue(controller.state.value.skipSilenceEnabled)

                // Outro skip + orchestrator completion emits one combined message
                controller.handleBackendPrepared("ep-1", 600_000L)
                controller.cancelAutoTickerForTest()
                backend.positionMs = 570_000L
                assertFalse(controller.advanceSingleTick(1))
                orchestrator.handleAudioEpisodeCompleted(controller, "ep-1")
                assertEquals(1, messages.size)
                assertTrue(messages.single().startsWith("Skipped 30s outro · Up next · "))
                controller.releaseController()
            } finally {
                env.close()
            }
        }

    internal suspend fun seedTrimPodcast(env: TestRocheEnv) {
        val dao = env.database.dao()
        dao.upsertFeed(
            FeedRow(
                id = "pod-1",
                title = "Trim Pod",
                url = "https://pod.example.com/feed.xml",
                feedType = "podcast",
                skipSilence = true,
                skipIntroSecs = 20,
                skipEndingSecs = 30,
            ),
            markDirty = false,
        )
        dao.upsertItem(buildPodcastItemRow("ep-1", "pod-1"), markDirty = false)
        dao.upsertItem(buildPodcastItemRow("ep-2", "pod-1"), markDirty = false)
        env.settings.update { it.copy(skipSilenceEnabled = false) }
        env.repository.audioQueue.enqueue("ep-1", AudioQueuePlacement.END)
        env.repository.audioQueue.enqueue("ep-2", AudioQueuePlacement.END)
    }

    @Test
    fun `updateSkipTrimSettings prevents floor-division snap-finish and rearms when lowered`() =
        runTest {
            val backend = FakeTrimAudioBackend()
            val completedIds = ArrayList<String>()
            val controller =
                PodcastPlayerController(
                    scope = backgroundScope,
                    backend = backend,
                    onEpisodeCompleted = { _, id -> completedIds.add(id) },
                )
            val ep = sampleEpisode("ep-1", duration = "10:00", readProgress = 0.0)
            controller.playEntry(ep, "https://cdn.example.com/1.mp3", 1.0f, false)
            controller.handleBackendPrepared("ep-1", 600_000L)
            controller.cancelAutoTickerForTest()

            // Floor-division grace: at 569.4s of 600s, setting outro=30s must NOT snap-finish at
            // 570.4s
            controller.seekToMs(569_400L)
            controller.updateSkipTrimSettings(skipIntroSecs = 0, skipEndingSecs = 30)
            backend.positionMs = 570_400L
            assertTrue(controller.advanceSingleTick(1))
            assertTrue(completedIds.isEmpty())

            // Lowering outro from 60s to 20s at 550s clears bypass and fires at 580s
            controller.seekToMs(550_000L)
            controller.updateSkipTrimSettings(skipIntroSecs = 0, skipEndingSecs = 60)
            controller.updateSkipTrimSettings(skipIntroSecs = 0, skipEndingSecs = 20)
            backend.positionMs = 580_000L
            assertFalse(controller.advanceSingleTick(2))
            assertEquals(listOf("ep-1"), completedIds)
            controller.releaseController()
        }

    @Test
    fun `unchanged background updateSkipTrimSettings near outro threshold does not bypass`() =
        runTest {
            val backend = FakeTrimAudioBackend()
            val completedIds = ArrayList<String>()
            val controller =
                PodcastPlayerController(
                    scope = backgroundScope,
                    backend = backend,
                    onEpisodeCompleted = { _, id -> completedIds.add(id) },
                )
            val ep = sampleEpisode("ep-1", duration = "10:00", readProgress = 0.0)
            controller.playEntry(
                entry = ep,
                sourceUriOrPath = "https://cdn.example.com/1.mp3",
                speed = 1.0f,
                skipSilenceEnabled = false,
                skipEndingSecs = 60,
            )
            controller.handleBackendPrepared("ep-1", 600_000L)
            controller.cancelAutoTickerForTest()

            // Play to 800ms before the 540s outro threshold, then receive an unchanged snapshot
            // re-sync (e.g., from periodic progress save) — must NOT falsely arm skipEndingBypassed
            controller.seekToMs(539_200L)
            controller.updateSkipTrimSettings(skipIntroSecs = 0, skipEndingSecs = 60)
            backend.positionMs = 540_000L
            assertFalse(controller.advanceSingleTick(1))
            assertEquals(listOf("ep-1"), completedIds)
            controller.releaseController()
        }

    @Test
    fun `sleep timer EndOfEpisode and EndOfChapter pause cleanly without auto-advancing`() =
        runTest {
            val backend = FakeTrimAudioBackend()
            val completedIds = ArrayList<String>()
            val messages = ArrayList<String>()
            val controller =
                PodcastPlayerController(
                    scope = backgroundScope,
                    backend = backend,
                    onEpisodeCompleted = { _, id -> completedIds.add(id) },
                    onPlaybackError = { messages.add(it) },
                )
            val chaptersJson =
                """{"chapters":[{"title":"Intro","start_ms":0},{"title":"Main","start_ms":120000}]}"""
            val ep =
                sampleEpisode("ep-ch", duration = "10:00", readProgress = 0.0)
                    .copy(metadataJson = chaptersJson)
            controller.playEntry(
                entry = ep,
                sourceUriOrPath = "https://cdn.example.com/ch.mp3",
                speed = 1.0f,
                skipSilenceEnabled = false,
                hasNextQueuedAudio = true,
            )
            controller.handleBackendPrepared("ep-ch", 600_000L)
            controller.cancelAutoTickerForTest()

            // Arm EndOfChapter while in chapter 1; advancing into chapter 2 pauses cleanly
            controller.setSleepTimerMode(SleepTimerMode.EndOfChapter)
            assertEquals("Ch", controller.state.value.sleepTimerBadgeLabel)
            backend.positionMs = 125_000L
            assertFalse(controller.advanceSingleTick(1))
            assertFalse(controller.state.value.isPlaying)
            assertEquals(SleepTimerMode.Off, controller.state.value.sleepTimerMode)
            assertTrue(messages.contains("Sleep timer: paused at end of chapter"))

            // Arm EndOfEpisode; episode completion runs onEpisodeCompleted and sets pause flag
            controller.togglePlayPause(smartRewindEnabled = false)
            controller.cancelAutoTickerForTest()
            controller.setSleepTimerMode(SleepTimerMode.EndOfEpisode)
            assertEquals("EoE", controller.state.value.sleepTimerBadgeLabel)
            controller.handleActiveEpisodeFinished()
            assertFalse(controller.state.value.isPlaying)
            assertEquals(SleepTimerMode.Off, controller.state.value.sleepTimerMode)
            assertEquals(listOf("ep-ch"), completedIds)
            assertTrue(controller.consumePauseAfterCompletion())
            assertTrue(messages.contains("Sleep timer: paused at end of episode"))
            controller.releaseController()
        }

    @Test
    fun `orchestrator EndOfEpisode finishes episode removes from Up Next without auto-advancing`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                seedTrimPodcast(env)
                val backend = FakeTrimAudioBackend()
                val messages = ArrayList<String>()
                val orchestrator = PodcastPlaybackOrchestrator(env.repository, env.settings)
                val controller =
                    PodcastPlayerController(
                        scope = backgroundScope,
                        backend = backend,
                        onPlaybackError = { messages.add(it) },
                    )
                controller.hasBackgroundObserver = true

                assertTrue(orchestrator.playAudioEntry(controller, "ep-1"))
                controller.handleBackendPrepared("ep-1", 600_000L)
                controller.cancelAutoTickerForTest()
                messages.clear()

                controller.setSleepTimerMode(SleepTimerMode.EndOfEpisode)
                controller.handleActiveEpisodeFinished()
                orchestrator.handleAudioEpisodeCompleted(controller, "ep-1")

                val finishedEp = env.repository.inbox.loadInboxEntriesByIds(listOf("ep-1")).single()
                assertTrue(finishedEp.isFinished)
                assertEquals(listOf("ep-2"), env.repository.audioQueue.getQueueEntryIds())
                assertNull(controller.state.value.currentEntryId)
                assertFalse(controller.state.value.isPlaying)
                assertEquals(listOf("Sleep timer: paused at end of episode"), messages)
                controller.releaseController()
            } finally {
                env.close()
            }
        }

    @Test
    fun `reconcilePendingTextEmit ignores rapid-typing echoes and syncs genuine external edits`() {
        val pending = ArrayDeque<String>()
        pending.addLast("a")
        pending.addLast("ab")
        // Stale echo "a" while state is already "ab" drains without overwriting state
        assertFalse(reconcilePendingTextEmit(pending, incomingValue = "a", currentStateText = "ab"))
        assertEquals(listOf("ab"), pending.toList())
        // Matching echo "ab" drains cleanly
        assertFalse(
            reconcilePendingTextEmit(pending, incomingValue = "ab", currentStateText = "ab")
        )
        assertTrue(pending.isEmpty())
        // Genuine external reset (e.g. Clear button -> "") syncs state and clears queue
        pending.addLast("abc")
        assertTrue(reconcilePendingTextEmit(pending, incomingValue = "", currentStateText = "abc"))
        assertTrue(pending.isEmpty())
    }

    @Test
    fun `computeOneTapTrimPreview formatTrimSecondsLabel and skipped outro messages handle bounds`() {
        assertEquals("0s", formatTrimSecondsLabel(0))
        assertEquals("00:45", formatTrimSecondsLabel(45))
        assertEquals("01:00:00", formatTrimSecondsLabel(3_600))
        assertEquals("Skipped 30s intro", formatSkippedIntroMessage(30))
        assertEquals("Skipped 01:30 intro", formatSkippedIntroMessage(90))
        assertEquals("Skipped 30s outro", formatSkippedOutroMessage(30))
        assertEquals("Skipped 02:00 outro", formatSkippedOutroMessage(120))
        assertEquals("Skipped 01:00:00 outro", formatSkippedOutroMessage(3_600))

        val mid = computeOneTapTrimPreview(positionMs = 45_000L, durationMs = 600_000L)
        assertTrue(mid.canSetIntro)
        assertEquals(45, mid.introSecs)
        assertTrue(mid.canSetOutro)
        assertEquals(555, mid.outroSecs)
        assertNull(mid.outroDisabledHint)

        val unknownDur = computeOneTapTrimPreview(positionMs = 0L, durationMs = 0L)
        assertFalse(unknownDur.canSetIntro)
        assertFalse(unknownDur.canSetOutro)
        assertEquals("Outro trim unlocks once duration loads", unknownDur.outroDisabledHint)

        val tooLongRemaining =
            computeOneTapTrimPreview(positionMs = 10_000L, durationMs = 5_000_000L)
        assertTrue(tooLongRemaining.canSetIntro)
        assertFalse(tooLongRemaining.canSetOutro)
        assertEquals("Outro trim supports up to 1h remaining", tooLongRemaining.outroDisabledHint)
    }

    internal fun sampleEpisode(id: String, duration: String?, readProgress: Double): InboxEntry =
        InboxEntry(
            id = id,
            feedId = "pod-1",
            feedTitle = "Trim Pod",
            title = "Episode $id",
            url = "https://pod.example.com/$id",
            author = null,
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = ContentType.AUDIO,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-08-01T00:00:00Z",
            createdAt = "2026-08-01T00:00:00Z",
            readProgress = readProgress,
            thumbnailMediaId = null,
            duration = duration,
            tags = emptyList(),
            audioUrl = "https://cdn.example.com/$id.mp3",
            entryKind = EntryKind.PODCAST_EPISODE,
        )

    internal fun buildPodcastItemRow(id: String, feedId: String): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedUrl = "https://pod.example.com/feed.xml",
            feedTitle = "Trim Pod",
            title = "Episode $id",
            url = "https://pod.example.com/$id",
            author = null,
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = "audio",
            status = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-08-01T00:00:00Z",
            createdAt = "2026-08-01T00:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = "10:00",
            audioUrl = "https://cdn.example.com/$id.mp3",
            entryKind = "podcast_episode",
        )
}

internal class FakeTrimAudioBackend : AudioPlayerBackend {
    var lastLoaded: AudioLoadRequest? = null
    var lastSeekMs: Long? = null
    var positionMs: Long = 0L
    var durationMsValue: Long = 0L
    var playing: Boolean = false
    var skipSilenceEnabled: Boolean = false

    override fun loadAndPlay(request: AudioLoadRequest) {
        lastLoaded = request
        positionMs = request.initialPositionMs
        durationMsValue = request.fallbackDurationMs
        playing = request.playWhenReady
        skipSilenceEnabled = request.skipSilenceEnabled
    }

    override fun play() {
        playing = true
    }

    override fun pause() {
        playing = false
    }

    override fun seekTo(positionMs: Long) {
        lastSeekMs = positionMs
        this.positionMs = positionMs
    }

    override fun setSpeed(speed: Float) = Unit

    override fun setSkipSilence(enabled: Boolean) {
        skipSilenceEnabled = enabled
    }

    override fun currentPositionMs(): Long = positionMs

    override fun durationMs(): Long = durationMsValue

    override fun isPlaying(): Boolean = playing

    override fun release() {
        playing = false
    }
}
