package com.grayvines.roche.playback

import android.os.Bundle
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.google.common.util.concurrent.Futures
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.local.AudioQueuePlacement
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.deleteEntryCascade
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.mockRepository
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.testDispatchers
import com.grayvines.roche.media.MediaStorageLayout
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.player.PlaybackFeatureController
import com.grayvines.roche.ui.player.PlaybackHostCallbacks
import com.grayvines.roche.ui.shell.ActiveModalSheet
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.isPlayerFullscreenOpen
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackReliabilityAuditFixesTest {
    @TempDir lateinit var tempDir: File

    // --- Fix 1 (P0): Bluetooth / lockscreen / notification recovery after transient error ---

    @Test
    fun `Fix 1 - Media3AudioBackend rearms activeLoadId after transient error on external recovery and clears backendFailed`() {
        val mainDispatcher = InlineEventLoopDispatcher(Thread.currentThread())
        val parentScope = CoroutineScope(SupervisorJob() + mainDispatcher)
        val harness = ControllableSessionClientHarness(durationMs = 900_000L)
        val backend =
            Media3AudioBackend(
                appContext = null,
                allowedLocalDirs = listOf(tempDir),
                parentScope = parentScope,
                mainDispatcher = mainDispatcher,
                uriResolver = { null },
                customClientConnector = { Futures.immediateFuture(harness) },
            )
        val completedIds = CopyOnWriteArrayList<String>()
        val errorMessages = CopyOnWriteArrayList<String>()
        val controller =
            PodcastPlayerController(
                scope = parentScope,
                backend = backend,
                onEpisodeCompleted = { _, id -> completedIds += id },
                onPlaybackError = { errorMessages += it },
            )
        try {
            val entry = samplePodcastEntry(id = "ep-bt-1", duration = "15:00")
            controller.playEntry(
                entry = entry,
                sourceUriOrPath = "https://cdn.example.com/ep-bt-1.mp3",
                speed = 1.0f,
                skipSilenceEnabled = false,
            )
            mainDispatcher.drainQueue()
            assertTrue(backend.activeLoadId != 0L)

            // Transient network error hits ExoPlayer
            harness.currentMediaId = "ep-bt-1"
            harness.playbackState = Player.STATE_IDLE
            val networkErr =
                TestPlaybackException(
                    "transient",
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                )
            harness.playerError = networkErr
            harness.notifyPlayerError(networkErr)
            assertEquals(0L, backend.activeLoadId)
            assertTrue(backend.failedLoadId != 0L)
            assertTrue(controller.isBackendFailed)
            assertFalse(controller.state.value.isPlaying)
            assertFalse(controller.state.value.isBuffering)

            // Stale media item callback must NOT re-arm failed load
            harness.currentMediaId = "ep-stale-other"
            harness.playerError = null
            harness.playbackState = Player.STATE_READY
            harness.playWhenReady = true
            harness.notifyPlaybackStateChanged(Player.STATE_READY)
            assertEquals(0L, backend.activeLoadId)
            assertTrue(controller.isBackendFailed)

            // Signal returns and Bluetooth presses Play -> Media3 calls prepare() + play() on
            // ep-bt-1
            harness.currentMediaId = "ep-bt-1"
            harness.playerError = null
            harness.playWhenReady = true
            harness.playbackState = Player.STATE_BUFFERING
            harness.notifyPlaybackStateChanged(Player.STATE_BUFFERING)
            assertTrue(backend.activeLoadId != 0L)
            assertEquals(0L, backend.failedLoadId)
            assertFalse(controller.isBackendFailed)
            assertFalse(controller.needsBackendLoad)
            assertTrue(controller.state.value.isPlaying)
            assertTrue(controller.state.value.isBuffering)

            harness.currentPositionMs = 120_000L
            harness.playbackState = Player.STATE_READY
            harness.notifyPlaybackStateChanged(Player.STATE_READY)
            controller.cancelAutoTickerForTest()
            assertTrue(controller.state.value.isPlaying)
            assertFalse(controller.state.value.isBuffering)
            assertEquals(900_000L, controller.state.value.durationMs)
            assertFalse(controller.isBackendFailed)

            // Subsequent seek and second transient error + second recovery work cleanly
            harness.currentPositionMs = 300_000L
            harness.notifyPositionSeeked()
            assertEquals(300_000L, controller.state.value.positionMs)

            val errorsBeforeSecond = errorMessages.size
            val secondErr =
                TestPlaybackException(
                    "second transient",
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                )
            harness.playbackState = Player.STATE_IDLE
            harness.playerError = secondErr
            harness.notifyPlayerError(secondErr)
            assertEquals(0L, backend.activeLoadId)
            assertTrue(backend.failedLoadId != 0L)
            assertTrue(controller.isBackendFailed)
            assertFalse(controller.state.value.isPlaying)
            assertEquals(errorsBeforeSecond + 1, errorMessages.size)

            harness.playerError = null
            harness.playWhenReady = true
            harness.playbackState = Player.STATE_BUFFERING
            harness.notifyPlaybackStateChanged(Player.STATE_BUFFERING)
            harness.playbackState = Player.STATE_READY
            harness.notifyPlaybackStateChanged(Player.STATE_READY)
            controller.cancelAutoTickerForTest()
            assertTrue(backend.activeLoadId != 0L)
            assertFalse(controller.isBackendFailed)
            assertTrue(controller.state.value.isPlaying)

            harness.playbackState = Player.STATE_ENDED
            harness.notifyPlaybackStateChanged(Player.STATE_ENDED)
            assertEquals(listOf("ep-bt-1"), completedIds)
        } finally {
            controller.releaseController()
            closeInlineScope(parentScope, mainDispatcher)
        }
    }

    @Test
    fun `Fix 1 - direct STATE_READY recovery after error does not auto-pause ExoPlayer`() {
        val mainDispatcher = InlineEventLoopDispatcher(Thread.currentThread())
        val parentScope = CoroutineScope(SupervisorJob() + mainDispatcher)
        val harness = ControllableSessionClientHarness(durationMs = 600_000L)
        val backend =
            Media3AudioBackend(
                appContext = null,
                allowedLocalDirs = listOf(tempDir),
                parentScope = parentScope,
                mainDispatcher = mainDispatcher,
                uriResolver = { null },
                customClientConnector = { Futures.immediateFuture(harness) },
            )
        val controller = PodcastPlayerController(scope = parentScope, backend = backend)
        try {
            controller.playEntry(
                entry = samplePodcastEntry(id = "ep-bt-ready", duration = "10:00"),
                sourceUriOrPath = "https://cdn.example.com/ep-bt-ready.mp3",
                speed = 1.0f,
                skipSilenceEnabled = false,
            )
            mainDispatcher.drainQueue()

            harness.currentMediaId = "ep-bt-ready"
            val err =
                TestPlaybackException(
                    "timeout",
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                )
            harness.playerError = err
            harness.notifyPlayerError(err)
            assertTrue(controller.isBackendFailed)
            val pausesBefore = harness.pauseCalls.get()

            // Jump straight to STATE_READY with playWhenReady=true
            harness.playerError = null
            harness.playWhenReady = true
            harness.playbackState = Player.STATE_READY
            harness.notifyPlaybackStateChanged(Player.STATE_READY)
            mainDispatcher.drainQueue()
            controller.cancelAutoTickerForTest()

            assertTrue(controller.state.value.isPlaying)
            assertFalse(controller.isBackendFailed)
            assertEquals(pausesBefore, harness.pauseCalls.get())
        } finally {
            controller.releaseController()
            closeInlineScope(parentScope, mainDispatcher)
        }
    }

    // --- Fix 2 (P0): Up Next Play Next & mid-queue skip / auto-advance ordering ---

    @Test
    fun `Fix 2 - findNextQueuedAudioEntry respects active index, Play Next order, and wrap-around`() {
        val entries =
            listOf(
                samplePodcastEntry("ep-a"),
                samplePodcastEntry("ep-b"),
                samplePodcastEntry("ep-d"),
                samplePodcastEntry("ep-c"),
            )
        val queue = listOf("ep-a", "ep-b", "ep-d", "ep-c")

        // Playing ep-b with ep-d inserted as Play Next -> picks ep-d (NOT ep-a!)
        assertEquals("ep-d", findNextQueuedAudioEntry(entries, queue, excludeEntryId = "ep-b")?.id)
        // Playing last queued item ep-c -> wraps around to ep-a
        assertEquals("ep-a", findNextQueuedAudioEntry(entries, queue, excludeEntryId = "ep-c")?.id)
        // Active item not in queue -> picks index 0
        assertEquals(
            "ep-a",
            findNextQueuedAudioEntry(entries, queue, excludeEntryId = "ep-outside")?.id,
        )
        // No active item -> picks index 0
        assertEquals("ep-a", findNextQueuedAudioEntry(entries, queue, excludeEntryId = null)?.id)

        // If items after active are archived/finished, wraps around to playable item before active
        val archivedAfter =
            listOf(
                samplePodcastEntry("ep-a"),
                samplePodcastEntry("ep-b"),
                samplePodcastEntry("ep-d", status = ItemStatus.ARCHIVED),
                samplePodcastEntry("ep-c", isFinished = true),
            )
        assertEquals(
            "ep-a",
            findNextQueuedAudioEntry(archivedAfter, queue, excludeEntryId = "ep-b")?.id,
        )
    }

    @Test
    fun `Fix 2 - handleAudioEpisodeCompleted resolves Play Next before removing completed mid-queue item`() =
        runTest {
            val env = TestRocheEnv(tempDir, "fix2_queue.preferences_pb")
            val playerScope =
                CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
            val backend = RecordingTestBackend()
            try {
                val dao = env.database.dao()
                dao.upsertFeed(
                    FeedRow(
                        id = "f-q",
                        title = "Queue Show",
                        url = "https://q.example/rss",
                        feedType = "podcast",
                    )
                )
                for (id in listOf("ep-a", "ep-b", "ep-c", "ep-d")) {
                    dao.upsertItem(
                        sampleAudioItemRow(
                            id = id,
                            feedId = "f-q",
                            feedTitle = "Queue Show",
                            title = "Episode $id",
                            audioUrl = "https://cdn.example.com/$id.mp3",
                            duration = "10:00",
                        )
                    )
                }
                val orchestrator = PodcastPlaybackOrchestrator(env.repository, env.settings)
                val controller =
                    createManagedPlayerController(
                        scope = playerScope,
                        repository = env.repository,
                        settingsRepository = env.settings,
                        orchestrator = orchestrator,
                        playerBackend = backend,
                    )
                env.repository.audioQueue.enqueue("ep-a", AudioQueuePlacement.END)
                env.repository.audioQueue.enqueue("ep-b", AudioQueuePlacement.END)
                env.repository.audioQueue.enqueue("ep-c", AudioQueuePlacement.END)
                // Insert ep-d as "Play Next" while ep-b is active -> [ep-a, ep-b, ep-d, ep-c]
                env.repository.audioQueue.enqueue(
                    entryId = "ep-d",
                    placement = AudioQueuePlacement.NEXT,
                    activeEntryId = "ep-b",
                )
                assertEquals(
                    listOf("ep-a", "ep-b", "ep-d", "ep-c"),
                    env.repository.audioQueue.getQueueEntryIds(),
                )

                assertTrue(orchestrator.playAudioEntry(controller, "ep-b"))
                controller.cancelAutoTickerForTest()
                assertEquals("ep-b", controller.state.value.currentEntryId)

                // Complete ep-b: must advance to ep-d (Play Next), NOT ep-a!
                orchestrator.handleAudioEpisodeCompleted(controller, "ep-b")
                controller.cancelAutoTickerForTest()
                assertEquals("ep-d", controller.state.value.currentEntryId)
                assertEquals(
                    listOf("ep-a", "ep-d", "ep-c"),
                    env.repository.audioQueue.getQueueEntryIds(),
                )
                controller.releaseController()
            } finally {
                playerScope.coroutineContext[Job]?.cancelAndJoin()
                env.close()
            }
        }

    // --- Fix 3 (P1): Transient audio focus loss Smart Rewind & Play/Pause desync ---

    @Test
    fun `Fix 3 - transient audio focus return applies Smart Rewind for podcasts, skips music, and Play-Pause while suppressed pauses cleanly`() =
        runTest {
            val nowMs = AtomicLong(1_000_000L)
            val backend = RecordingTestBackend()
            val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
            val controller =
                PodcastPlayerController(
                    scope = scope,
                    backend = backend,
                    clockMs = { nowMs.get() },
                )
            try {
                // 1. Podcast suppressed by 5-minute phone call -> Smart Rewind 3s on focus return
                controller.playEntry(
                    entry = samplePodcastEntry(id = "ep-call", duration = "30:00"),
                    sourceUriOrPath = "https://cdn.example.com/ep-call.mp3",
                    speed = 1.0f,
                    skipSilenceEnabled = false,
                    smartRewindEnabled = true,
                )
                controller.cancelAutoTickerForTest()
                backend.emitPlayState(
                    isPlaying = true,
                    isBuffering = false,
                    positionMs = 300_000L,
                    durationMs = 1_800_000L,
                    isSuppressed = false,
                )
                controller.cancelAutoTickerForTest()

                // Phone call starts (transient audio focus loss)
                backend.emitPlayState(
                    isPlaying = false,
                    isBuffering = false,
                    positionMs = 300_000L,
                    durationMs = 1_800_000L,
                    isSuppressed = true,
                )
                assertFalse(controller.state.value.isPlaying)
                assertTrue(controller.isBackendSuppressed)

                // 5 minutes later, phone call ends -> focus returns!
                nowMs.addAndGet(5 * 60_000L)
                backend.seekCalls.clear()
                backend.emitPlayState(
                    isPlaying = true,
                    isBuffering = false,
                    positionMs = 300_000L,
                    durationMs = 1_800_000L,
                    isSuppressed = false,
                )
                controller.cancelAutoTickerForTest()
                assertTrue(controller.state.value.isPlaying)
                assertFalse(controller.isBackendSuppressed)
                assertEquals(297_000L, controller.state.value.positionMs)
                assertEquals(listOf(297_000L), backend.seekCalls)

                // 2. While suppressed again, tapping Play/Pause sends backend.pause() (NOT play())
                backend.emitPlayState(
                    isPlaying = false,
                    isBuffering = false,
                    positionMs = 297_000L,
                    durationMs = 1_800_000L,
                    isSuppressed = true,
                )
                assertTrue(controller.isBackendSuppressed)
                val playCountBefore = backend.playCalls.get()
                val pauseCountBefore = backend.pauseCalls.get()

                controller.togglePlayPause(nowEpochMs = nowMs.get() + 10_000L)
                assertEquals(playCountBefore, backend.playCalls.get())
                assertEquals(pauseCountBefore + 1, backend.pauseCalls.get())
                assertFalse(controller.state.value.isPlaying)
                assertFalse(controller.isBackendSuppressed)

                // 3. Music track suppressed for 12 minutes does NOT apply Smart Rewind on focus
                // return
                controller.playEntry(
                    entry =
                        samplePodcastEntry(
                            id = "song-1",
                            duration = "04:00",
                            entryKind = EntryKind.SONG,
                        ),
                    sourceUriOrPath = "https://cdn.example.com/song-1.mp3",
                    speed = 1.0f,
                    skipSilenceEnabled = false,
                    smartRewindEnabled = true,
                )
                controller.cancelAutoTickerForTest()
                backend.emitPlayState(
                    isPlaying = false,
                    isBuffering = false,
                    positionMs = 90_000L,
                    durationMs = 240_000L,
                    isSuppressed = true,
                )
                nowMs.addAndGet(12 * 60_000L)
                backend.seekCalls.clear()
                backend.emitPlayState(
                    isPlaying = true,
                    isBuffering = false,
                    positionMs = 90_000L,
                    durationMs = 240_000L,
                    isSuppressed = false,
                )
                controller.cancelAutoTickerForTest()
                assertEquals(90_000L, controller.state.value.positionMs)
                assertTrue(backend.seekCalls.isEmpty())
            } finally {
                controller.releaseController()
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    @Test
    fun `Fix 3 - PlaybackFeatureController TogglePlayPause while suppressed cancels playWhenReady instead of reloading`() =
        runTest {
            val env = TestRocheEnv(tempDir, "fix3_feature.preferences_pb")
            val playerScope =
                CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
            val backend = RecordingTestBackend()
            try {
                env.database
                    .dao()
                    .upsertItem(
                        sampleAudioItemRow(
                            id = "ep-sup",
                            feedId = null,
                            feedTitle = "Show",
                            title = "Suppressed Episode",
                            audioUrl = "https://cdn.example.com/ep-sup.mp3",
                            duration = "20:00",
                        )
                    )
                val orchestrator = PodcastPlaybackOrchestrator(env.repository, env.settings)
                val controller =
                    createManagedPlayerController(
                        scope = playerScope,
                        repository = env.repository,
                        settingsRepository = env.settings,
                        orchestrator = orchestrator,
                        playerBackend = backend,
                    )
                val feature =
                    PlaybackFeatureController(
                        playerController = controller,
                        playbackOrchestrator = orchestrator,
                        settingsRepository = env.settings,
                        feedsRepository = env.repository.feeds,
                        callbacks =
                            PlaybackHostCallbacks(
                                onOpenFullscreenPlayer = { _, _ -> },
                                onCloseFullscreenPlayer = {},
                                onClearAllModals = {},
                                onClearPlayerModals = {},
                                onCloseReaderForPlayback = {},
                                onShowStatusMessage = {},
                            ),
                    )
                assertTrue(orchestrator.playAudioEntry(controller, "ep-sup"))
                controller.cancelAutoTickerForTest()
                backend.emitPlayState(
                    isPlaying = false,
                    isBuffering = false,
                    positionMs = 45_000L,
                    durationMs = 1_200_000L,
                    isSuppressed = true,
                )
                val loadsBefore = backend.loadRequests.size
                val pausesBefore = backend.pauseCalls.get()

                feature.execute(MainAction.TogglePlayPause)
                assertEquals(loadsBefore, backend.loadRequests.size)
                assertEquals(pausesBefore + 1, backend.pauseCalls.get())
                assertFalse(controller.state.value.isPlaying)
                assertFalse(controller.isBackendSuppressed)
                controller.releaseController()
            } finally {
                playerScope.coroutineContext[Job]?.cancelAndJoin()
                env.close()
            }
        }

    @Test
    fun `Fix 3 - Media3AudioBackend suppression listener triggers Smart Rewind end-to-end and manual seek while suppressed clears pausedAt`() {
        val nowMs = AtomicLong(2_000_000L)
        val mainDispatcher = InlineEventLoopDispatcher(Thread.currentThread())
        val parentScope = CoroutineScope(SupervisorJob() + mainDispatcher)
        val harness = ControllableSessionClientHarness(durationMs = 1_800_000L)
        val backend =
            Media3AudioBackend(
                appContext = null,
                allowedLocalDirs = listOf(tempDir),
                parentScope = parentScope,
                mainDispatcher = mainDispatcher,
                uriResolver = { null },
                customClientConnector = { Futures.immediateFuture(harness) },
            )
        val controller =
            PodcastPlayerController(
                scope = parentScope,
                backend = backend,
                clockMs = { nowMs.get() },
            )
        try {
            controller.playEntry(
                entry = samplePodcastEntry(id = "ep-sup-e2e", duration = "30:00"),
                sourceUriOrPath = "https://cdn.example.com/ep-sup-e2e.mp3",
                speed = 1.0f,
                skipSilenceEnabled = false,
                smartRewindEnabled = true,
            )
            mainDispatcher.drainQueue()
            harness.currentMediaId = "ep-sup-e2e"
            harness.playWhenReady = true
            harness.currentPositionMs = 300_000L
            harness.playbackState = Player.STATE_READY
            harness.notifyPlaybackStateChanged(Player.STATE_READY)
            controller.cancelAutoTickerForTest()
            assertTrue(controller.state.value.isPlaying)

            // Transient audio focus loss via Player.Listener.onPlaybackSuppressionReasonChanged
            harness.suppressionReason =
                Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
            harness.notifySuppressionReasonChanged(harness.suppressionReason)
            assertFalse(controller.state.value.isPlaying)
            assertTrue(controller.isBackendSuppressed)

            // Focus returns after 5 minutes -> Smart Rewind -3s seeks player to 297_000ms
            nowMs.addAndGet(5 * 60_000L)
            harness.suppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_NONE
            harness.notifySuppressionReasonChanged(Player.PLAYBACK_SUPPRESSION_REASON_NONE)
            mainDispatcher.drainQueue()
            controller.cancelAutoTickerForTest()
            assertTrue(controller.state.value.isPlaying)
            assertFalse(controller.isBackendSuppressed)
            assertEquals(297_000L, controller.state.value.positionMs)
            assertEquals(297_000L, harness.currentPositionMs)

            // Suppress again, manually seek while suppressed -> clears pausedAtEpochMs so focus
            // return does NOT rewind the manual seek position
            harness.suppressionReason =
                Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
            harness.notifySuppressionReasonChanged(harness.suppressionReason)
            assertTrue(controller.isBackendSuppressed)
            controller.seekToMs(500_000L)
            mainDispatcher.drainQueue()
            nowMs.addAndGet(10 * 60_000L)
            harness.currentPositionMs = 500_000L
            harness.suppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_NONE
            harness.notifySuppressionReasonChanged(Player.PLAYBACK_SUPPRESSION_REASON_NONE)
            mainDispatcher.drainQueue()
            controller.cancelAutoTickerForTest()
            assertEquals(500_000L, controller.state.value.positionMs)
            assertEquals(500_000L, harness.currentPositionMs)
        } finally {
            controller.releaseController()
            closeInlineScope(parentScope, mainDispatcher)
        }
    }

    // --- Fix 4 (P1): Live download completion / deletion while episode is active ---

    @Test
    fun `Fix 4 - syncActiveSourceIfChanged hot-reloads on download completion and deletion, preserves settings, and skips Cast`() =
        runTest {
            val env = TestRocheEnv(tempDir, "fix4_source.preferences_pb")
            val cacheDir = File(tempDir, "offline_cache_fix4").apply { mkdirs() }
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = { HttpResponse(statusCode = 200, body = "{}") },
                    cacheDir = cacheDir,
                )
            val playerScope =
                CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
            val backend = RecordingTestBackend()
            val messages = CopyOnWriteArrayList<String>()
            try {
                env.database
                    .dao()
                    .upsertItem(
                        sampleAudioItemRow(
                            id = "ep-live-dl",
                            feedId = null,
                            feedTitle = "Show",
                            title = "Streaming Episode",
                            audioUrl = "https://cdn.example.com/ep-live-dl.mp3",
                            duration = "30:00",
                        )
                    )
                val orchestrator = PodcastPlaybackOrchestrator(repo, env.settings)
                val controller =
                    createManagedPlayerController(
                        scope = playerScope,
                        repository = repo,
                        settingsRepository = env.settings,
                        orchestrator = orchestrator,
                        playerBackend = backend,
                    )
                controller.setUiErrorListener { messages += it }

                // Start streaming remote HTTP at 1.75x
                assertTrue(orchestrator.playAudioEntry(controller, "ep-live-dl"))
                controller.cancelAutoTickerForTest()
                controller.setPlaybackSpeed(1.75f)
                backend.simulatedPositionMs = 420_000L
                controller.seekToMs(420_000L)
                assertEquals(
                    "https://cdn.example.com/ep-live-dl.mp3",
                    controller.activeSourceUriOrPath,
                )
                messages.clear()

                // Download finishes -> local offline audio file now exists on disk
                val localFile = createOfflineAudioFile(cacheDir, "ep-live-dl")
                env.database.dao().updateItemCachedOffline("ep-live-dl", true)

                val switchedToLocal =
                    orchestrator.syncActiveSourceIfChanged(controller, "ep-live-dl")
                controller.cancelAutoTickerForTest()
                assertTrue(switchedToLocal)
                val localReq = backend.loadRequests.last()
                assertEquals(localFile.absolutePath, localReq.source)
                assertEquals(420_000L, localReq.initialPositionMs)
                assertEquals(1.75f, localReq.speed, 1e-3f)
                assertTrue(localReq.playWhenReady)
                assertTrue(messages.isEmpty())

                // Pause playback, then delete local download -> reloads remote URL with
                // playWhenReady=false
                controller.togglePlayPause()
                assertFalse(controller.state.value.isPlaying)
                assertTrue(localFile.delete())
                env.database.dao().updateItemCachedOffline("ep-live-dl", false)

                val switchedToRemotePaused =
                    orchestrator.syncActiveSourceIfChanged(controller, "ep-live-dl")
                assertTrue(switchedToRemotePaused)
                val remotePausedReq = backend.loadRequests.last()
                assertEquals("https://cdn.example.com/ep-live-dl.mp3", remotePausedReq.source)
                assertEquals(420_000L, remotePausedReq.initialPositionMs)
                assertFalse(remotePausedReq.playWhenReady)
                assertFalse(controller.state.value.isPlaying)
                assertFalse(controller.state.value.isBuffering)

                // While actively casting to Chromecast, local cache mutation does NOT reload
                backend.remotePlaybackActive = true
                createOfflineAudioFile(cacheDir, "ep-live-dl")
                env.database.dao().updateItemCachedOffline("ep-live-dl", true)
                val loadsBeforeCast = backend.loadRequests.size
                assertFalse(orchestrator.syncActiveSourceIfChanged(controller, "ep-live-dl"))
                assertEquals(loadsBeforeCast, backend.loadRequests.size)
                controller.releaseController()
            } finally {
                playerScope.coroutineContext[Job]?.cancelAndJoin()
                env.close()
            }
        }

    @Test
    fun `Fix 4 - background observer defers download switch while buffering and reloads once buffering clears`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher()
            val env =
                TestRocheEnv(
                    tempDir = tempDir,
                    prefsFileName = "fix4_observer.preferences_pb",
                    dispatchers = testDispatchers(testDispatcher),
                )
            val cacheDir = File(tempDir, "offline_cache_fix4_obs").apply { mkdirs() }
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = { HttpResponse(statusCode = 200, body = "{}") },
                    cacheDir = cacheDir,
                    dispatchers = testDispatchers(testDispatcher),
                )
            val playerScope = CoroutineScope(SupervisorJob() + testDispatcher)
            val observerScope = CoroutineScope(SupervisorJob() + testDispatcher)
            val backend = RecordingTestBackend(autoPrepare = false)
            try {
                env.database
                    .dao()
                    .upsertItem(
                        sampleAudioItemRow(
                            id = "ep-buf-dl",
                            feedId = null,
                            feedTitle = "Show",
                            title = "Buffering Download Episode",
                            audioUrl = "https://cdn.example.com/ep-buf-dl.mp3",
                            duration = "30:00",
                        )
                    )
                val orchestrator = PodcastPlaybackOrchestrator(repo, env.settings)
                val controller =
                    createManagedPlayerController(
                        scope = playerScope,
                        repository = repo,
                        settingsRepository = env.settings,
                        orchestrator = orchestrator,
                        playerBackend = backend,
                        observerScope = observerScope,
                    )

                // Start streaming HTTP -> stays buffering (autoPrepare = false)
                assertTrue(orchestrator.playAudioEntry(controller, "ep-buf-dl"))
                assertTrue(controller.state.value.isBuffering)
                assertEquals(1, backend.loadRequests.size)

                // Download finishes while STILL buffering -> deferred, NOT dropped
                val localFile = createOfflineAudioFile(cacheDir, "ep-buf-dl")
                env.database.dao().updateItemCachedOffline("ep-buf-dl", true)
                assertEquals(1, backend.loadRequests.size)

                // Buffering finishes -> background observer immediately switches to local file!
                backend.emitPrepared(1_800_000L)
                controller.cancelAutoTickerForTest()
                val switchedReq =
                    backend.loadRequestsFlow
                        .first { reqs -> reqs.any { it.source == localFile.absolutePath } }
                        .last()
                assertEquals(localFile.absolutePath, switchedReq.source)
                assertTrue(switchedReq.playWhenReady)

                // Complete second prepare cleanly
                backend.emitPrepared(1_800_000L)
                controller.cancelAutoTickerForTest()
                controller.releaseController()
            } finally {
                observerScope.coroutineContext[Job]?.cancelAndJoin()
                playerScope.coroutineContext[Job]?.cancelAndJoin()
                env.close()
            }
        }

    @Test
    fun `Fix 4 - clearClientOnDisconnect resets cachedIsRemotePlayback`() {
        val mainDispatcher = InlineEventLoopDispatcher(Thread.currentThread())
        val parentScope = CoroutineScope(SupervisorJob() + mainDispatcher)
        val harness = ControllableSessionClientHarness(durationMs = 600_000L)
        val future = Futures.immediateFuture<Media3SessionClient>(harness)
        val backend =
            Media3AudioBackend(
                appContext = null,
                allowedLocalDirs = listOf(tempDir),
                parentScope = parentScope,
                mainDispatcher = mainDispatcher,
                uriResolver = { null },
            )
        try {
            backend.clientFuture = future
            backend.connectedClient = harness
            backend.cachedIsRemotePlayback = true
            assertTrue(backend.isRemotePlaybackActive())

            backend.clearClientOnDisconnect(future)
            assertFalse(backend.isRemotePlaybackActive())
        } finally {
            closeInlineScope(parentScope, mainDispatcher)
        }
    }

    // --- Fix 6 (P1): Prevent resume position drift on DAI / inaccurate RSS duration ---

    @Test
    fun `Fix 6 - inaccurate RSS duration corrects resume position on prepare, respects manual seek and restored snapshots`() =
        runTest {
            val backend = RecordingTestBackend(autoPrepare = false)
            val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
            val controller = PodcastPlayerController(scope = scope, backend = backend)
            try {
                // 1. RSS says 30:00 (1800s), saved progress is 0.50 -> initial seek 15:00 (900s)
                val daiEntry =
                    samplePodcastEntry(id = "ep-dai", duration = "30:00", readProgress = 0.50)
                controller.playEntry(
                    entry = daiEntry,
                    sourceUriOrPath = "https://cdn.example.com/ep-dai.mp3",
                    speed = 1.0f,
                    skipSilenceEnabled = false,
                    skipEndingSecs = 60,
                )
                assertEquals(900_000L, controller.state.value.positionMs)

                // Real audio prepares at 42:00 (2520s) -> must re-seek to 21:00 (1260s)!
                backend.seekCalls.clear()
                backend.emitPrepared(2_520_000L)
                controller.cancelAutoTickerForTest()
                assertEquals(1_260_000L, controller.state.value.positionMs)
                assertEquals(2_520_000L, controller.state.value.durationMs)
                assertEquals(listOf(1_260_000L), backend.seekCalls)

                // 2. Accurate RSS duration (within 2s) does NOT trigger redundant seek
                controller.playEntry(
                    entry =
                        samplePodcastEntry(id = "ep-acc", duration = "30:00", readProgress = 0.50),
                    sourceUriOrPath = "https://cdn.example.com/ep-acc.mp3",
                    speed = 1.0f,
                    skipSilenceEnabled = false,
                )
                backend.seekCalls.clear()
                backend.emitPrepared(1_801_500L)
                controller.cancelAutoTickerForTest()
                assertEquals(900_000L, controller.state.value.positionMs)
                assertTrue(backend.seekCalls.isEmpty())

                // 3. Manual seek BEFORE prepare clears pendingResumeProgress and is never
                // overwritten
                controller.playEntry(
                    entry = daiEntry.copy(id = "ep-manual"),
                    sourceUriOrPath = "https://cdn.example.com/ep-manual.mp3",
                    speed = 1.0f,
                    skipSilenceEnabled = false,
                )
                controller.seekToMs(333_000L)
                backend.seekCalls.clear()
                backend.emitPrepared(2_520_000L)
                controller.cancelAutoTickerForTest()
                assertEquals(333_000L, controller.state.value.positionMs)
                assertTrue(backend.seekCalls.isEmpty())

                // 4. Explicit initialPositionMsOverride (restored snapshot / reload) keeps exact ms
                controller.playEntry(
                    entry = daiEntry.copy(id = "ep-override"),
                    sourceUriOrPath = "https://cdn.example.com/ep-override.mp3",
                    speed = 1.0f,
                    skipSilenceEnabled = false,
                    initialPositionMsOverride = 777_000L,
                    durationMsOverride = 1_800_000L,
                )
                backend.seekCalls.clear()
                backend.emitPrepared(2_520_000L)
                controller.cancelAutoTickerForTest()
                assertEquals(777_000L, controller.state.value.positionMs)
                assertTrue(backend.seekCalls.isEmpty())
            } finally {
                controller.releaseController()
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    @Test
    fun `Fix 6 - synchronous onPositionSeeked during DAI handleBackendPrepared does not clamp to 1_0 or prematurely finish, and paused prepare preserves savedAtEpochMs`() =
        runTest {
            val nowMs = AtomicLong(1_000_000L)
            val savedProgress = CopyOnWriteArrayList<Triple<String, Double, ProgressSaveReason>>()
            val completedIds = CopyOnWriteArrayList<String>()
            val persistedSnapshots = CopyOnWriteArrayList<PersistedPlaybackSession>()
            val persistence =
                object : PlaybackSessionPersistence {
                    override suspend fun load(): PersistedPlaybackSession? =
                        persistedSnapshots.lastOrNull()

                    override fun scheduleSave(session: PersistedPlaybackSession) {
                        persistedSnapshots += session
                    }

                    override fun scheduleClear() {
                        persistedSnapshots.clear()
                    }
                }
            val backend = RecordingTestBackend(autoPrepare = false, echoSeekSynchronously = true)
            val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
            val controller =
                PodcastPlayerController(
                    scope = scope,
                    backend = backend,
                    onProgressSaved = { id, progress, reason ->
                        savedProgress += Triple(id, progress, reason)
                    },
                    onEpisodeCompleted = { _, id -> completedIds += id },
                    sessionPersistence = persistence,
                    clockMs = { nowMs.get() },
                )
            try {
                // 1. DAI episode at readProgress = 0.85, RSS 30:00 (1_800s) -> real 42:00 (2_520s),
                //    skipEnding = 60s. Corrected position = 2_142_000ms (> old 1_800_000ms!).
                //    Synchronous onPositionSeeked must see updated duration 2_520s as a self-echo
                //    with ZERO bogus onProgressSaved calls and skipEndingBypassed == false.
                controller.playEntry(
                    entry =
                        samplePodcastEntry(
                            id = "ep-dai-sync",
                            duration = "30:00",
                            readProgress = 0.85,
                        ),
                    sourceUriOrPath = "https://cdn.example.com/ep-dai-sync.mp3",
                    speed = 1.0f,
                    skipSilenceEnabled = false,
                    skipEndingSecs = 60,
                )
                savedProgress.clear()
                backend.emitPrepared(2_520_000L)
                controller.cancelAutoTickerForTest()

                assertEquals(2_520_000L, controller.state.value.durationMs)
                assertEquals(2_142_000L, controller.state.value.positionMs)
                assertTrue(savedProgress.isEmpty())
                assertTrue(completedIds.isEmpty())

                // Verify skipEndingBypassed == false: advancing into the final 60s triggers outro
                // skip
                backend.simulatedPositionMs = 2_470_000L
                assertFalse(controller.advanceSingleTick(tickCount = 1))
                assertEquals(listOf("ep-dai-sync"), completedIds)

                // 2. Paused download-deletion hot-reload prepare must NOT inflate savedAtEpochMs
                controller.playEntry(
                    entry = samplePodcastEntry(id = "ep-paused-reload", duration = "30:00"),
                    sourceUriOrPath = "/tmp/local/ep-paused-reload.mp3",
                    speed = 1.0f,
                    skipSilenceEnabled = false,
                )
                backend.emitPrepared(1_800_000L)
                controller.cancelAutoTickerForTest()
                nowMs.set(2_000_000L)
                controller.togglePlayPause() // Paused at 2_000_000L
                val pausedSavedAt = persistedSnapshots.last().savedAtEpochMs
                assertEquals(2_000_000L, pausedSavedAt)

                // 10 minutes later, download deleted while paused -> reloadActiveSourceIfChanged
                // triggers handleBackendPrepared with stillPlaying=false, shouldSeek=false
                nowMs.set(2_600_000L)
                assertTrue(
                    controller.reloadActiveSourceIfChanged(
                        entryId = "ep-paused-reload",
                        sourceUriOrPath = "https://cdn.example.com/ep-paused-reload.mp3",
                        remoteAudioUrl = "https://cdn.example.com/ep-paused-reload.mp3",
                    )
                )
                backend.emitPrepared(1_800_000L)
                assertEquals(pausedSavedAt, persistedSnapshots.last().savedAtEpochMs)
            } finally {
                controller.releaseController()
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    // --- Fix 7 (P1): Monotonic wall-clock deadline for countdown sleep timer ---

    @Test
    fun `Fix 7 - countdown sleep timer uses monotonic deadline, handles Doze stalls, freezes while paused, and stops at deadline`() =
        runTest {
            val monotonicMs = AtomicLong(10_000L)
            val backend = RecordingTestBackend()
            val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
            val controller =
                PodcastPlayerController(
                    scope = scope,
                    backend = backend,
                    monotonicClockMs = { monotonicMs.get() },
                )
            try {
                controller.playEntry(
                    entry = samplePodcastEntry(id = "ep-sleep", duration = "30:00"),
                    sourceUriOrPath = "https://cdn.example.com/ep-sleep.mp3",
                    speed = 1.0f,
                    skipSilenceEnabled = false,
                )
                controller.cancelAutoTickerForTest()
                controller.setSleepTimerMode(SleepTimerMode.Countdown(60))
                assertEquals(60, controller.state.value.sleepTimerRemainingSec)

                // Simulate 4.3s Binder/Doze stall before single tick -> drops directly to 56s!
                monotonicMs.addAndGet(4_300L)
                assertTrue(controller.advanceSingleTick(tickCount = 1))
                assertEquals(56, controller.state.value.sleepTimerRemainingSec)

                // Pause for 10 minutes -> remaining time stays frozen at 56s!
                controller.togglePlayPause()
                assertFalse(controller.state.value.isPlaying)
                monotonicMs.addAndGet(10 * 60_000L)

                // Resume -> deadline re-armed for remaining 55_700ms; 5.7s later -> 50s left
                controller.togglePlayPause()
                controller.cancelAutoTickerForTest()
                monotonicMs.addAndGet(5_700L)
                assertTrue(controller.advanceSingleTick(tickCount = 2))
                assertEquals(50, controller.state.value.sleepTimerRemainingSec)

                // Reach deadline -> stops immediately and resets sleep timer to Off
                monotonicMs.addAndGet(50_000L)
                assertFalse(controller.advanceSingleTick(tickCount = 3))
                assertFalse(controller.state.value.isPlaying)
                assertEquals(SleepTimerMode.Off, controller.state.value.sleepTimerMode)
                assertNull(controller.state.value.sleepTimerRemainingSec)

                // Setting countdown while paused preserves full remaining time across 5m pause
                controller.setSleepTimerMode(SleepTimerMode.Countdown(120))
                assertEquals(120, controller.state.value.sleepTimerRemainingSec)
                monotonicMs.addAndGet(5 * 60_000L)
                controller.togglePlayPause()
                controller.cancelAutoTickerForTest()
                monotonicMs.addAndGet(10_000L)
                assertTrue(controller.advanceSingleTick(tickCount = 4))
                assertEquals(110, controller.state.value.sleepTimerRemainingSec)

                // External suppression freezes countdown until focus returns
                backend.emitPlayState(
                    isPlaying = false,
                    isBuffering = false,
                    positionMs = 20_000L,
                    durationMs = 1_800_000L,
                    isSuppressed = true,
                )
                monotonicMs.addAndGet(5 * 60_000L)
                backend.emitPlayState(
                    isPlaying = true,
                    isBuffering = false,
                    positionMs = 20_000L,
                    durationMs = 1_800_000L,
                    isSuppressed = false,
                )
                controller.cancelAutoTickerForTest()
                monotonicMs.addAndGet(5_000L)
                assertTrue(controller.advanceSingleTick(tickCount = 5))
                assertEquals(105, controller.state.value.sleepTimerRemainingSec)

                // handleCastPlaybackRejected freezes countdown and clears backendSuppressed
                controller.handleCastPlaybackRejected("Local file cannot be cast")
                assertFalse(controller.state.value.isPlaying)
                assertFalse(controller.isBackendSuppressed)
                assertEquals(105, controller.state.value.sleepTimerRemainingSec)
                monotonicMs.addAndGet(5 * 60_000L)
                controller.togglePlayPause()
                controller.cancelAutoTickerForTest()
                monotonicMs.addAndGet(5_000L)
                assertTrue(controller.advanceSingleTick(tickCount = 6))
                assertEquals(100, controller.state.value.sleepTimerRemainingSec)
            } finally {
                controller.releaseController()
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    // --- Fix 8 (P1): Pausing while buffering clears spinner & allows dismissal ---

    @Test
    fun `Fix 8 - pausing while buffering clears isBuffering in controller and Media3AudioBackend`() {
        val mainDispatcher = InlineEventLoopDispatcher(Thread.currentThread())
        val parentScope = CoroutineScope(SupervisorJob() + mainDispatcher)
        val harness = ControllableSessionClientHarness(durationMs = 600_000L)
        val backend =
            Media3AudioBackend(
                appContext = null,
                allowedLocalDirs = listOf(tempDir),
                parentScope = parentScope,
                mainDispatcher = mainDispatcher,
                uriResolver = { null },
                customClientConnector = { Futures.immediateFuture(harness) },
            )
        val controller = PodcastPlayerController(scope = parentScope, backend = backend)
        try {
            controller.playEntry(
                entry = samplePodcastEntry(id = "ep-buf", duration = "10:00"),
                sourceUriOrPath = "https://cdn.example.com/ep-buf.mp3",
                speed = 1.0f,
                skipSilenceEnabled = false,
            )
            mainDispatcher.drainQueue()
            assertTrue(controller.state.value.isPlaying)
            assertTrue(controller.state.value.isBuffering)

            // Pause while still buffering -> clears both isPlaying and isBuffering immediately
            controller.togglePlayPause()
            mainDispatcher.drainQueue()
            assertFalse(controller.state.value.isPlaying)
            assertFalse(controller.state.value.isBuffering)

            // Even if ExoPlayer emits STATE_BUFFERING while playWhenReady == false, isBuffering
            // stays false
            harness.currentMediaId = "ep-buf"
            harness.playWhenReady = false
            harness.playbackState = Player.STATE_BUFFERING
            harness.notifyPlaybackStateChanged(Player.STATE_BUFFERING)
            assertFalse(controller.state.value.isPlaying)
            assertFalse(controller.state.value.isBuffering)
        } finally {
            controller.releaseController()
            closeInlineScope(parentScope, mainDispatcher)
        }
    }

    // --- Fix 9 (P2): Settings default speed does not overwrite custom-speed podcast ---

    @Test
    fun `Fix 9 - changing global default speed preserves custom speed on active podcast but updates default-speed podcast`() =
        runTest {
            val env = TestRocheEnv(tempDir, "fix9_speed.preferences_pb")
            val playerScope =
                CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
            val backend = RecordingTestBackend()
            try {
                val dao = env.database.dao()
                dao.upsertFeed(
                    FeedRow(
                        id = "f-custom",
                        title = "Custom Speed Show",
                        url = "https://custom.example/rss",
                        feedType = "podcast",
                        customPlaybackSpeed = 1.8f,
                    )
                )
                dao.upsertFeed(
                    FeedRow(
                        id = "f-default",
                        title = "Default Speed Show",
                        url = "https://default.example/rss",
                        feedType = "podcast",
                        customPlaybackSpeed = null,
                    )
                )
                dao.upsertItem(
                    sampleAudioItemRow(
                        id = "ep-custom",
                        feedId = "f-custom",
                        feedTitle = "Custom Speed Show",
                        title = "Custom Ep",
                        audioUrl = "https://cdn.example.com/custom.mp3",
                        duration = "20:00",
                    )
                )
                dao.upsertItem(
                    sampleAudioItemRow(
                        id = "ep-default",
                        feedId = "f-default",
                        feedTitle = "Default Speed Show",
                        title = "Default Ep",
                        audioUrl = "https://cdn.example.com/default.mp3",
                        duration = "20:00",
                    )
                )
                val orchestrator = PodcastPlaybackOrchestrator(env.repository, env.settings)
                val controller =
                    createManagedPlayerController(
                        scope = playerScope,
                        repository = env.repository,
                        settingsRepository = env.settings,
                        orchestrator = orchestrator,
                        playerBackend = backend,
                    )

                // Active podcast has customPlaybackSpeed = 1.8x
                assertTrue(orchestrator.playAudioEntry(controller, "ep-custom"))
                controller.cancelAutoTickerForTest()
                assertEquals(1.8f, controller.state.value.playbackSpeed, 1e-3f)

                // Changing Settings "Default Playback Speed" -> updates global default to 1.25x
                // WITHOUT mutating active custom-speed podcast!
                orchestrator.performSetPlaybackSpeed(
                    playerController = controller,
                    speed = 1.25f,
                    applyToCurrentPodcast = false,
                )
                assertEquals(1.25f, env.settings.settings.first().defaultPlaybackSpeed, 1e-3f)
                assertEquals(1.8f, controller.state.value.playbackSpeed, 1e-3f)

                // Active podcast using global default speed -> Settings default speed updates live
                // speed
                assertTrue(orchestrator.playAudioEntry(controller, "ep-default"))
                controller.cancelAutoTickerForTest()
                assertEquals(1.25f, controller.state.value.playbackSpeed, 1e-3f)
                orchestrator.performSetPlaybackSpeed(
                    playerController = controller,
                    speed = 1.5f,
                    applyToCurrentPodcast = false,
                )
                assertEquals(1.5f, env.settings.settings.first().defaultPlaybackSpeed, 1e-3f)
                assertEquals(1.5f, controller.state.value.playbackSpeed, 1e-3f)
                controller.releaseController()
            } finally {
                playerScope.coroutineContext[Job]?.cancelAndJoin()
                env.close()
            }
        }

    // --- Fix 10 (P2): Remote PeerSync deletion of active episode closes FullscreenPlayer ---

    @Test
    fun `Fix 10 - remote PeerSync deletion of active episode stops playback and closes FullscreenPlayer and modals`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher()
            Dispatchers.setMain(testDispatcher)
            var env: TestRocheEnv? = null
            var vm: MainViewModel? = null
            try {
                val createdEnv =
                    TestRocheEnv(
                        tempDir = tempDir,
                        prefsFileName = "fix10_sync_del.preferences_pb",
                        dispatchers = testDispatchers(testDispatcher),
                    )
                env = createdEnv
                val backend = RecordingTestBackend()
                val createdVm =
                    MainViewModel(
                        createdEnv.repository,
                        createdEnv.settings,
                        playerBackend = backend,
                    )
                vm = createdVm
                createdEnv.database
                    .dao()
                    .upsertFeed(
                        FeedRow(
                            id = "f-del",
                            title = "PeerSync Show",
                            url = "https://sync.example/rss",
                            feedType = "podcast",
                        )
                    )
                createdEnv.database
                    .dao()
                    .upsertItem(
                        sampleAudioItemRow(
                            id = "ep-remote-del",
                            feedId = "f-del",
                            feedTitle = "PeerSync Show",
                            title = "Remotely Deleted Episode",
                            audioUrl = "https://cdn.example.com/remote-del.mp3",
                            duration = "20:00",
                        )
                    )
                createdVm.dispatch(
                    MainAction.PlayAudioEntry("ep-remote-del", openFullscreen = true)
                )
                createdVm.playerState.first {
                    it.currentEntryId == "ep-remote-del" && !it.isBuffering
                }
                createdVm.navBackStack.first { it.isPlayerFullscreenOpen }
                createdVm.playerController.cancelAutoTickerForTest()
                createdVm.dispatch(MainAction.SelectPlayerDrawerTab(PlayerDrawerTab.UP_NEXT))
                assertTrue(
                    createdVm.transientState.value.activeModal is ActiveModalSheet.PlayerDrawer
                )

                // Simulate remote PeerSync deleting the entry in Room
                createdEnv.database.dao().deleteEntryCascade("ep-remote-del")

                createdVm.playerState.first { !it.hasActiveEpisode }
                createdVm.navBackStack.first { !it.isPlayerFullscreenOpen }
                createdVm.transientState.first { it.activeModal == null }
                assertNull(createdVm.playerState.value.currentEntryId)
                assertFalse(createdVm.navBackStack.value.isPlayerFullscreenOpen)
                assertNull(createdVm.transientState.value.activeModal)
            } finally {
                vm?.playerController?.releaseController()
                vm?.viewModelScope?.coroutineContext?.get(Job)?.cancelAndJoin()
                env?.close()
                Dispatchers.resetMain()
            }
        }

    // --- Test helpers ---

    private fun closeInlineScope(scope: CoroutineScope, dispatcher: InlineEventLoopDispatcher) {
        val job = scope.coroutineContext[Job] ?: return
        job.cancel()
        val deadlineNanos = System.nanoTime() + 5_000_000_000L
        while (!job.isCompleted && System.nanoTime() < deadlineNanos) {
            dispatcher.drainQueue()
            if (!job.isCompleted) Thread.sleep(1L)
        }
        dispatcher.drainQueue()
        assertTrue(job.isCompleted, "InlineEventLoopDispatcher scope failed to complete")
    }

    private fun createOfflineAudioFile(cacheDir: File, entryId: String): File {
        val audioFile =
            checkNotNull(
                MediaStorageLayout(cacheDir).audioEnclosureFile(entryId, createParent = true)
            )
        audioFile.writeBytes(byteArrayOf(0x49, 0x44, 0x33, 0x03))
        return audioFile
    }

    private fun sampleAudioItemRow(
        id: String,
        feedId: String?,
        feedTitle: String,
        title: String,
        audioUrl: String,
        duration: String,
    ): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = feedTitle,
            title = title,
            url = "https://pod.example/$id",
            author = null,
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = "audio",
            status = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-06-01T10:00:00Z",
            createdAt = "2026-06-01T10:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = duration,
            audioUrl = audioUrl,
        )

    private fun samplePodcastEntry(
        id: String,
        duration: String? = "10:00",
        readProgress: Double = 0.0,
        status: ItemStatus = ItemStatus.UNREAD,
        isFinished: Boolean = false,
        entryKind: EntryKind = EntryKind.PODCAST_EPISODE,
    ): InboxEntry =
        InboxEntry(
            id = id,
            feedId = "f-1",
            feedTitle = "Test Podcast",
            title = "Episode $id",
            url = "https://pod.example.com/$id",
            author = "Host",
            summary = "Summary",
            contentText = null,
            contentHtml = null,
            contentType = ContentType.AUDIO,
            status = status,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-06-01T12:00:00Z",
            createdAt = "2026-06-01T12:00:00Z",
            readProgress = readProgress,
            thumbnailMediaId = null,
            duration = duration,
            tags = emptyList(),
            audioUrl = "https://cdn.example.com/$id.mp3",
            isFinished = isFinished,
            entryKind = entryKind,
        )

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private class TestPlaybackException(message: String, errorCode: Int) :
        PlaybackException(message, null, errorCode, Bundle.EMPTY, 0L)

    private class RecordingTestBackend(
        private val autoPrepare: Boolean = true,
        private val echoSeekSynchronously: Boolean = false,
    ) : AudioPlayerBackend {
        val loadRequests = CopyOnWriteArrayList<AudioLoadRequest>()
        val loadRequestsFlow = MutableStateFlow<List<AudioLoadRequest>>(emptyList())
        val seekCalls = CopyOnWriteArrayList<Long>()
        val playCalls = AtomicInteger(0)
        val pauseCalls = AtomicInteger(0)
        @Volatile var simulatedPositionMs: Long = 0L
        @Volatile var remotePlaybackActive: Boolean = false
        @Volatile private var listener: AudioBackendListener? = null

        override fun bindListener(listener: AudioBackendListener?) {
            this.listener = listener
        }

        override fun loadAndPlay(request: AudioLoadRequest) {
            loadRequests += request
            loadRequestsFlow.value = loadRequests.toList()
            simulatedPositionMs = request.initialPositionMs
            if (autoPrepare) {
                listener?.onPrepared(request.fallbackDurationMs)
            }
        }

        override fun play() {
            playCalls.incrementAndGet()
        }

        override fun pause() {
            pauseCalls.incrementAndGet()
        }

        override fun seekTo(positionMs: Long) {
            simulatedPositionMs = positionMs
            seekCalls += positionMs
            if (echoSeekSynchronously) {
                listener?.onPositionSeeked(positionMs)
            }
        }

        override fun setSpeed(speed: Float) = Unit

        override fun isRemotePlaybackActive(): Boolean = remotePlaybackActive

        override fun currentPositionMs(): Long = simulatedPositionMs

        override fun release() = Unit

        fun emitPrepared(durationMs: Long) {
            listener?.onPrepared(durationMs)
        }

        fun emitPlayState(
            isPlaying: Boolean,
            isBuffering: Boolean,
            positionMs: Long,
            durationMs: Long,
            isSuppressed: Boolean,
        ) {
            simulatedPositionMs = positionMs
            listener?.onPlayStateChanged(
                isPlaying = isPlaying,
                isBuffering = isBuffering,
                positionMs = positionMs,
                durationMs = durationMs,
                isSuppressed = isSuppressed,
            )
        }
    }

    private class InlineEventLoopDispatcher(private val mainThread: Thread) :
        CoroutineDispatcher() {
        private val queue = ConcurrentLinkedQueue<Runnable>()

        override fun isDispatchNeeded(context: CoroutineContext): Boolean =
            Thread.currentThread() !== mainThread

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.add(block)
        }

        fun drainQueue() {
            while (true) {
                val next = queue.poll() ?: break
                next.run()
            }
        }
    }

    private class ControllableSessionClientHarness(private val durationMs: Long) :
        Media3SessionClient {
        val pauseCalls = AtomicInteger(0)
        private val listeners = CopyOnWriteArrayList<Player.Listener>()
        var playbackState: Int = Player.STATE_BUFFERING
        var playWhenReady: Boolean = false
        var suppressionReason: Int = Player.PLAYBACK_SUPPRESSION_REASON_NONE
        var mediaItemCount: Int = 1
        var currentPositionMs: Long = 0L
        var currentMediaId: String = ""
        var playerError: PlaybackException? = null

        override val player: ExoPlayer =
            Proxy.newProxyInstance(
                ExoPlayer::class.java.classLoader,
                arrayOf(ExoPlayer::class.java),
            ) { proxy, method, args ->
                handleCall(proxy, method.name, method.returnType, args)
            } as ExoPlayer

        override fun sendSkipSilence(enabled: Boolean) = Unit

        override fun sendHasNextQueued(hasNext: Boolean) = Unit

        override fun sendStopAndRelease() {
            playWhenReady = false
        }

        override fun disconnect() = Unit

        fun notifyPlaybackStateChanged(state: Int) {
            listeners.forEach { it.onPlaybackStateChanged(state) }
        }

        fun notifySuppressionReasonChanged(reason: Int) {
            listeners.forEach { it.onPlaybackSuppressionReasonChanged(reason) }
        }

        fun notifyPlayerError(error: PlaybackException) {
            listeners.forEach { it.onPlayerError(error) }
        }

        fun notifyPositionSeeked() {
            val pos =
                Player.PositionInfo(
                    null,
                    0,
                    buildCurrentMediaItem(),
                    null,
                    0,
                    currentPositionMs,
                    currentPositionMs,
                    -1,
                    -1,
                )
            listeners.forEach {
                it.onPositionDiscontinuity(pos, pos, Player.DISCONTINUITY_REASON_SEEK)
            }
        }

        private fun buildCurrentMediaItem(): MediaItem? =
            currentMediaId
                .takeIf { it.isNotBlank() }
                ?.let { MediaItem.Builder().setMediaId(it).build() }

        private fun handleCall(
            proxy: Any,
            name: String,
            returnType: Class<*>,
            args: Array<out Any?>?,
        ): Any? {
            if (handleMutatingCall(name, args)) return null
            return handleQueryCall(proxy, name, returnType, args)
        }

        private fun handleMutatingCall(name: String, args: Array<out Any?>?): Boolean =
            when (name) {
                "addListener" -> applyListenerMutation(args, add = true)
                "removeListener" -> applyListenerMutation(args, add = false)
                "pause" -> applyPause()
                "play" -> applyPlayWhenReady(true)
                "setPlayWhenReady" -> applyPlayWhenReady(args?.firstOrNull() as? Boolean ?: false)
                "setMediaItem" -> applySetMediaItem(args)
                "seekTo" -> applySeekTo(args)
                "setPlaybackParameters" -> args?.firstOrNull() is PlaybackParameters
                else -> false
            }

        private fun applyPause(): Boolean {
            pauseCalls.incrementAndGet()
            playWhenReady = false
            return true
        }

        private fun applyPlayWhenReady(value: Boolean): Boolean {
            playWhenReady = value
            return true
        }

        private fun applyListenerMutation(args: Array<out Any?>?, add: Boolean): Boolean {
            val listener = args?.firstOrNull() as? Player.Listener
            if (listener != null) {
                if (add) listeners.add(listener) else listeners.remove(listener)
            }
            return true
        }

        private fun applySetMediaItem(args: Array<out Any?>?): Boolean {
            mediaItemCount = 1
            (args?.firstOrNull() as? MediaItem)?.mediaId?.let { currentMediaId = it }
            val startPos = args?.getOrNull(1) as? Long
            if (startPos != null) currentPositionMs = startPos
            return true
        }

        private fun applySeekTo(args: Array<out Any?>?): Boolean {
            val pos = args?.firstOrNull() as? Long
            if (pos != null) currentPositionMs = pos
            return true
        }

        private fun computeIsPlaying(): Boolean =
            playWhenReady &&
                playbackState == Player.STATE_READY &&
                suppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE

        private fun handleQueryCall(
            proxy: Any,
            name: String,
            returnType: Class<*>,
            args: Array<out Any?>?,
        ): Any? =
            when (name) {
                "getPlayWhenReady" -> playWhenReady
                "isPlaying" -> computeIsPlaying()
                "getDuration" -> durationMs
                "getCurrentPosition" -> currentPositionMs
                "getMediaItemCount" -> mediaItemCount
                "getPlaybackState" -> playbackState
                "getPlaybackSuppressionReason" -> suppressionReason
                "getCurrentMediaItem" -> buildCurrentMediaItem()
                "getPlayerError" -> playerError
                else -> handleObjectOrDefault(proxy, name, returnType, args)
            }

        private fun handleObjectOrDefault(
            proxy: Any,
            name: String,
            returnType: Class<*>,
            args: Array<out Any?>?,
        ): Any? =
            when (name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "ControllableFakeExoPlayer"
                else -> defaultReturn(returnType)
            }

        private fun defaultReturn(type: Class<*>): Any? =
            when (type) {
                Boolean::class.javaPrimitiveType -> false
                Int::class.javaPrimitiveType -> 0
                Long::class.javaPrimitiveType -> 0L
                Float::class.javaPrimitiveType -> 0f
                Double::class.javaPrimitiveType -> 0.0
                else -> null
            }
    }
}
