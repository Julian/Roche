package com.grayvines.roche.playback

import android.content.Intent
import android.view.KeyEvent
import androidx.media3.common.C
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.CommandButton
import com.google.common.util.concurrent.Futures
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.local.AudioQueuePlacement
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.ui.player.PlaybackFeatureController
import com.grayvines.roche.ui.player.PlaybackHostCallbacks
import com.grayvines.roche.ui.shell.MainAction
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class AudioMediaButtonAndCategoryTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `AudioMediaCategory classifies songs as MUSIC and all other kinds as SPOKEN_WORD`() {
        assertEquals(AudioMediaCategory.MUSIC, AudioMediaCategory.fromEntryKind(EntryKind.SONG))
        listOf(
                EntryKind.PODCAST_EPISODE,
                EntryKind.ARTICLE,
                EntryKind.VIDEO,
                EntryKind.PAPER,
                EntryKind.ALBUM,
                EntryKind.PODCAST,
            )
            .forEach { kind ->
                assertEquals(
                    AudioMediaCategory.SPOKEN_WORD,
                    AudioMediaCategory.fromEntryKind(kind),
                    "Expected SPOKEN_WORD for $kind",
                )
            }

        assertEquals(AudioMediaCategory.MUSIC, AudioMediaCategory.fromWireValueOrDefault("music"))
        assertEquals(AudioMediaCategory.MUSIC, AudioMediaCategory.fromWireValueOrDefault(" MUSIC "))
        assertEquals(
            AudioMediaCategory.SPOKEN_WORD,
            AudioMediaCategory.fromWireValueOrDefault("spoken_word"),
        )
        assertEquals(AudioMediaCategory.SPOKEN_WORD, AudioMediaCategory.fromWireValueOrDefault(""))
        assertEquals(
            AudioMediaCategory.SPOKEN_WORD,
            AudioMediaCategory.fromWireValueOrDefault(null),
        )
        assertEquals(
            AudioMediaCategory.SPOKEN_WORD,
            AudioMediaCategory.fromWireValueOrDefault("unknown"),
        )
    }

    @Test
    fun `resolveTransportSkipAction routes podcast skips to seek and music skips to track controls`() {
        assertEquals(
            MediaButtonDispatchAction.SEEK_FORWARD,
            resolveTransportSkipAction(
                AudioMediaCategory.SPOKEN_WORD,
                SkipDirection.NEXT,
                hasNextQueuedAudio = false,
            ),
        )
        assertEquals(
            MediaButtonDispatchAction.SEEK_FORWARD,
            resolveTransportSkipAction(
                AudioMediaCategory.SPOKEN_WORD,
                SkipDirection.NEXT,
                hasNextQueuedAudio = true,
            ),
        )
        assertEquals(
            MediaButtonDispatchAction.SEEK_BACK,
            resolveTransportSkipAction(
                AudioMediaCategory.SPOKEN_WORD,
                SkipDirection.PREVIOUS,
                hasNextQueuedAudio = false,
            ),
        )
        assertEquals(
            MediaButtonDispatchAction.SKIP_TO_NEXT,
            resolveTransportSkipAction(
                AudioMediaCategory.MUSIC,
                SkipDirection.NEXT,
                hasNextQueuedAudio = true,
            ),
        )
        assertEquals(
            MediaButtonDispatchAction.CONSUME_NO_OP,
            resolveTransportSkipAction(
                AudioMediaCategory.MUSIC,
                SkipDirection.NEXT,
                hasNextQueuedAudio = false,
            ),
        )
        assertEquals(
            MediaButtonDispatchAction.RESTART_TRACK,
            resolveTransportSkipAction(
                AudioMediaCategory.MUSIC,
                SkipDirection.PREVIOUS,
                hasNextQueuedAudio = false,
            ),
        )
    }

    @Test
    fun `resolveMediaKeyEventAction handles NEXT and PREVIOUS once on DOWN and passes through other keys`() {
        assertEquals(
            MediaButtonDispatchAction.SEEK_FORWARD,
            resolveMediaKeyEventAction(
                keyCode = KeyEvent.KEYCODE_MEDIA_NEXT,
                action = KeyEvent.ACTION_DOWN,
                repeatCount = 0,
                category = AudioMediaCategory.SPOKEN_WORD,
                hasNextQueuedAudio = false,
            ),
        )
        assertEquals(
            MediaButtonDispatchAction.CONSUME_NO_OP,
            resolveMediaKeyEventAction(
                keyCode = KeyEvent.KEYCODE_MEDIA_NEXT,
                action = KeyEvent.ACTION_UP,
                repeatCount = 0,
                category = AudioMediaCategory.SPOKEN_WORD,
                hasNextQueuedAudio = false,
            ),
        )
        assertEquals(
            MediaButtonDispatchAction.CONSUME_NO_OP,
            resolveMediaKeyEventAction(
                keyCode = KeyEvent.KEYCODE_MEDIA_NEXT,
                action = KeyEvent.ACTION_DOWN,
                repeatCount = 1,
                category = AudioMediaCategory.SPOKEN_WORD,
                hasNextQueuedAudio = false,
            ),
        )
        assertEquals(
            MediaButtonDispatchAction.RESTART_TRACK,
            resolveMediaKeyEventAction(
                keyCode = KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                action = KeyEvent.ACTION_DOWN,
                repeatCount = 0,
                category = AudioMediaCategory.MUSIC,
                hasNextQueuedAudio = false,
            ),
        )
        assertEquals(
            MediaButtonDispatchAction.CONSUME_NO_OP,
            resolveMediaKeyEventAction(
                keyCode = KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                action = KeyEvent.ACTION_UP,
                repeatCount = 0,
                category = AudioMediaCategory.MUSIC,
                hasNextQueuedAudio = false,
            ),
        )

        listOf(
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
                KeyEvent.KEYCODE_MEDIA_REWIND,
                KeyEvent.KEYCODE_MEDIA_PLAY,
                KeyEvent.KEYCODE_MEDIA_PAUSE,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            )
            .forEach { passKey ->
                assertEquals(
                    MediaButtonDispatchAction.PASS_THROUGH,
                    resolveMediaKeyEventAction(
                        keyCode = passKey,
                        action = KeyEvent.ACTION_DOWN,
                        repeatCount = 0,
                        category = AudioMediaCategory.SPOKEN_WORD,
                        hasNextQueuedAudio = true,
                    ),
                )
            }
    }

    @Test
    fun `HeadsetHookMultiTapTracker distinguishes 1x 2x 3x 4x taps long-press isCanceled and cancel`() {
        val scheduler = FakeDelayedTaskScheduler()
        var category = AudioMediaCategory.SPOKEN_WORD
        var hasNext = false
        val fired = ArrayList<MediaButtonDispatchAction>()
        val tracker =
            HeadsetHookMultiTapTracker(
                scheduler = scheduler,
                categoryProvider = { category },
                hasNextProvider = { hasNext },
                onAction = fired::add,
                timeoutMs = 300L,
            )

        // 1x tap: timer arms on ACTION_UP, fires TOGGLE_PLAY_PAUSE after 300ms
        assertTrue(tracker.onKeyEvent(KeyEvent.ACTION_DOWN, 0))
        assertFalse(scheduler.hasPendingTasks())
        assertTrue(tracker.onKeyEvent(KeyEvent.ACTION_UP, 0))
        assertTrue(scheduler.hasPendingTasks())
        assertTrue(fired.isEmpty())
        scheduler.advanceBy(300L)
        assertEquals(listOf(MediaButtonDispatchAction.TOGGLE_PLAY_PAUSE), fired)
        fired.clear()

        // 2x tap on SPOKEN_WORD with empty queue -> SEEK_FORWARD after 300ms
        assertTrue(tracker.onKeyEvent(KeyEvent.ACTION_DOWN, 0))
        assertTrue(tracker.onKeyEvent(KeyEvent.ACTION_UP, 0))
        scheduler.advanceBy(150L)
        assertTrue(fired.isEmpty())
        assertTrue(tracker.onKeyEvent(KeyEvent.ACTION_DOWN, 0))
        assertTrue(tracker.onKeyEvent(KeyEvent.ACTION_UP, 0))
        scheduler.advanceBy(299L)
        assertTrue(fired.isEmpty())
        scheduler.advanceBy(1L)
        assertEquals(listOf(MediaButtonDispatchAction.SEEK_FORWARD), fired)
        fired.clear()

        // 3x tap on SPOKEN_WORD -> SEEK_BACK after 300ms
        repeat(3) {
            assertTrue(tracker.onKeyEvent(KeyEvent.ACTION_DOWN, 0))
            assertTrue(tracker.onKeyEvent(KeyEvent.ACTION_UP, 0))
            scheduler.advanceBy(100L)
        }
        assertTrue(fired.isEmpty())
        scheduler.advanceBy(200L)
        assertEquals(listOf(MediaButtonDispatchAction.SEEK_BACK), fired)
        fired.clear()

        // 4+ rapid taps collapse into a single PREVIOUS (never firing a spurious pause)
        repeat(4) {
            assertTrue(tracker.onKeyEvent(KeyEvent.ACTION_DOWN, 0))
            assertTrue(tracker.onKeyEvent(KeyEvent.ACTION_UP, 0))
            scheduler.advanceBy(80L)
        }
        scheduler.advanceBy(300L)
        assertEquals(listOf(MediaButtonDispatchAction.SEEK_BACK), fired)
        fired.clear()

        // MUSIC with empty queue: 2x -> CONSUME_NO_OP, 3x -> RESTART_TRACK
        category = AudioMediaCategory.MUSIC
        hasNext = false
        repeat(2) {
            assertTrue(tracker.onKeyEvent(KeyEvent.ACTION_DOWN, 0))
            assertTrue(tracker.onKeyEvent(KeyEvent.ACTION_UP, 0))
        }
        scheduler.advanceBy(300L)
        assertEquals(listOf(MediaButtonDispatchAction.CONSUME_NO_OP), fired)
        fired.clear()

        // MUSIC with queued track: 2x -> SKIP_TO_NEXT, 4x -> single RESTART_TRACK
        hasNext = true
        repeat(2) {
            assertTrue(tracker.onKeyEvent(KeyEvent.ACTION_DOWN, 0))
            assertTrue(tracker.onKeyEvent(KeyEvent.ACTION_UP, 0))
        }
        scheduler.advanceBy(300L)
        assertEquals(listOf(MediaButtonDispatchAction.SKIP_TO_NEXT), fired)
        fired.clear()

        repeat(4) {
            assertTrue(tracker.onKeyEvent(KeyEvent.ACTION_DOWN, 0))
            assertTrue(tracker.onKeyEvent(KeyEvent.ACTION_UP, 0))
        }
        scheduler.advanceBy(300L)
        assertEquals(listOf(MediaButtonDispatchAction.RESTART_TRACK), fired)
        fired.clear()

        // Long-press held 400ms (> 300ms timeout) before repeatCount=1 NEVER fires play/pause
        assertTrue(tracker.onKeyEvent(KeyEvent.ACTION_DOWN, 0))
        scheduler.advanceBy(400L)
        assertTrue(fired.isEmpty())
        assertFalse(tracker.onKeyEvent(KeyEvent.ACTION_DOWN, 1))
        assertFalse(tracker.onKeyEvent(KeyEvent.ACTION_UP, 0))
        scheduler.advanceBy(1_000L)
        assertTrue(fired.isEmpty())

        // OS-canceled key event (isCanceled = true) resets state and passes through
        assertTrue(tracker.onKeyEvent(KeyEvent.ACTION_DOWN, 0))
        assertFalse(tracker.onKeyEvent(KeyEvent.ACTION_UP, 0, isCanceled = true))
        scheduler.advanceBy(1_000L)
        assertTrue(fired.isEmpty())

        // cancel() drops any pending tap sequence
        assertTrue(tracker.onKeyEvent(KeyEvent.ACTION_DOWN, 0))
        assertTrue(tracker.onKeyEvent(KeyEvent.ACTION_UP, 0))
        tracker.cancel()
        scheduler.advanceBy(1_000L)
        assertTrue(fired.isEmpty())
    }

    @Test
    fun `dispatchMediaButtonKeyEvent guards non-media intents null key events and empty media items`() {
        val scheduler = FakeDelayedTaskScheduler()
        val delegate = RecordingTransportPlayer()
        val fired = ArrayList<MediaButtonDispatchAction>()
        val tracker =
            HeadsetHookMultiTapTracker(
                scheduler = scheduler,
                categoryProvider = { AudioMediaCategory.SPOKEN_WORD },
                hasNextProvider = { false },
                onAction = fired::add,
                timeoutMs = 300L,
            )

        // Wrong intent action passes through
        assertFalse(
            dispatchMediaButtonKeyEvent(
                intentAction = "com.example.OTHER",
                keyCode = KeyEvent.KEYCODE_MEDIA_NEXT,
                keyAction = KeyEvent.ACTION_DOWN,
                repeatCount = 0,
                isCanceled = false,
                player = delegate.player,
                category = AudioMediaCategory.SPOKEN_WORD,
                hasNextQueuedAudio = false,
                headsetHookTracker = tracker,
                onSkipToNextRequested = {},
            )
        )

        // Null KeyEvent passes through
        assertFalse(
            dispatchMediaButtonKeyEvent(
                intentAction = Intent.ACTION_MEDIA_BUTTON,
                keyCode = null,
                keyAction = KeyEvent.ACTION_DOWN,
                repeatCount = 0,
                isCanceled = false,
                player = delegate.player,
                category = AudioMediaCategory.SPOKEN_WORD,
                hasNextQueuedAudio = false,
                headsetHookTracker = tracker,
                onSkipToNextRequested = {},
            )
        )

        // Arm pending tap, then drop mediaItemCount to 0 -> cancels tracker and passes through
        assertTrue(
            dispatchMediaButtonKeyEvent(
                intentAction = Intent.ACTION_MEDIA_BUTTON,
                keyCode = KeyEvent.KEYCODE_HEADSETHOOK,
                keyAction = KeyEvent.ACTION_DOWN,
                repeatCount = 0,
                isCanceled = false,
                player = delegate.player,
                category = AudioMediaCategory.SPOKEN_WORD,
                hasNextQueuedAudio = false,
                headsetHookTracker = tracker,
                onSkipToNextRequested = {},
            )
        )
        assertTrue(
            dispatchMediaButtonKeyEvent(
                intentAction = Intent.ACTION_MEDIA_BUTTON,
                keyCode = KeyEvent.KEYCODE_HEADSETHOOK,
                keyAction = KeyEvent.ACTION_UP,
                repeatCount = 0,
                isCanceled = false,
                player = delegate.player,
                category = AudioMediaCategory.SPOKEN_WORD,
                hasNextQueuedAudio = false,
                headsetHookTracker = tracker,
                onSkipToNextRequested = {},
            )
        )
        assertTrue(scheduler.hasPendingTasks())

        delegate.mediaItemCount = 0
        assertFalse(
            dispatchMediaButtonKeyEvent(
                intentAction = Intent.ACTION_MEDIA_BUTTON,
                keyCode = KeyEvent.KEYCODE_HEADSETHOOK,
                keyAction = KeyEvent.ACTION_DOWN,
                repeatCount = 0,
                isCanceled = false,
                player = delegate.player,
                category = AudioMediaCategory.SPOKEN_WORD,
                hasNextQueuedAudio = false,
                headsetHookTracker = tracker,
                onSkipToNextRequested = {},
            )
        )
        scheduler.advanceBy(1_000L)
        assertTrue(fired.isEmpty())
        assertTrue(delegate.events.isEmpty())
    }

    @Test
    fun `executeMediaButtonDispatchAction handles suppression STATE_IDLE and STATE_ENDED play toggle`() {
        val delegate = RecordingTransportPlayer()
        var skipNextCalls = 0

        assertTrue(
            executeMediaButtonDispatchAction(
                MediaButtonDispatchAction.SEEK_FORWARD,
                delegate.player,
            ) {
                skipNextCalls++
            }
        )
        assertTrue(
            executeMediaButtonDispatchAction(MediaButtonDispatchAction.SEEK_BACK, delegate.player) {
                skipNextCalls++
            }
        )
        assertTrue(
            executeMediaButtonDispatchAction(
                MediaButtonDispatchAction.SKIP_TO_NEXT,
                delegate.player,
            ) {
                skipNextCalls++
            }
        )
        assertTrue(
            executeMediaButtonDispatchAction(
                MediaButtonDispatchAction.RESTART_TRACK,
                delegate.player,
            ) {
                skipNextCalls++
            }
        )
        assertTrue(
            executeMediaButtonDispatchAction(
                MediaButtonDispatchAction.CONSUME_NO_OP,
                delegate.player,
            ) {
                skipNextCalls++
            }
        )
        assertFalse(
            executeMediaButtonDispatchAction(
                MediaButtonDispatchAction.PASS_THROUGH,
                delegate.player,
            ) {
                skipNextCalls++
            }
        )

        // Playing cleanly -> pauses
        delegate.playWhenReady = true
        delegate.playbackState = Player.STATE_READY
        delegate.playbackSuppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_NONE
        assertTrue(
            executeMediaButtonDispatchAction(
                MediaButtonDispatchAction.TOGGLE_PLAY_PAUSE,
                delegate.player,
            ) {}
        )

        // Suppressed (e.g. transient audio focus loss) while playWhenReady=true -> resumes play()
        delegate.playWhenReady = true
        delegate.playbackState = Player.STATE_READY
        delegate.playbackSuppressionReason =
            Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
        assertTrue(
            executeMediaButtonDispatchAction(
                MediaButtonDispatchAction.TOGGLE_PLAY_PAUSE,
                delegate.player,
            ) {}
        )

        // STATE_IDLE -> prepare() then play()
        delegate.playWhenReady = false
        delegate.playbackState = Player.STATE_IDLE
        delegate.playbackSuppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_NONE
        assertTrue(
            executeMediaButtonDispatchAction(
                MediaButtonDispatchAction.TOGGLE_PLAY_PAUSE,
                delegate.player,
            ) {}
        )

        // STATE_ENDED -> seekToDefaultPosition() then play()
        delegate.playWhenReady = true
        delegate.playbackState = Player.STATE_ENDED
        assertTrue(
            executeMediaButtonDispatchAction(
                MediaButtonDispatchAction.TOGGLE_PLAY_PAUSE,
                delegate.player,
            ) {}
        )

        assertEquals(1, skipNextCalls)
        assertEquals(
            listOf(
                "seekForward",
                "seekBack",
                "seekTo:0",
                "pause",
                "play",
                "prepare",
                "play",
                "seekToDefaultPosition",
                "play",
            ),
            delegate.events,
        )
    }

    @Test
    fun `RocheSessionForwardingPlayer adapts available commands and skip dispatch for SPOKEN_WORD vs MUSIC`() {
        val delegate = RecordingTransportPlayer()
        var hasNext = false
        var category = AudioMediaCategory.SPOKEN_WORD
        var smartRewindTarget: Long? = 42_000L
        var skipNextCalls = 0

        val forwarding =
            RocheSessionForwardingPlayer(
                player = delegate.player,
                hasNextProvider = { hasNext },
                mediaCategoryProvider = { category },
                consumeSmartRewindTargetMs = { smartRewindTarget },
                onSkipToNextRequested = { skipNextCalls++ },
                onStopRequested = {},
            )

        // Available-command exposure policy across SPOKEN_WORD vs MUSIC and empty vs queued Up Next
        val spokenSoloCommands =
            resolveSessionAvailableCommandSet(
                baseCommands = emptySet(),
                category = AudioMediaCategory.SPOKEN_WORD,
                hasNextQueuedAudio = false,
            )
        assertTrue(Player.COMMAND_SEEK_TO_NEXT in spokenSoloCommands)
        assertTrue(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM in spokenSoloCommands)
        assertTrue(Player.COMMAND_SEEK_TO_PREVIOUS in spokenSoloCommands)
        assertTrue(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM in spokenSoloCommands)

        val musicSoloCommands =
            resolveSessionAvailableCommandSet(
                baseCommands =
                    setOf(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM),
                category = AudioMediaCategory.MUSIC,
                hasNextQueuedAudio = false,
            )
        assertFalse(Player.COMMAND_SEEK_TO_NEXT in musicSoloCommands)
        assertFalse(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM in musicSoloCommands)
        assertTrue(Player.COMMAND_SEEK_TO_PREVIOUS in musicSoloCommands)
        assertTrue(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM in musicSoloCommands)

        val musicQueuedCommands =
            resolveSessionAvailableCommandSet(
                baseCommands = emptySet(),
                category = AudioMediaCategory.MUSIC,
                hasNextQueuedAudio = true,
            )
        assertTrue(Player.COMMAND_SEEK_TO_NEXT in musicQueuedCommands)
        assertTrue(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM in musicQueuedCommands)
        assertTrue(Player.COMMAND_SEEK_TO_PREVIOUS in musicQueuedCommands)

        // SPOKEN_WORD with empty queue: NEXT & PREVIOUS route to seekForward / seekBack
        forwarding.seekToNext()
        forwarding.seekToNextMediaItem()
        forwarding.seekToPrevious()
        forwarding.seekToPreviousMediaItem()
        forwarding.play()
        assertEquals(0, skipNextCalls)
        assertEquals(
            listOf(
                "seekForward",
                "seekForward",
                "seekBack",
                "seekBack",
                "seekTo:42000",
                "play",
            ),
            delegate.events,
        )
        delegate.events.clear()

        // SPOKEN_WORD with queued next still seeks forward on seekToNext()
        hasNext = true
        forwarding.seekToNext()
        assertEquals(0, skipNextCalls)
        assertEquals(listOf("seekForward"), delegate.events)
        delegate.events.clear()

        // MUSIC with empty queue: seekToNext is no-op, seekToPrevious restarts track
        category = AudioMediaCategory.MUSIC
        hasNext = false
        smartRewindTarget = null

        forwarding.seekToNext()
        forwarding.seekToNextMediaItem()
        forwarding.seekToPrevious()
        forwarding.seekToPreviousMediaItem()
        forwarding.play()
        assertEquals(0, skipNextCalls)
        assertEquals(listOf("seekTo:0", "seekTo:0", "play"), delegate.events)
        delegate.events.clear()

        // MUSIC with queued next: seekToNext routes to onSkipToNextRequested
        hasNext = true
        forwarding.seekToNext()
        forwarding.seekToNextMediaItem()
        assertEquals(2, skipNextCalls)
        assertTrue(delegate.events.isEmpty())
    }

    @Test
    fun `transport button specs and trusted vs public custom session actions enforce category and security boundaries`() {
        val spokenSolo =
            resolveTransportButtonSpecs(AudioMediaCategory.SPOKEN_WORD, hasNextQueuedAudio = false)
        assertEquals(
            listOf(
                TransportButtonSpec(
                    icon = CommandButton.ICON_SKIP_BACK_15,
                    displayName = "Rewind 15s",
                    slot = CommandButton.SLOT_BACK,
                    playerCommand = Player.COMMAND_SEEK_BACK,
                ),
                TransportButtonSpec(
                    icon = CommandButton.ICON_SKIP_FORWARD_30,
                    displayName = "Fast-forward 30s",
                    slot = CommandButton.SLOT_FORWARD,
                    playerCommand = Player.COMMAND_SEEK_FORWARD,
                ),
            ),
            spokenSolo,
        )

        val spokenQueued =
            resolveTransportButtonSpecs(AudioMediaCategory.SPOKEN_WORD, hasNextQueuedAudio = true)
        assertEquals(3, spokenQueued.size)
        assertEquals(
            TransportButtonSpec(
                icon = CommandButton.ICON_NEXT,
                displayName = "Next episode",
                slot = CommandButton.SLOT_OVERFLOW,
                playerCommand = null,
                sessionAction = PodcastPlaybackService.ACTION_SKIP_TO_NEXT_QUEUED,
            ),
            spokenQueued[2],
        )

        val musicSolo =
            resolveTransportButtonSpecs(AudioMediaCategory.MUSIC, hasNextQueuedAudio = false)
        assertEquals(
            listOf(
                TransportButtonSpec(
                    icon = CommandButton.ICON_PREVIOUS,
                    displayName = "Restart track",
                    slot = CommandButton.SLOT_BACK,
                    playerCommand = Player.COMMAND_SEEK_TO_PREVIOUS,
                )
            ),
            musicSolo,
        )

        val musicQueued =
            resolveTransportButtonSpecs(AudioMediaCategory.MUSIC, hasNextQueuedAudio = true)
        assertEquals(
            listOf(
                TransportButtonSpec(
                    icon = CommandButton.ICON_PREVIOUS,
                    displayName = "Restart track",
                    slot = CommandButton.SLOT_BACK,
                    playerCommand = Player.COMMAND_SEEK_TO_PREVIOUS,
                ),
                TransportButtonSpec(
                    icon = CommandButton.ICON_NEXT,
                    displayName = "Next track",
                    slot = CommandButton.SLOT_FORWARD,
                    playerCommand = Player.COMMAND_SEEK_TO_NEXT,
                ),
            ),
            musicQueued,
        )

        // Security boundary: SET_MEDIA_CATEGORY is trusted-only, SKIP_TO_NEXT_QUEUED is public
        assertTrue(
            PodcastPlaybackService.ACTION_SET_MEDIA_CATEGORY in TRUSTED_CUSTOM_SESSION_ACTIONS
        )
        assertFalse(
            PodcastPlaybackService.ACTION_SKIP_TO_NEXT_QUEUED in TRUSTED_CUSTOM_SESSION_ACTIONS
        )
        assertEquals(
            setOf(PodcastPlaybackService.ACTION_SKIP_TO_NEXT_QUEUED),
            PUBLIC_TRANSPORT_SESSION_ACTIONS,
        )
        assertTrue(resolveTrustedCustomSessionActions(isTrustedCaller = false).isEmpty())
        assertEquals(
            setOf(PodcastPlaybackService.ACTION_SKIP_TO_NEXT_QUEUED),
            resolveAllowedCustomSessionActions(isTrustedCaller = false),
        )
        assertFalse(
            isCustomSessionActionAllowed(
                PodcastPlaybackService.ACTION_SET_MEDIA_CATEGORY,
                isTrustedCaller = false,
            )
        )
        assertTrue(
            isCustomSessionActionAllowed(
                PodcastPlaybackService.ACTION_SET_MEDIA_CATEGORY,
                isTrustedCaller = true,
            )
        )
        assertTrue(
            isCustomSessionActionAllowed(
                PodcastPlaybackService.ACTION_SKIP_TO_NEXT_QUEUED,
                isTrustedCaller = false,
            )
        )
    }

    @Test
    fun `orchestrator controller and Media3AudioBackend enforce music-safe defaults smart-rewind suppression and mixed-queue transitions`() =
        runTest {
            val env = TestRocheEnv(tempDir, "music_safe_defaults.preferences_pb")
            try {
                val dao = env.database.dao()
                dao.upsertFeed(
                    FeedRow(
                        id = "pod-feed",
                        title = "Deep Pod",
                        url = "https://pod.example.com/feed.xml",
                        feedType = "podcast",
                        customPlaybackSpeed = 1.75f,
                        skipSilence = true,
                        volumeBoost = VolumeBoost.HEAVY_BOOST.wireValue,
                        skipIntroSecs = 25,
                        skipEndingSecs = 30,
                    ),
                    markDirty = false,
                )
                dao.upsertItem(
                    buildAudioRow("ep-1", "pod-feed", "podcast_episode", "Episode 1"),
                    markDirty = false,
                )
                dao.upsertItem(
                    buildAudioRow("song-1", "pod-feed", "song", "Midnight City"),
                    markDirty = false,
                )
                dao.upsertEntry(
                    checkNotNull(dao.getEntryById("song-1")).copy(kind = EntryKind.SONG.wireValue)
                )
                dao.upsertItem(
                    buildAudioRow("ep-2", "pod-feed", "podcast_episode", "Episode 2"),
                    markDirty = false,
                )
                env.settings.update {
                    it.copy(
                        defaultPlaybackSpeed = 1.5f,
                        skipSilenceEnabled = true,
                        defaultVolumeBoost = VolumeBoost.MEDIUM_BOOST,
                        smartRewindEnabled = true,
                    )
                }
                env.settings.prewarm()
                env.repository.audioQueue.enqueue("ep-1", AudioQueuePlacement.END)
                env.repository.audioQueue.enqueue("song-1", AudioQueuePlacement.END)
                env.repository.audioQueue.enqueue("ep-2", AudioQueuePlacement.END)

                val backend = InspectableCategoryBackend()
                val messages = CopyOnWriteArrayList<String>()
                val orchestrator = PodcastPlaybackOrchestrator(env.repository, env.settings)
                val controller =
                    PodcastPlayerController(
                        scope = backgroundScope,
                        backend = backend,
                        onPlaybackError = { messages.add(it) },
                    )
                controller.hasBackgroundObserver = true

                // 1. Podcast episode starts with podcast settings & SPOKEN_WORD
                assertTrue(orchestrator.playAudioEntry(controller, "ep-1"))
                assertEquals(AudioMediaCategory.SPOKEN_WORD, controller.state.value.mediaCategory)
                assertEquals(1.75f, controller.state.value.playbackSpeed)
                assertTrue(controller.state.value.skipSilenceEnabled)
                assertEquals(VolumeBoost.HEAVY_BOOST, controller.state.value.volumeBoost)
                assertEquals(25_000L, controller.state.value.positionMs)
                assertEquals(AudioMediaCategory.SPOKEN_WORD, backend.lastLoaded?.mediaCategory)
                controller.handleBackendPrepared("ep-1", 600_000L)
                controller.cancelAutoTickerForTest()

                // Smart rewind works for SPOKEN_WORD after a 2-minute pause
                controller.seekToMs(100_000L)
                controller.togglePlayPause(smartRewindEnabled = true, nowEpochMs = 1_000L)
                controller.togglePlayPause(smartRewindEnabled = true, nowEpochMs = 130_000L)
                assertEquals(97_000L, controller.state.value.positionMs)
                controller.cancelAutoTickerForTest()
                messages.clear()

                // 2. Skip to SONG in mixed queue -> music-safe defaults (1.0x, no silence skip,
                //    no boost, no intro/outro trim, MUSIC category), preserving globals
                assertTrue(orchestrator.performSkipToNextQueuedAudio(controller))
                assertEquals("song-1", controller.state.value.currentEntryId)
                assertEquals(AudioMediaCategory.MUSIC, controller.state.value.mediaCategory)
                assertEquals(1.0f, controller.state.value.playbackSpeed)
                assertFalse(controller.state.value.skipSilenceEnabled)
                assertTrue(controller.state.value.globalSkipSilenceEnabled)
                assertEquals(VolumeBoost.OFF, controller.state.value.volumeBoost)
                assertEquals(VolumeBoost.MEDIUM_BOOST, controller.state.value.globalVolumeBoost)
                assertEquals(0L, controller.state.value.positionMs)
                assertEquals(AudioMediaCategory.MUSIC, backend.lastLoaded?.mediaCategory)
                assertEquals(
                    AudioMediaCategory.MUSIC,
                    backend.lastLoaded?.metadata?.mediaCategory,
                )
                assertFalse(messages.any { it.contains("Skipped") })
                controller.handleBackendPrepared("song-1", 240_000L)
                controller.cancelAutoTickerForTest()

                // Song does NOT trigger skip-ending inside outro window
                backend.positionMs = 220_000L
                assertTrue(controller.advanceSingleTick(1))
                assertEquals("song-1", controller.state.value.currentEntryId)

                // Song suppresses smart rewind even after 15-minute pause
                controller.seekToMs(120_000L)
                controller.togglePlayPause(smartRewindEnabled = true, nowEpochMs = 1_000L)
                controller.togglePlayPause(smartRewindEnabled = true, nowEpochMs = 901_000L)
                assertEquals(120_000L, controller.state.value.positionMs)
                controller.cancelAutoTickerForTest()

                // Settings sync & feed settings sync preserve music-safe state
                orchestrator.syncPlayerFromLatestSettings(
                    playerController = controller,
                    fallbackEntries = env.repository.inbox.loadInboxEntriesByIds(listOf("song-1")),
                )
                orchestrator.syncActiveFeedPlaybackSettings(
                    controller,
                    "pod-feed",
                    PodcastFeedSettings(
                        customPlaybackSpeed = 2.0f,
                        skipSilence = true,
                        volumeBoost = VolumeBoost.HEAVY_BOOST,
                        skipIntroSecs = 30,
                        skipEndingSecs = 30,
                    ),
                )
                assertEquals(1.0f, controller.state.value.playbackSpeed)
                assertFalse(controller.state.value.skipSilenceEnabled)
                assertEquals(VolumeBoost.OFF, controller.state.value.volumeBoost)

                // Adjusting speed during a song stays session-only (does not overwrite global/feed)
                orchestrator.performSetPlaybackSpeed(
                    controller,
                    1.25f,
                    applyToCurrentPodcast = true,
                )
                assertEquals(1.25f, controller.state.value.playbackSpeed)
                assertEquals(1.5f, env.settings.settings.first().defaultPlaybackSpeed)
                assertEquals(
                    1.75f,
                    env.repository.feeds.loadFeedPlaybackTarget("pod-feed")?.customPlaybackSpeed,
                )

                // Settings global default speed (applyToCurrentPodcast = false) updates global
                // setting WITHOUT mutating the active song's session speed
                orchestrator.performSetPlaybackSpeed(
                    controller,
                    1.6f,
                    applyToCurrentPodcast = false,
                )
                assertEquals(1.25f, controller.state.value.playbackSpeed)
                assertEquals(1.6f, env.settings.settings.first().defaultPlaybackSpeed)

                // PlaybackFeatureController ignores SetRememberPodcastSpeed while playing a song
                val featureController =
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
                featureController.execute(MainAction.SetRememberPodcastSpeed("pod-feed", false))
                assertEquals(
                    1.75f,
                    env.repository.feeds.loadFeedPlaybackTarget("pod-feed")?.customPlaybackSpeed,
                )

                // Routine sync preserves manual session speed on song; live EntryKind flip
                // SONG -> PODCAST_EPISODE restores feed speed & settings, then back -> 1.0x
                val loadedFeeds =
                    env.repository.domainStreams.playbackAudio(flowOf("song-1")).first().feeds
                val currentSong = checkNotNull(env.repository.inbox.loadInboxEntry("song-1"))
                orchestrator.syncPlayerFromLatestSettings(
                    playerController = controller,
                    fallbackEntries = listOf(currentSong),
                    fallbackFeeds = loadedFeeds,
                )
                assertEquals(1.25f, controller.state.value.playbackSpeed)

                orchestrator.syncPlayerFromLatestSettings(
                    playerController = controller,
                    fallbackEntries =
                        listOf(currentSong.copy(entryKind = EntryKind.PODCAST_EPISODE)),
                    fallbackFeeds = loadedFeeds,
                )
                assertEquals(AudioMediaCategory.SPOKEN_WORD, controller.state.value.mediaCategory)
                assertEquals(1.75f, controller.state.value.playbackSpeed)
                assertTrue(controller.state.value.skipSilenceEnabled)
                assertEquals(VolumeBoost.HEAVY_BOOST, controller.state.value.volumeBoost)

                orchestrator.syncPlayerFromLatestSettings(
                    playerController = controller,
                    fallbackEntries = listOf(currentSong.copy(entryKind = EntryKind.SONG)),
                    fallbackFeeds = loadedFeeds,
                )
                assertEquals(AudioMediaCategory.MUSIC, controller.state.value.mediaCategory)
                assertEquals(1.0f, controller.state.value.playbackSpeed)
                assertFalse(controller.state.value.skipSilenceEnabled)
                assertEquals(VolumeBoost.OFF, controller.state.value.volumeBoost)

                // 3. Skip to next PODCAST_EPISODE -> restores podcast settings & SPOKEN_WORD
                assertTrue(orchestrator.performSkipToNextQueuedAudio(controller))
                assertEquals("ep-2", controller.state.value.currentEntryId)
                assertEquals(AudioMediaCategory.SPOKEN_WORD, controller.state.value.mediaCategory)
                assertEquals(1.75f, controller.state.value.playbackSpeed)
                assertTrue(controller.state.value.skipSilenceEnabled)
                assertEquals(VolumeBoost.HEAVY_BOOST, controller.state.value.volumeBoost)
                assertEquals(25_000L, controller.state.value.positionMs)

                controller.releaseController()
            } finally {
                env.close()
            }
        }

    @Test
    fun `Media3AudioBackend sends mediaCategory before prepare and forwards live category updates`() =
        runTest {
            val sentCategories = CopyOnWriteArrayList<AudioMediaCategory>()
            val delegate = RecordingTransportPlayer()
            val client =
                object : Media3SessionClient {
                    override val player: Player = delegate.player

                    override fun sendSkipSilence(enabled: Boolean) = Unit

                    override fun sendHasNextQueued(hasNext: Boolean) = Unit

                    override fun sendMediaCategory(category: AudioMediaCategory) {
                        sentCategories.add(category)
                        delegate.events.add("sendMediaCategory:${category.wireValue}")
                    }

                    override fun sendStopAndRelease() = Unit

                    override fun disconnect() = Unit
                }
            val immediateMain =
                object : CoroutineDispatcher() {
                    override fun dispatch(context: CoroutineContext, block: Runnable) {
                        block.run()
                    }
                }
            val backend =
                Media3AudioBackend(
                    appContext = null,
                    allowedLocalDirs = emptyList(),
                    parentScope = backgroundScope,
                    mainDispatcher = immediateMain,
                    uriResolver = { null },
                    customClientConnector = { Futures.immediateFuture(client) },
                )

            backend.loadAndPlay(
                AudioLoadRequest(
                    source = "https://cdn.example.com/song.mp3",
                    initialPositionMs = 0L,
                    fallbackDurationMs = 180_000L,
                    speed = 1.0f,
                    mediaCategory = AudioMediaCategory.MUSIC,
                    metadata =
                        AudioPlaybackMetadata(
                            entryId = "song-1",
                            episodeTitle = "Track One",
                            podcastTitle = "Artist",
                            artworkUrl = null,
                            durationMs = 180_000L,
                            mediaCategory = AudioMediaCategory.MUSIC,
                        ),
                )
            )

            val categoryIdx = delegate.events.indexOf("sendMediaCategory:music")
            val prepareIdx = delegate.events.indexOf("prepare")
            assertTrue(categoryIdx >= 0)
            assertTrue(prepareIdx > categoryIdx)

            backend.updateMediaCategory(AudioMediaCategory.SPOKEN_WORD)
            assertEquals(
                listOf(AudioMediaCategory.MUSIC, AudioMediaCategory.SPOKEN_WORD),
                sentCategories,
            )
            assertEquals(AudioMediaCategory.SPOKEN_WORD, backend.lastMediaCategory)
            backend.release()
        }

    @Test
    fun `buildAudioAttributes and buildMedia3Metadata reflect SPOKEN_WORD vs MUSIC`() {
        val speechAttrs = buildAudioAttributes(AudioMediaCategory.SPOKEN_WORD)
        assertEquals(C.USAGE_MEDIA, speechAttrs.usage)
        assertEquals(C.AUDIO_CONTENT_TYPE_SPEECH, speechAttrs.contentType)

        val musicAttrs = buildAudioAttributes(AudioMediaCategory.MUSIC)
        assertEquals(C.USAGE_MEDIA, musicAttrs.usage)
        assertEquals(C.AUDIO_CONTENT_TYPE_MUSIC, musicAttrs.contentType)

        val blankPodcastMeta =
            AudioPlaybackMetadata(
                entryId = "ep-1",
                episodeTitle = "",
                podcastTitle = "",
                artworkUrl = null,
                durationMs = 60_000L,
                mediaCategory = AudioMediaCategory.SPOKEN_WORD,
            )
        val builtPodcast = buildMedia3Metadata(blankPodcastMeta, null)
        assertEquals(MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE, builtPodcast.mediaType)
        assertEquals("Podcast Episode", builtPodcast.title?.toString())
        assertEquals("Roche Podcasts", builtPodcast.artist?.toString())

        val blankMusicMeta = blankPodcastMeta.copy(mediaCategory = AudioMediaCategory.MUSIC)
        val builtMusic = buildMedia3Metadata(blankMusicMeta, null)
        assertEquals(MediaMetadata.MEDIA_TYPE_MUSIC, builtMusic.mediaType)
        assertEquals("Track", builtMusic.title?.toString())
        assertEquals("Roche", builtMusic.artist?.toString())

        assertNotEquals(blankPodcastMeta.toMetadataKey(), blankMusicMeta.toMetadataKey())
    }

    private fun buildAudioRow(
        id: String,
        feedId: String,
        entryKind: String,
        title: String,
    ): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = "Deep Pod",
            title = title,
            url = "https://pod.example.com/$id",
            author = "Host",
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
            inboxState = "unread",
            entryKind = entryKind,
        )
}

private class FakeDelayedTaskScheduler : DelayedTaskScheduler {
    private class ScheduledEntry(
        val runAtMs: Long,
        val task: Runnable,
        var cancelled: Boolean = false,
    )

    private var nowMs: Long = 0L
    private val entries = ArrayList<ScheduledEntry>()

    override fun schedule(delayMs: Long, task: Runnable): CancellableTask {
        val entry = ScheduledEntry(nowMs + delayMs, task)
        entries.add(entry)
        return CancellableTask { entry.cancelled = true }
    }

    fun hasPendingTasks(): Boolean = entries.any { !it.cancelled }

    fun advanceBy(deltaMs: Long) {
        nowMs += deltaMs
        while (true) {
            val next =
                entries.filter { !it.cancelled && it.runAtMs <= nowMs }.minByOrNull { it.runAtMs }
                    ?: break
            entries.remove(next)
            next.task.run()
        }
    }
}

private class RecordingTransportPlayer {
    val events = ArrayList<String>()
    var playWhenReady: Boolean = false
    var playbackState: Int = Player.STATE_READY
    var playbackSuppressionReason: Int = Player.PLAYBACK_SUPPRESSION_REASON_NONE
    var mediaItemCount: Int = 1

    val player: Player =
        Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) {
            proxy,
            method,
            args ->
            handleMethodCall(proxy, method.name, method.returnType, args)
        } as Player

    private fun handleMethodCall(
        proxy: Any,
        name: String,
        returnType: Class<*>,
        args: Array<out Any?>?,
    ): Any? =
        if (handleTransportMutation(name, args)) {
            null
        } else {
            handleQuery(proxy, name, returnType, args)
        }

    private fun handleTransportMutation(name: String, args: Array<out Any?>?): Boolean =
        when (name) {
            "seekForward" -> recordMutation("seekForward")
            "seekBack" -> recordMutation("seekBack")
            "seekTo" -> recordMutation("seekTo:${args?.lastOrNull()}")
            "seekToDefaultPosition" -> recordMutation("seekToDefaultPosition")
            "play" -> recordPlayState(true, "play")
            "pause" -> recordPlayState(false, "pause")
            "prepare" -> recordMutation("prepare")
            "addListener",
            "removeListener",
            "setMediaItem",
            "setPlaybackParameters",
            "setPlayWhenReady" -> true
            else -> false
        }

    private fun recordPlayState(nextPlayWhenReady: Boolean, event: String): Boolean {
        playWhenReady = nextPlayWhenReady
        return recordMutation(event)
    }

    private fun handleQuery(
        proxy: Any,
        name: String,
        returnType: Class<*>,
        args: Array<out Any?>?,
    ): Any? =
        when (name) {
            "getPlayWhenReady" -> playWhenReady
            "getPlaybackState" -> playbackState
            "getPlaybackSuppressionReason" -> playbackSuppressionReason
            "getMediaItemCount" -> mediaItemCount
            "equals" -> proxy === args?.firstOrNull()
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "RecordingTransportPlayer"
            else -> defaultTransportStub(returnType)
        }

    private fun recordMutation(event: String): Boolean {
        events.add(event)
        return true
    }
}

private fun defaultTransportStub(returnType: Class<*>): Any? =
    when (returnType) {
        Boolean::class.javaPrimitiveType -> false
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        Float::class.javaPrimitiveType -> 1f
        Double::class.javaPrimitiveType -> 0.0
        else -> null
    }

private class InspectableCategoryBackend : AudioPlayerBackend {
    var lastLoaded: AudioLoadRequest? = null
    var positionMs: Long = 0L
    var lastCategory: AudioMediaCategory = AudioMediaCategory.SPOKEN_WORD
    var skipSilenceEnabled: Boolean = false
    var appliedVolumeBoost: VolumeBoost = VolumeBoost.OFF

    override fun loadAndPlay(request: AudioLoadRequest) {
        lastLoaded = request
        positionMs = request.initialPositionMs
        lastCategory = request.mediaCategory
        skipSilenceEnabled = request.skipSilenceEnabled
        appliedVolumeBoost = request.volumeBoost
    }

    override fun play() = Unit

    override fun pause() = Unit

    override fun seekTo(positionMs: Long) {
        this.positionMs = positionMs
    }

    override fun setSpeed(speed: Float) = Unit

    override fun setSkipSilence(enabled: Boolean) {
        skipSilenceEnabled = enabled
    }

    override fun setVolumeBoost(boost: VolumeBoost) {
        appliedVolumeBoost = boost
    }

    override fun updateMediaCategory(category: AudioMediaCategory) {
        lastCategory = category
    }

    override fun currentPositionMs(): Long = positionMs

    override fun release() = Unit
}
