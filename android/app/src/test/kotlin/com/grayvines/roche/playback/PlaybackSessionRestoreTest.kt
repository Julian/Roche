package com.grayvines.roche.playback

import com.grayvines.roche.core.formatUtcMillisIso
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
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.playback.cast.CastRemoteMediaState
import com.grayvines.roche.playback.cast.ChromecastUiState
import com.grayvines.roche.ui.player.PlaybackFeatureController
import com.grayvines.roche.ui.player.PlaybackHostCallbacks
import com.grayvines.roche.ui.shell.MainAction
import java.io.File
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PlaybackSessionRestoreTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `reconcileRestoredPositionMs preserves local ms on remote star bump and applies genuine newer Room progress`() {
        val baseTimeMs = 1_750_000_000_000L
        val snapshot =
            PersistedPlaybackSession(
                entryId = "ep-1",
                positionMs = 301_450L,
                durationMs = 1_000_000L,
                savedAtEpochMs = baseTimeMs,
                lastPersistedRoomProgress = 0.30,
            )

        // 1. Remote Star bumped interactionUpdatedAt (+60s) without changing readProgress -> keep
        // exact ms
        val starredEntry =
            sampleAudioEntry(
                id = "ep-1",
                readProgress = 0.3005,
                interactionUpdatedAt =
                    formatUtcMillisIso(Instant.ofEpochMilli(baseTimeMs + 60_000L)),
            )
        val starOutcome = reconcileRestoredPositionMs(starredEntry, snapshot)
        assertEquals(
            RestoredPositionOutcome.Position(
                positionMs = 301_450L,
                durationMs = 1_000_000L,
                reconciledFromRoom = false,
            ),
            starOutcome,
        )

        // 2. Genuine newer Room progress (+60s, progress 0.65) -> reconciles to 650_000ms
        val syncedEntry =
            sampleAudioEntry(
                id = "ep-1",
                readProgress = 0.65,
                interactionUpdatedAt =
                    formatUtcMillisIso(Instant.ofEpochMilli(baseTimeMs + 60_000L)),
            )
        val syncedOutcome = reconcileRestoredPositionMs(syncedEntry, snapshot)
        assertEquals(
            RestoredPositionOutcome.Position(
                positionMs = 650_000L,
                durationMs = 1_000_000L,
                reconciledFromRoom = true,
            ),
            syncedOutcome,
        )

        // 3. Genuine newer Room progress >= 0.98 -> Finished (abort & clear)
        val completedEntry =
            sampleAudioEntry(
                id = "ep-1",
                readProgress = 0.985,
                interactionUpdatedAt =
                    formatUtcMillisIso(Instant.ofEpochMilli(baseTimeMs + 60_000L)),
            )
        assertEquals(
            RestoredPositionOutcome.Finished,
            reconcileRestoredPositionMs(completedEntry, snapshot),
        )
    }

    @Test
    fun `isEntryEligibleForRestore handles finished, non-audio, dismissed inbox, non-inbox list, and replayed archive`() {
        val baseSnapshot =
            PersistedPlaybackSession(
                entryId = "ep-1",
                positionMs = 60_000L,
                durationMs = 600_000L,
                savedAtEpochMs = 1_000_000L,
                wasArchivedAtSave = false,
            )

        assertFalse(
            isEntryEligibleForRestore(
                sampleAudioEntry(id = "ep-1", isFinished = true),
                baseSnapshot,
                roomIsStrictlyNewer = false,
            )
        )
        assertFalse(
            isEntryEligibleForRestore(
                sampleAudioEntry(
                    id = "ep-1",
                    contentType = ContentType.ARTICLE,
                    entryKind = EntryKind.ARTICLE,
                    audioUrl = null,
                ),
                baseSnapshot,
                roomIsStrictlyNewer = false,
            )
        )
        // Feed inbox episode archived after save -> rejected
        assertFalse(
            isEntryEligibleForRestore(
                sampleAudioEntry(
                    id = "ep-1",
                    status = ItemStatus.ARCHIVED,
                    inFeedInbox = true,
                ),
                baseSnapshot,
                roomIsStrictlyNewer = false,
            )
        )
        // Non-inbox List/Starred audio item flipped archived by local readAt (not strictly newer)
        // -> restored!
        assertTrue(
            isEntryEligibleForRestore(
                sampleAudioEntry(
                    id = "ep-1",
                    status = ItemStatus.ARCHIVED,
                    inFeedInbox = false,
                    feedId = null,
                ),
                baseSnapshot,
                roomIsStrictlyNewer = false,
            )
        )
        // Non-inbox item remotely archived strictly AFTER save -> rejected!
        assertFalse(
            isEntryEligibleForRestore(
                sampleAudioEntry(
                    id = "ep-1",
                    status = ItemStatus.ARCHIVED,
                    inFeedInbox = false,
                    feedId = null,
                ),
                baseSnapshot,
                roomIsStrictlyNewer = true,
            )
        )
        // Intentionally replayed archived episode -> restored!
        assertTrue(
            isEntryEligibleForRestore(
                sampleAudioEntry(
                    id = "ep-1",
                    status = ItemStatus.ARCHIVED,
                    inFeedInbox = true,
                ),
                baseSnapshot.copy(wasArchivedAtSave = true),
                roomIsStrictlyNewer = true,
            )
        )
    }

    @Test
    fun `cold-start restore hydrates paused state with zero backend calls, seeds recentEntries, and supports resume`() =
        runTest {
            val env = TestRocheEnv(tempDir, prefsFileName = "restore_cold.preferences_pb")
            try {
                val dao = env.database.dao()
                dao.upsertFeed(
                    FeedRow(
                        id = "pod-1",
                        feedType = "podcast",
                        url = "https://pod.example/feed.xml",
                        title = "Deep Systems",
                        customPlaybackSpeed = 1.6f,
                        skipSilence = true,
                        volumeBoost = VolumeBoost.MEDIUM_BOOST.wireValue,
                        skipIntroSecs = 30,
                        skipEndingSecs = 45,
                    ),
                    markDirty = false,
                )
                dao.upsertItem(
                    buildPodcastRow(
                        id = "ep-cold-1",
                        feedId = "pod-1",
                        title = "Episode Cold Start",
                        audioUrl = "https://cdn.example/cold-1.mp3",
                        duration = "20:00",
                        readProgress = 0.25,
                    ),
                    markDirty = false,
                )
                dao.upsertItem(
                    buildPodcastRow(
                        id = "ep-cold-2",
                        feedId = "pod-1",
                        title = "Next Queued Episode",
                        audioUrl = "https://cdn.example/cold-2.mp3",
                        duration = "15:00",
                    ),
                    markDirty = false,
                )
                env.repository.audioQueue.enqueue("ep-cold-1", AudioQueuePlacement.END)
                env.repository.audioQueue.enqueue("ep-cold-2", AudioQueuePlacement.END)

                val sessionFile = File(tempDir, "cold_session.json")
                val store = FilePlaybackSessionStore(sessionFile, backgroundScope)
                val pausedAt = 1_750_000_000_000L
                store.scheduleSave(
                    PersistedPlaybackSession(
                        entryId = "ep-cold-1",
                        positionMs = 312_000L,
                        durationMs = 1_200_000L,
                        savedAtEpochMs = pausedAt,
                        pausedAtEpochMs = pausedAt,
                        wasPlaying = false,
                        lastPersistedRoomProgress = 0.25,
                    )
                )
                store.awaitPendingWrites()

                val fakeClock = AtomicLong(pausedAt + 900_000L) // +15 minutes later
                val backend = CountingAudioBackend()
                val orchestrator = PodcastPlaybackOrchestrator(env.repository, env.settings, store)
                val controller =
                    PodcastPlayerController(
                        scope = backgroundScope,
                        backend = backend,
                        sessionPersistence = store,
                        clockMs = fakeClock::get,
                    )

                assertTrue(orchestrator.restorePersistedSessionIfNeeded(controller))
                // Idempotent: second call does nothing
                assertFalse(orchestrator.restorePersistedSessionIfNeeded(controller))

                val restoredState = controller.state.value
                assertEquals("ep-cold-1", restoredState.currentEntryId)
                assertEquals("Episode Cold Start", restoredState.currentEpisodeTitle)
                assertFalse(restoredState.isPlaying)
                assertFalse(restoredState.isBuffering)
                assertEquals(312_000L, restoredState.positionMs)
                assertEquals(1_200_000L, restoredState.durationMs)
                assertEquals(1.6f, restoredState.playbackSpeed)
                assertTrue(restoredState.skipSilenceEnabled)
                assertEquals(VolumeBoost.MEDIUM_BOOST, restoredState.volumeBoost)
                assertTrue(restoredState.hasNextQueuedAudio)
                assertEquals("https://cdn.example/cold-1.mp3", restoredState.currentRemoteAudioUrl)
                assertEquals(AudioMediaCategory.SPOKEN_WORD, restoredState.mediaCategory)
                assertTrue(controller.needsBackendLoad)
                assertNotNull(env.repository.domainStreams.recentEntries.get("ep-cold-1"))
                assertEquals(
                    0,
                    backend.totalCallCount(),
                    "Cold restore must make ZERO backend calls",
                )

                // Settings updates while restored & paused must NOT boot backend
                controller.setPlaybackSpeed(1.8f)
                controller.setSkipSilence(false)
                controller.setVolumeBoost(VolumeBoost.HEAVY_BOOST)
                controller.updateHasNextQueuedAudio(false)
                assertEquals(0, backend.totalCallCount())

                // Direct togglePlayPause applies 10s Smart Rewind (15m pause) and loads backend
                // ONCE without pre-load seekTo
                controller.togglePlayPause(smartRewindEnabled = true, nowEpochMs = fakeClock.get())
                assertEquals(1, backend.loadAndPlayCalls.size)
                assertEquals(0, backend.seekToCalls.size)
                assertFalse(controller.needsBackendLoad)
                assertTrue(controller.state.value.isPlaying)
                assertEquals(302_000L, backend.loadAndPlayCalls.single().initialPositionMs)
                assertEquals(1.8f, backend.loadAndPlayCalls.single().speed)
                assertFalse(backend.loadAndPlayCalls.single().skipSilenceEnabled)
                assertEquals(VolumeBoost.HEAVY_BOOST, backend.loadAndPlayCalls.single().volumeBoost)
            } finally {
                env.close()
            }
        }

    @Test
    fun `seeking while restored skips backend, clears pausedAtEpochMs, and prevents Smart Rewind on resume`() =
        runTest {
            val env = TestRocheEnv(tempDir, prefsFileName = "restore_seek.preferences_pb")
            try {
                val dao = env.database.dao()
                dao.upsertFeed(
                    FeedRow(
                        id = "pod-seek",
                        feedType = "podcast",
                        url = "https://pod.example/seek.xml",
                        title = "Chapter Cast",
                        skipEndingSecs = 30,
                    ),
                    markDirty = false,
                )
                dao.upsertItem(
                    buildPodcastRow(
                        id = "ep-seek-1",
                        feedId = "pod-seek",
                        title = "Seek While Paused",
                        audioUrl = "https://cdn.example/seek-1.mp3",
                        duration = "10:00",
                    ),
                    markDirty = false,
                )

                val store =
                    FilePlaybackSessionStore(File(tempDir, "seek_session.json"), backgroundScope)
                val savedAt = 1_750_000_000_000L
                store.scheduleSave(
                    PersistedPlaybackSession(
                        entryId = "ep-seek-1",
                        positionMs = 120_000L,
                        durationMs = 600_000L,
                        savedAtEpochMs = savedAt,
                        pausedAtEpochMs = savedAt,
                        wasPlaying = false,
                    )
                )
                store.awaitPendingWrites()

                val clock = AtomicLong(savedAt + 900_000L) // 15 min later
                val backend = CountingAudioBackend()
                val orchestrator = PodcastPlaybackOrchestrator(env.repository, env.settings, store)
                val controller =
                    PodcastPlayerController(
                        scope = backgroundScope,
                        backend = backend,
                        sessionPersistence = store,
                        clockMs = clock::get,
                    )
                assertTrue(orchestrator.restorePersistedSessionIfNeeded(controller))

                // User jumps to a chapter inside the outro window (580s of 600s) while paused
                controller.seekToMs(580_000L)
                store.awaitPendingWrites()
                assertEquals(580_000L, controller.state.value.positionMs)
                assertEquals(0, backend.totalCallCount())
                assertNull(store.load()?.pausedAtEpochMs)
                assertEquals(580_000L, store.load()?.positionMs)

                // Tapping Play via PlaybackFeatureController starts at exact 580_000ms (no Smart
                // Rewind!) and bypasses outro snap-finish
                val feature =
                    PlaybackFeatureController(
                        playerController = controller,
                        playbackOrchestrator = orchestrator,
                        settingsRepository = env.settings,
                        feedsRepository = env.repository.feeds,
                        callbacks = noopPlaybackCallbacks(),
                    )
                feature.execute(MainAction.TogglePlayPause)

                assertEquals(1, backend.loadAndPlayCalls.size)
                assertEquals(580_000L, backend.loadAndPlayCalls.single().initialPositionMs)
                controller.handleBackendPrepared("ep-seek-1", 600_000L)
                controller.cancelAutoTickerForTest()
                backend.positionMs = 582_000L
                assertTrue(
                    controller.advanceSingleTick(1),
                    "Resuming inside outro after seek/restore must not snap-finish",
                )
                assertEquals("ep-seek-1", controller.state.value.currentEntryId)
            } finally {
                env.close()
            }
        }

    @Test
    fun `PlaybackFeatureController checks Cast conflict before loading restored paused episode`() =
        runTest {
            val env = TestRocheEnv(tempDir, prefsFileName = "restore_cast.preferences_pb")
            try {
                val dao = env.database.dao()
                dao.upsertFeed(
                    FeedRow(
                        id = "pod-cast",
                        feedType = "podcast",
                        url = "https://pod.example/cast.xml",
                        title = "Cast Pod",
                    ),
                    markDirty = false,
                )
                dao.upsertItem(
                    buildPodcastRow(
                        id = "ep-cast-local",
                        feedId = "pod-cast",
                        title = "Local Restored Episode",
                        audioUrl = "https://cdn.example/local.mp3",
                    ),
                    markDirty = false,
                )
                val store =
                    FilePlaybackSessionStore(File(tempDir, "cast_session.json"), backgroundScope)
                store.scheduleSave(
                    PersistedPlaybackSession(
                        entryId = "ep-cast-local",
                        positionMs = 90_000L,
                        durationMs = 600_000L,
                        savedAtEpochMs = 1_750_000_000_000L,
                        pausedAtEpochMs = 1_750_000_000_000L,
                    )
                )
                store.awaitPendingWrites()

                val backend = CountingAudioBackend()
                val orchestrator = PodcastPlaybackOrchestrator(env.repository, env.settings, store)
                val controller =
                    PodcastPlayerController(
                        scope = backgroundScope,
                        backend = backend,
                        sessionPersistence = store,
                    )
                assertTrue(orchestrator.restorePersistedSessionIfNeeded(controller))

                val conflicts = CopyOnWriteArrayList<String>()
                val remoteState =
                    ChromecastUiState(
                        isConnected = true,
                        connectedDeviceName = "Living Room Speaker",
                        remoteMedia =
                            CastRemoteMediaState(
                                mediaId = "other-ep",
                                contentId = "https://cdn.example/other.mp3",
                                title = "Other Show",
                                isPlaying = true,
                            ),
                    )
                val feature =
                    PlaybackFeatureController(
                        playerController = controller,
                        playbackOrchestrator = orchestrator,
                        settingsRepository = env.settings,
                        feedsRepository = env.repository.feeds,
                        callbacks =
                            noopPlaybackCallbacks(
                                onOpenCastConflict = { device, _, reqId, _, _ ->
                                    conflicts.add("$device:$reqId")
                                }
                            ),
                        resolveEntryTitle = { "Local Restored Episode" },
                        resolveEntryRemoteAudioUrl = { "https://cdn.example/local.mp3" },
                        castStateProvider = { remoteState },
                    )

                feature.execute(MainAction.TogglePlayPause)

                assertEquals(listOf("Living Room Speaker:ep-cast-local"), conflicts)
                assertEquals(
                    0,
                    backend.loadAndPlayCalls.size,
                    "Cast conflict prompt must prevent booting ExoPlayer",
                )
                assertTrue(controller.needsBackendLoad)
            } finally {
                env.close()
            }
        }

    @Test
    fun `dismiss, external stop, and empty-queue finish clear persisted session while releaseController preserves it`() =
        runTest {
            val sessionFile = File(tempDir, "lifecycle_session.json")
            val store = FilePlaybackSessionStore(sessionFile, backgroundScope)
            val backend = CountingAudioBackend()
            val clock = AtomicLong(1_750_000_000_000L)
            val controller =
                PodcastPlayerController(
                    scope = backgroundScope,
                    backend = backend,
                    sessionPersistence = store,
                    clockMs = clock::get,
                )
            val entry = sampleAudioEntry(id = "ep-life-1")

            // 1. releaseController() preserves persisted session on disk
            controller.playEntry(
                entry = entry,
                sourceUriOrPath = "https://cdn.example/ep-life-1.mp3",
                speed = 1.0f,
                skipSilenceEnabled = false,
            )
            store.awaitPendingWrites()
            assertNotNull(store.load())

            controller.releaseController()
            store.awaitPendingWrites()
            assertNotNull(store.load(), "releaseController() must NOT wipe persisted session")

            // 2. stopAndClear() clears persisted session (and skips backend.release when
            // needsBackendLoad)
            val restoredController =
                PodcastPlayerController(
                    scope = backgroundScope,
                    backend = backend,
                    sessionPersistence = store,
                    clockMs = clock::get,
                )
            val gen = restoredController.currentSessionGeneration()
            assertTrue(
                restoredController.restorePausedEntry(
                    entry = entry,
                    sourceUriOrPath = "https://cdn.example/ep-life-1.mp3",
                    positionMs = 45_000L,
                    durationMs = 600_000L,
                    speed = 1.0f,
                    skipSilenceEnabled = false,
                    expectedGeneration = gen,
                )
            )
            val releasesBefore = backend.releaseCalls.get()
            restoredController.stopAndClear()
            store.awaitPendingWrites()
            assertNull(store.load(), "stopAndClear() must clear persisted session")
            assertEquals(
                releasesBefore,
                backend.releaseCalls.get(),
                "Dismissing a never-loaded restored player must not invoke backend.release()",
            )

            // 3. clearStateAfterExternalStop() clears persisted session
            restoredController.playEntry(
                entry = entry,
                sourceUriOrPath = "https://cdn.example/ep-life-1.mp3",
                speed = 1.0f,
                skipSilenceEnabled = false,
            )
            store.awaitPendingWrites()
            assertNotNull(store.load())

            restoredController.clearStateAfterExternalStop()
            store.awaitPendingWrites()
            assertNull(store.load(), "clearStateAfterExternalStop() must clear persisted session")

            // 4. Empty-queue finish proactively clears persisted session immediately
            restoredController.playEntry(
                entry = entry,
                sourceUriOrPath = "https://cdn.example/ep-life-1.mp3",
                speed = 1.0f,
                skipSilenceEnabled = false,
                hasNextQueuedAudio = false,
            )
            store.awaitPendingWrites()
            assertNotNull(store.load())

            restoredController.handleActiveEpisodeFinished()
            store.awaitPendingWrites()
            assertNull(store.load(), "Empty-queue completion must proactively clear session")
        }

    @Test
    fun `periodic tick saves session every 3 ticks independently of 15-tick Room progress checkpoints`() =
        runTest {
            val sessionFile = File(tempDir, "tick_session.json")
            val store = FilePlaybackSessionStore(sessionFile, backgroundScope)
            val backend = CountingAudioBackend()
            val clock = AtomicLong(1_750_000_000_000L)
            val roomSaves = CopyOnWriteArrayList<Pair<String, Double>>()
            val controller =
                PodcastPlayerController(
                    scope = backgroundScope,
                    backend = backend,
                    onProgressSaved = { id, progress, _ -> roomSaves.add(id to progress) },
                    sessionPersistence = store,
                    clockMs = clock::get,
                )

            controller.playEntry(
                entry = sampleAudioEntry(id = "ep-tick", duration = "100:00"),
                sourceUriOrPath = "https://cdn.example/ep-tick.mp3",
                speed = 1.0f,
                skipSilenceEnabled = false,
            )
            controller.handleBackendPrepared("ep-tick", 6_000_000L)
            controller.cancelAutoTickerForTest()
            store.awaitPendingWrites()
            roomSaves.clear()

            // Ticks 1..6: session updates at tick 3 and 6; zero Room saves!
            for (tick in 1..6) {
                clock.addAndGet(1_000L)
                backend.positionMs = tick * 1_000L
                assertTrue(controller.advanceSingleTick(tick))
            }
            store.awaitPendingWrites()
            assertEquals(6_000L, store.load()?.positionMs)
            assertTrue(roomSaves.isEmpty(), "Room checkpoint must not fire before tick 15")

            // Advance to tick 15 (with >= 0.5% delta so Room periodic save fires too)
            backend.positionMs = 45_000L
            clock.addAndGet(9_000L)
            assertTrue(controller.advanceSingleTick(15))
            store.awaitPendingWrites()

            assertEquals(1, roomSaves.size)
            assertEquals(45_000L, store.load()?.positionMs)
            assertEquals(
                45_000.0 / 6_000_000.0,
                store.load()?.lastPersistedRoomProgress ?: -1.0,
                1e-6,
            )
        }

    @Test
    fun `cold restore follows merged entry redirect and rewrites canonical ID on disk`() = runTest {
        val env = TestRocheEnv(tempDir, prefsFileName = "restore_merge.preferences_pb")
        try {
            val dao = env.database.dao()
            dao.upsertFeed(
                FeedRow(
                    id = "pod-merge",
                    feedType = "podcast",
                    url = "https://pod.example/merge.xml",
                    title = "Merge Pod",
                ),
                markDirty = false,
            )
            dao.upsertItem(
                buildPodcastRow(
                    id = "ep-canonical",
                    feedId = "pod-merge",
                    title = "Canonical Episode",
                    audioUrl = "https://cdn.example/canonical.mp3",
                ),
                markDirty = false,
            )
            dao.upsertItem(
                buildPodcastRow(
                    id = "ep-old-merged",
                    feedId = "pod-merge",
                    title = "Old Merged Episode",
                    audioUrl = "https://cdn.example/old.mp3",
                ),
                markDirty = false,
            )
            dao.upsertEntry(
                checkNotNull(dao.getEntryById("ep-old-merged")).copy(mergedIntoId = "ep-canonical")
            )

            val store =
                FilePlaybackSessionStore(File(tempDir, "merge_session.json"), backgroundScope)
            store.scheduleSave(
                PersistedPlaybackSession(
                    entryId = "ep-old-merged",
                    positionMs = 75_000L,
                    durationMs = 600_000L,
                    savedAtEpochMs = 1_750_000_000_000L,
                    pausedAtEpochMs = 1_750_000_000_000L,
                )
            )
            store.awaitPendingWrites()

            val backend = CountingAudioBackend()
            val orchestrator = PodcastPlaybackOrchestrator(env.repository, env.settings, store)
            val controller =
                PodcastPlayerController(
                    scope = backgroundScope,
                    backend = backend,
                    sessionPersistence = store,
                )

            assertTrue(orchestrator.restorePersistedSessionIfNeeded(controller))
            store.awaitPendingWrites()

            assertEquals("ep-canonical", controller.state.value.currentEntryId)
            assertEquals("ep-canonical", store.load()?.entryId)
            assertEquals(0, backend.totalCallCount())
        } finally {
            env.close()
        }
    }

    @Test
    fun `deleted or finished persisted entries abort restore and clear session file`() = runTest {
        val env = TestRocheEnv(tempDir, prefsFileName = "restore_reject.preferences_pb")
        try {
            val dao = env.database.dao()
            dao.upsertFeed(
                FeedRow(
                    id = "pod-rej",
                    feedType = "podcast",
                    url = "https://pod.example/rej.xml",
                    title = "Reject Pod",
                ),
                markDirty = false,
            )
            dao.upsertItem(
                buildPodcastRow(
                    id = "ep-finished",
                    feedId = "pod-rej",
                    title = "Already Finished",
                    audioUrl = "https://cdn.example/finished.mp3",
                ),
                markDirty = false,
            )
            env.repository.inbox.markFeedItemFinished("ep-finished")

            val deletedFile = File(tempDir, "deleted_session.json")
            val deletedStore = FilePlaybackSessionStore(deletedFile, backgroundScope)
            deletedStore.scheduleSave(
                PersistedPlaybackSession(
                    entryId = "ep-does-not-exist",
                    positionMs = 10_000L,
                    durationMs = 300_000L,
                    savedAtEpochMs = 1_750_000_000_000L,
                )
            )
            deletedStore.awaitPendingWrites()
            val ctrl1 =
                PodcastPlayerController(scope = backgroundScope, sessionPersistence = deletedStore)
            val orch1 = PodcastPlaybackOrchestrator(env.repository, env.settings, deletedStore)
            assertFalse(orch1.restorePersistedSessionIfNeeded(ctrl1))
            deletedStore.awaitPendingWrites()
            assertNull(deletedStore.load())
            assertFalse(ctrl1.state.value.hasActiveEpisode)

            val finishedFile = File(tempDir, "finished_session.json")
            val finishedStore = FilePlaybackSessionStore(finishedFile, backgroundScope)
            finishedStore.scheduleSave(
                PersistedPlaybackSession(
                    entryId = "ep-finished",
                    positionMs = 10_000L,
                    durationMs = 300_000L,
                    savedAtEpochMs = 1_750_000_000_000L,
                )
            )
            finishedStore.awaitPendingWrites()
            val ctrl2 =
                PodcastPlayerController(scope = backgroundScope, sessionPersistence = finishedStore)
            val orch2 = PodcastPlaybackOrchestrator(env.repository, env.settings, finishedStore)
            assertFalse(orch2.restorePersistedSessionIfNeeded(ctrl2))
            finishedStore.awaitPendingWrites()
            assertNull(finishedStore.load())
            assertFalse(ctrl2.state.value.hasActiveEpisode)
        } finally {
            env.close()
        }
    }

    @Test
    fun `generation guard drops stale restore if user starts another episode while restore is in flight`() =
        runTest {
            val backend = CountingAudioBackend()
            val controller = PodcastPlayerController(scope = backgroundScope, backend = backend)
            val epA = sampleAudioEntry(id = "ep-a", title = "Episode A")
            val epB = sampleAudioEntry(id = "ep-b", title = "Episode B")

            val capturedGenBeforePlay = controller.currentSessionGeneration()
            controller.playEntry(
                entry = epB,
                sourceUriOrPath = "https://cdn.example/b.mp3",
                speed = 1.0f,
                skipSilenceEnabled = false,
            )

            val restored =
                controller.restorePausedEntry(
                    entry = epA,
                    sourceUriOrPath = "https://cdn.example/a.mp3",
                    positionMs = 50_000L,
                    durationMs = 500_000L,
                    speed = 1.0f,
                    skipSilenceEnabled = false,
                    expectedGeneration = capturedGenBeforePlay,
                )
            assertFalse(restored)
            assertEquals("ep-b", controller.state.value.currentEntryId)
            assertTrue(controller.state.value.isPlaying)
        }

    @Test
    fun `post-restore startup sync reconciles remote progress and clears deleted or finished restored sessions`() =
        runTest {
            val store =
                FilePlaybackSessionStore(File(tempDir, "sync_reconcile.json"), backgroundScope)
            val backend = CountingAudioBackend()
            val savedAt = 1_750_000_000_000L
            val controller =
                PodcastPlayerController(
                    scope = backgroundScope,
                    backend = backend,
                    sessionPersistence = store,
                )
            val ep = sampleAudioEntry(id = "ep-sync-1", readProgress = 0.20)
            val gen = controller.currentSessionGeneration()
            assertTrue(
                controller.restorePausedEntry(
                    entry = ep,
                    sourceUriOrPath = "https://cdn.example/sync-1.mp3",
                    positionMs = 200_000L,
                    durationMs = 1_000_000L,
                    speed = 1.0f,
                    skipSilenceEnabled = false,
                    expectedGeneration = gen,
                    pausedAtEpochMs = savedAt,
                    lastPersistedRoomProgress = 0.20,
                    savedAtEpochMs = savedAt,
                )
            )

            // 1. Remote device advances progress to 0.72 -> updates paused position & persists
            val syncedLater =
                ep.copy(
                    readProgress = 0.72,
                    interactionUpdatedAt =
                        formatUtcMillisIso(Instant.ofEpochMilli(savedAt + 120_000L)),
                )
            reconcileRestoredPausedSessionAfterSync(
                controller,
                "ep-sync-1",
                syncedLater,
                expectedGeneration = controller.currentSessionGeneration(),
            )
            store.awaitPendingWrites()
            assertEquals(720_000L, controller.state.value.positionMs)
            assertEquals(720_000L, store.load()?.positionMs)
            assertEquals(savedAt + 120_000L, store.load()?.savedAtEpochMs)
            assertFalse(controller.state.value.isPlaying)
            assertEquals(0, backend.totalCallCount())

            // 2. Remote device marks episode finished -> clears player & session file
            reconcileRestoredPausedSessionAfterSync(
                controller,
                "ep-sync-1",
                syncedLater.copy(isFinished = true),
                expectedGeneration = controller.currentSessionGeneration(),
            )
            store.awaitPendingWrites()
            assertFalse(controller.state.value.hasActiveEpisode)
            assertNull(store.load())

            // 3. Re-restore and simulate deletion during sync -> clears player & session file
            val gen2 = controller.currentSessionGeneration()
            assertTrue(
                controller.restorePausedEntry(
                    entry = ep,
                    sourceUriOrPath = "https://cdn.example/sync-1.mp3",
                    positionMs = 200_000L,
                    durationMs = 1_000_000L,
                    speed = 1.0f,
                    skipSilenceEnabled = false,
                    expectedGeneration = gen2,
                    savedAtEpochMs = savedAt,
                )
            )
            reconcileRestoredPausedSessionAfterSync(
                controller,
                "ep-sync-1",
                activeEntry = null,
                expectedGeneration = controller.currentSessionGeneration(),
            )
            store.awaitPendingWrites()
            assertFalse(controller.state.value.hasActiveEpisode)
            assertNull(store.load())
            assertEquals(0, backend.totalCallCount())
        }

    @Test
    fun `in-flight failed restore does not wipe concurrently started episode session`() = runTest {
        val env = TestRocheEnv(tempDir, prefsFileName = "restore_race_clear.preferences_pb")
        try {
            val fileStore =
                FilePlaybackSessionStore(File(tempDir, "race_clear_session.json"), backgroundScope)
            val loadEntered = CompletableDeferred<Unit>()
            val allowLoadFinish = CompletableDeferred<Unit>()
            val gatedPersistence =
                object : PlaybackSessionPersistence by fileStore {
                    override suspend fun load(): PersistedPlaybackSession? {
                        loadEntered.complete(Unit)
                        allowLoadFinish.await()
                        // Returns deleted entry ID so hydrateAndRestorePlaybackSession fails
                        return PersistedPlaybackSession(
                            entryId = "ep-deleted-stale",
                            positionMs = 10_000L,
                            durationMs = 300_000L,
                            savedAtEpochMs = 1_750_000_000_000L,
                        )
                    }
                }
            val backend = CountingAudioBackend()
            val controller =
                PodcastPlayerController(
                    scope = backgroundScope,
                    backend = backend,
                    sessionPersistence = gatedPersistence,
                )
            val orchestrator =
                PodcastPlaybackOrchestrator(env.repository, env.settings, gatedPersistence)

            val restoreDeferred = async { orchestrator.restorePersistedSessionIfNeeded(controller) }
            loadEntered.await()

            // User starts Episode B while Episode A's restore is suspended in load()
            controller.playEntry(
                entry = sampleAudioEntry(id = "ep-concurrent-b", title = "Episode B"),
                sourceUriOrPath = "https://cdn.example/b.mp3",
                speed = 1.0f,
                skipSilenceEnabled = false,
            )
            fileStore.awaitPendingWrites()
            assertEquals("ep-concurrent-b", fileStore.load()?.entryId)

            allowLoadFinish.complete(Unit)
            assertFalse(restoreDeferred.await())
            fileStore.awaitPendingWrites()

            assertEquals("ep-concurrent-b", controller.state.value.currentEntryId)
            assertEquals(
                "ep-concurrent-b",
                fileStore.load()?.entryId,
                "Failed stale restore must NOT wipe concurrently started Episode B's session",
            )
        } finally {
            env.close()
        }
    }

    @Test
    fun `paused user seek to 99 percent disables post-restore sync reconcile and survives racing sync`() =
        runTest {
            val store =
                FilePlaybackSessionStore(File(tempDir, "seek_99_race.json"), backgroundScope)
            val savedAt = 1_750_000_000_000L
            val clock = AtomicLong(savedAt + 10_000L)
            val controller =
                PodcastPlayerController(
                    scope = backgroundScope,
                    backend = CountingAudioBackend(),
                    sessionPersistence = store,
                    clockMs = clock::get,
                )
            val ep = sampleAudioEntry(id = "ep-scrub-99", readProgress = 0.20)
            val gen = controller.currentSessionGeneration()
            assertTrue(
                controller.restorePausedEntry(
                    entry = ep,
                    sourceUriOrPath = "https://cdn.example/scrub.mp3",
                    positionMs = 200_000L,
                    durationMs = 1_000_000L,
                    speed = 1.0f,
                    skipSilenceEnabled = false,
                    expectedGeneration = gen,
                    lastPersistedRoomProgress = 0.20,
                    savedAtEpochMs = savedAt,
                )
            )

            // Capture stale generation before user seeks (simulating in-flight DB read)
            val genBeforeSeek = controller.currentSessionGeneration()
            controller.seekToMs(990_000L) // Scrub to 99% while paused
            store.awaitPendingWrites()
            assertFalse(controller.awaitingPostRestoreSyncReconcile)

            val remoteNewer =
                ep.copy(
                    readProgress = 0.99,
                    interactionUpdatedAt =
                        formatUtcMillisIso(Instant.ofEpochMilli(savedAt + 60_000L)),
                )
            // 1. Stale in-flight reconcile using genBeforeSeek -> ignored
            reconcileRestoredPausedSessionAfterSync(
                controller,
                "ep-scrub-99",
                remoteNewer,
                expectedGeneration = genBeforeSeek,
            )
            // 2. Subsequent background emission with current generation -> ignored because
            // awaitingPostRestoreSyncReconcile is now false
            reconcileRestoredPausedSessionAfterSync(
                controller,
                "ep-scrub-99",
                remoteNewer,
                expectedGeneration = controller.currentSessionGeneration(),
            )
            store.awaitPendingWrites()

            assertEquals("ep-scrub-99", controller.state.value.currentEntryId)
            assertEquals(990_000L, controller.state.value.positionMs)
            assertEquals(990_000L, store.load()?.positionMs)
        }

    @Test
    fun `non-inbox List or Starred audio item records wasArchivedAtSave after playback starts and survives Star sync bump`() =
        runTest {
            val env = TestRocheEnv(tempDir, prefsFileName = "restore_list_starred.preferences_pb")
            try {
                val dao = env.database.dao()
                dao.upsertItem(
                    buildPodcastRow(
                            id = "ep-list-audio",
                            feedId = null,
                            title = "Starred Standalone Audio",
                            audioUrl = "https://cdn.example/starred.mp3",
                            duration = "20:00",
                        )
                        .copy(inboxState = "none"),
                    markDirty = false,
                )
                val beforePlay = checkNotNull(env.repository.inbox.loadInboxEntry("ep-list-audio"))
                assertFalse(beforePlay.inFeedInbox)
                assertFalse(beforePlay.isArchived)
                val savedAt = 1_750_000_000_000L
                val clock = AtomicLong(savedAt)
                val store =
                    FilePlaybackSessionStore(File(tempDir, "list_starred.json"), backgroundScope)
                val backend = CountingAudioBackend()
                val orchestrator = PodcastPlaybackOrchestrator(env.repository, env.settings, store)
                val controller =
                    PodcastPlayerController(
                        scope = backgroundScope,
                        backend = backend,
                        sessionPersistence = store,
                        clockMs = clock::get,
                    )

                assertTrue(orchestrator.playAudioEntry(controller, "ep-list-audio"))
                controller.cancelAutoTickerForTest()
                store.awaitPendingWrites()

                val persisted = checkNotNull(store.load())
                assertTrue(
                    persisted.wasArchivedAtSave,
                    "Non-inbox audio item flipped archived by recordEpisodePlaybackStarted must record wasArchivedAtSave = true",
                )

                // Simulate another device starring the item later -> roomIsStrictlyNewer = true
                val entryAfterStart =
                    checkNotNull(env.repository.inbox.loadInboxEntry("ep-list-audio"))
                assertTrue(entryAfterStart.isArchived)
                val starredLater =
                    entryAfterStart.copy(
                        isFavorite = true,
                        interactionUpdatedAt =
                            formatUtcMillisIso(Instant.ofEpochMilli(savedAt + 120_000L)),
                    )
                assertTrue(
                    isEntryEligibleForRestore(starredLater, persisted, roomIsStrictlyNewer = true),
                    "Non-inbox List/Starred audio item must remain restorable after Star metadata bump",
                )

                // Full cold-start restore succeeds cleanly
                val restoredController =
                    PodcastPlayerController(
                        scope = backgroundScope,
                        backend = CountingAudioBackend(),
                        sessionPersistence = store,
                    )
                val coldOrchestrator =
                    PodcastPlaybackOrchestrator(env.repository, env.settings, store)
                assertTrue(coldOrchestrator.restorePersistedSessionIfNeeded(restoredController))
                assertEquals("ep-list-audio", restoredController.state.value.currentEntryId)
            } finally {
                env.close()
            }
        }

    @Test
    fun `paused lifecycle teardown preserves savedAtEpochMs while active teardown captures live position and suppresses resurrection`() =
        runTest {
            val store =
                FilePlaybackSessionStore(File(tempDir, "lifecycle_live.json"), backgroundScope)
            val baseTime = 1_750_000_000_000L
            val clock = AtomicLong(baseTime)
            val ep = sampleAudioEntry(id = "ep-live-1")
            var controllerRef: PodcastPlayerController? = null
            val releaseReentryBackend =
                object : CountingAudioBackend() {
                    override fun release() {
                        super.release()
                        // Simulate concurrent onDestroy() firing while stopAndClear() is releasing
                        controllerRef?.persistSessionSnapshotWithLivePosition(
                            livePositionMs = 999_000L,
                            liveDurationMs = 1_000_000L,
                        )
                    }
                }
            val controller =
                PodcastPlayerController(
                    scope = backgroundScope,
                    backend = releaseReentryBackend,
                    sessionPersistence = store,
                    clockMs = clock::get,
                )
            controllerRef = controller

            controller.playEntry(
                entry = ep,
                sourceUriOrPath = "https://cdn.example/live.mp3",
                speed = 1.0f,
                skipSilenceEnabled = false,
            )
            controller.handleBackendPrepared("ep-live-1", 1_000_000L)
            controller.cancelAutoTickerForTest()

            // 1. Active playing teardown captures live player position & duration
            clock.set(baseTime + 2_000L)
            controller.persistSessionSnapshotWithLivePosition(
                livePositionMs = 42_500L,
                liveDurationMs = 1_005_000L,
            )
            store.awaitPendingWrites()
            val whilePlaying = store.load()
            assertEquals(42_500L, whilePlaying?.positionMs)
            assertEquals(1_005_000L, whilePlaying?.durationMs)
            assertEquals(baseTime + 2_000L, whilePlaying?.savedAtEpochMs)

            // 2. Pause at baseTime + 5s, then simulate onStop()/onDestroy() 1 hour later ->
            // savedAtEpochMs MUST NOT inflate past the pause timestamp!
            val pauseTime = baseTime + 5_000L
            clock.set(pauseTime)
            controller.togglePlayPause(nowEpochMs = pauseTime)
            store.awaitPendingWrites()
            assertEquals(pauseTime, store.load()?.savedAtEpochMs)

            clock.set(baseTime + 3_600_000L)
            controller.persistSessionSnapshotWithLivePosition(
                livePositionMs = 0L,
                liveDurationMs = 0L,
            )
            store.awaitPendingWrites()
            assertEquals(
                pauseTime,
                store.load()?.savedAtEpochMs,
                "Paused lifecycle save must not inflate savedAtEpochMs past newer remote sync",
            )

            // 3. Re-entrant persist during stopAndClear() -> backend.release() must NOT resurrect!
            controller.stopAndClear()
            store.awaitPendingWrites()
            assertNull(
                store.load(),
                "Concurrent teardown save during stopAndClear() must not resurrect session",
            )

            // 4. Empty-queue completion suppresses teardown saves before async orchestrator clears
            controller.playEntry(
                entry = ep,
                sourceUriOrPath = "https://cdn.example/live.mp3",
                speed = 1.0f,
                skipSilenceEnabled = false,
                hasNextQueuedAudio = false,
            )
            store.awaitPendingWrites()
            controller.handleActiveEpisodeFinished()
            controller.persistSessionSnapshotWithLivePosition(
                livePositionMs = 1_000_000L,
                liveDurationMs = 1_000_000L,
            )
            store.awaitPendingWrites()
            assertNull(
                store.load(),
                "Teardown save after empty-queue completion must not resurrect finished episode",
            )
        }

    @Test
    fun `PlaybackFeatureController checks Cast conflict on SkipToNextQueuedAudio when restored paused`() =
        runTest {
            val env = TestRocheEnv(tempDir, prefsFileName = "restore_cast_next.preferences_pb")
            try {
                val dao = env.database.dao()
                dao.upsertFeed(
                    FeedRow(
                        id = "pod-cast-next",
                        feedType = "podcast",
                        url = "https://pod.example/cast-next.xml",
                        title = "Cast Next Pod",
                    ),
                    markDirty = false,
                )
                dao.upsertItem(
                    buildPodcastRow(
                        id = "ep-cn-1",
                        feedId = "pod-cast-next",
                        title = "Restored Current",
                        audioUrl = "https://cdn.example/cn1.mp3",
                    ),
                    markDirty = false,
                )
                dao.upsertItem(
                    buildPodcastRow(
                        id = "ep-cn-2",
                        feedId = "pod-cast-next",
                        title = "Queued Next",
                        audioUrl = "https://cdn.example/cn2.mp3",
                    ),
                    markDirty = false,
                )
                env.repository.audioQueue.enqueue("ep-cn-1", AudioQueuePlacement.END)
                env.repository.audioQueue.enqueue("ep-cn-2", AudioQueuePlacement.END)

                val store =
                    FilePlaybackSessionStore(
                        File(tempDir, "cast_next_session.json"),
                        backgroundScope,
                    )
                store.scheduleSave(
                    PersistedPlaybackSession(
                        entryId = "ep-cn-1",
                        positionMs = 60_000L,
                        durationMs = 600_000L,
                        savedAtEpochMs = 1_750_000_000_000L,
                    )
                )
                store.awaitPendingWrites()

                val backend = CountingAudioBackend()
                val orchestrator = PodcastPlaybackOrchestrator(env.repository, env.settings, store)
                val controller =
                    PodcastPlayerController(
                        scope = backgroundScope,
                        backend = backend,
                        sessionPersistence = store,
                    )
                assertTrue(orchestrator.restorePersistedSessionIfNeeded(controller))

                val conflicts = CopyOnWriteArrayList<Triple<String, String, Boolean>>()
                val remoteState =
                    ChromecastUiState(
                        isConnected = true,
                        connectedDeviceName = "Bedroom Speaker",
                        remoteMedia =
                            CastRemoteMediaState(
                                mediaId = "external-ep",
                                contentId = "https://cdn.example/external.mp3",
                                title = "External Track",
                                isPlaying = true,
                            ),
                    )
                val feature =
                    PlaybackFeatureController(
                        playerController = controller,
                        playbackOrchestrator = orchestrator,
                        settingsRepository = env.settings,
                        feedsRepository = env.repository.feeds,
                        callbacks =
                            noopPlaybackCallbacks(
                                onOpenCastConflict = { device, _, reqId, _, openFull ->
                                    conflicts.add(Triple(device, reqId, openFull))
                                }
                            ),
                        resolveEntryTitle = { "Queued Next" },
                        resolveEntryRemoteAudioUrl = { "https://cdn.example/cn2.mp3" },
                        castStateProvider = { remoteState },
                    )

                feature.execute(MainAction.SkipToNextQueuedAudio)

                assertEquals(listOf(Triple("Bedroom Speaker", "ep-cn-2", false)), conflicts)
                assertEquals(0, backend.loadAndPlayCalls.size)
                assertTrue(controller.needsBackendLoad)
            } finally {
                env.close()
            }
        }

    @Test
    fun `MUSIC entry restores with music-safe defaults and suppresses Smart Rewind on resume`() =
        runTest {
            val env = TestRocheEnv(tempDir, prefsFileName = "restore_music.preferences_pb")
            try {
                val dao = env.database.dao()
                dao.upsertFeed(
                    FeedRow(
                        id = "pod-music",
                        feedType = "podcast",
                        url = "https://pod.example/music.xml",
                        title = "Music Feed",
                        customPlaybackSpeed = 1.75f,
                        skipSilence = true,
                        volumeBoost = VolumeBoost.HEAVY_BOOST.wireValue,
                        skipIntroSecs = 30,
                        skipEndingSecs = 30,
                    ),
                    markDirty = false,
                )
                dao.upsertItem(
                    buildPodcastRow(
                        id = "song-restore-1",
                        feedId = "pod-music",
                        title = "Starlight",
                        audioUrl = "https://cdn.example/starlight.mp3",
                        duration = "4:00",
                    ),
                    markDirty = false,
                )
                dao.upsertEntry(
                    checkNotNull(dao.getEntryById("song-restore-1"))
                        .copy(kind = EntryKind.SONG.wireValue)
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

                val store =
                    FilePlaybackSessionStore(File(tempDir, "music_session.json"), backgroundScope)
                val savedAt = 1_750_000_000_000L
                store.scheduleSave(
                    PersistedPlaybackSession(
                        entryId = "song-restore-1",
                        positionMs = 110_000L,
                        durationMs = 240_000L,
                        savedAtEpochMs = savedAt,
                        pausedAtEpochMs = savedAt,
                        wasPlaying = false,
                    )
                )
                store.awaitPendingWrites()

                val clock = AtomicLong(savedAt + 900_000L) // +15 min later
                val backend = CountingAudioBackend()
                val orchestrator = PodcastPlaybackOrchestrator(env.repository, env.settings, store)
                val controller =
                    PodcastPlayerController(
                        scope = backgroundScope,
                        backend = backend,
                        sessionPersistence = store,
                        clockMs = clock::get,
                    )

                assertTrue(orchestrator.restorePersistedSessionIfNeeded(controller))
                val state = controller.state.value
                assertEquals(AudioMediaCategory.MUSIC, state.mediaCategory)
                assertEquals(1.0f, state.playbackSpeed)
                assertFalse(state.skipSilenceEnabled)
                assertEquals(VolumeBoost.OFF, state.volumeBoost)
                assertEquals(110_000L, state.positionMs)
                assertEquals(0, backend.totalCallCount())

                // Resume after 15m pause -> NO Smart Rewind for MUSIC!
                controller.togglePlayPause(smartRewindEnabled = true, nowEpochMs = clock.get())
                assertEquals(1, backend.loadAndPlayCalls.size)
                assertEquals(110_000L, backend.loadAndPlayCalls.single().initialPositionMs)
                assertEquals(
                    AudioMediaCategory.MUSIC,
                    backend.loadAndPlayCalls.single().mediaCategory,
                )
            } finally {
                env.close()
            }
        }
}

private open class CountingAudioBackend : AudioPlayerBackend {
    val loadAndPlayCalls = CopyOnWriteArrayList<AudioLoadRequest>()
    val playCalls = AtomicInteger(0)
    val pauseCalls = AtomicInteger(0)
    val seekToCalls = CopyOnWriteArrayList<Long>()
    val setSpeedCalls = CopyOnWriteArrayList<Float>()
    val setSkipSilenceCalls = CopyOnWriteArrayList<Boolean>()
    val setVolumeBoostCalls = CopyOnWriteArrayList<VolumeBoost>()
    val updateHasNextCalls = CopyOnWriteArrayList<Boolean>()
    val updateMediaCategoryCalls = CopyOnWriteArrayList<AudioMediaCategory>()
    val releaseCalls = AtomicInteger(0)
    val detachCalls = AtomicInteger(0)
    @Volatile var positionMs: Long = 0L

    fun totalCallCount(): Int =
        loadAndPlayCalls.size +
            playCalls.get() +
            pauseCalls.get() +
            seekToCalls.size +
            setSpeedCalls.size +
            setSkipSilenceCalls.size +
            setVolumeBoostCalls.size +
            updateHasNextCalls.size +
            updateMediaCategoryCalls.size +
            releaseCalls.get() +
            detachCalls.get()

    override fun loadAndPlay(request: AudioLoadRequest) {
        loadAndPlayCalls.add(request)
        positionMs = request.initialPositionMs
    }

    override fun play() {
        playCalls.incrementAndGet()
    }

    override fun pause() {
        pauseCalls.incrementAndGet()
    }

    override fun seekTo(positionMs: Long) {
        seekToCalls.add(positionMs)
        this.positionMs = positionMs
    }

    override fun setSpeed(speed: Float) {
        setSpeedCalls.add(speed)
    }

    override fun setSkipSilence(enabled: Boolean) {
        setSkipSilenceCalls.add(enabled)
    }

    override fun setVolumeBoost(boost: VolumeBoost) {
        setVolumeBoostCalls.add(boost)
    }

    override fun updateHasNextQueuedAudio(hasNext: Boolean) {
        updateHasNextCalls.add(hasNext)
    }

    override fun updateMediaCategory(category: AudioMediaCategory) {
        updateMediaCategoryCalls.add(category)
    }

    override fun currentPositionMs(): Long = positionMs

    override fun release() {
        releaseCalls.incrementAndGet()
    }

    override fun detachAfterExternalStop() {
        detachCalls.incrementAndGet()
    }
}

private fun sampleAudioEntry(
    id: String,
    title: String = "Sample Episode",
    feedId: String? = "pod-1",
    contentType: ContentType = ContentType.AUDIO,
    entryKind: EntryKind = EntryKind.PODCAST_EPISODE,
    status: ItemStatus = ItemStatus.UNREAD,
    audioUrl: String? = "https://cdn.example/$id.mp3",
    duration: String? = "16:40",
    readProgress: Double = 0.0,
    isFinished: Boolean = false,
    inFeedInbox: Boolean = feedId != null,
    interactionUpdatedAt: String? = null,
): InboxEntry =
    InboxEntry(
        id = id,
        feedId = feedId,
        feedTitle = "Sample Podcast",
        title = title,
        url = "https://pod.example/$id",
        author = "Host",
        summary = null,
        contentText = null,
        contentHtml = null,
        contentType = contentType,
        status = status,
        isFavorite = false,
        isCachedOffline = false,
        publishedAt = "2026-06-01T10:00:00Z",
        createdAt = "2026-06-01T10:00:00Z",
        readProgress = readProgress,
        thumbnailMediaId = null,
        duration = duration,
        tags = emptyList(),
        audioUrl = audioUrl,
        inFeedInbox = inFeedInbox,
        entryKind = entryKind,
        isFinished = isFinished,
        interactionUpdatedAt = interactionUpdatedAt,
    )

private fun buildPodcastRow(
    id: String,
    feedId: String?,
    title: String,
    audioUrl: String,
    duration: String = "10:00",
    readProgress: Double = 0.0,
): InboxItemRow =
    InboxItemRow(
        id = id,
        feedId = feedId,
        feedTitle = "Podcast Show",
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
        readProgress = readProgress,
        thumbnailMediaId = null,
        duration = duration,
        audioUrl = audioUrl,
    )

private fun noopPlaybackCallbacks(
    onOpenCastConflict:
        (
            deviceName: String,
            remoteMedia: CastRemoteMediaState,
            requestedEntryId: String,
            requestedTitle: String,
            openFullscreen: Boolean,
        ) -> Unit =
        { _, _, _, _, _ ->
        }
): PlaybackHostCallbacks =
    PlaybackHostCallbacks(
        onOpenFullscreenPlayer = { _, _ -> },
        onCloseFullscreenPlayer = {},
        onClearAllModals = {},
        onClearPlayerModals = {},
        onCloseReaderForPlayback = {},
        onShowStatusMessage = {},
        onOpenCastAudioConflict = onOpenCastConflict,
    )
