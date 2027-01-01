package com.grayvines.roche.playback

import android.app.PendingIntent
import android.net.StubUri
import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.SettableFuture
import com.grayvines.roche.core.formatUtcMillisIso
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.local.AudioQueuePlacement
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.mockRepository
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.media.MediaStorageLayout
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.playback.cast.CastAudioSourceResolver
import com.grayvines.roche.playback.cast.CastPlaybackBridge
import java.io.File
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class MediaPlaybackResumptionTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `library root and children enforce strict recent-only security and omit local URIs`() =
        runTest {
            // Library root: only isRecent=true is supported; all other browse requests fail.
            val recentDecision = resolveLibraryRootDecision(isRecent = true)
            assertTrue(recentDecision is LibraryRootDecision.RecentRoot)
            val rootItem = (recentDecision as LibraryRootDecision.RecentRoot).item
            assertEquals(MEDIA_ID_RECENT_ROOT, rootItem.mediaId)
            assertEquals(true, rootItem.mediaMetadata.isBrowsable)
            assertEquals(false, rootItem.mediaMetadata.isPlayable)
            assertNull(rootItem.localConfiguration)
            assertNull(rootItem.requestMetadata.mediaUri)

            assertEquals(
                LibraryRootDecision.Error(SessionError.ERROR_NOT_SUPPORTED),
                resolveLibraryRootDecision(isRecent = false),
            )

            // Session/player command security boundaries for external controllers.
            assertTrue(resolveTrustedCustomSessionActions(isTrustedCaller = false).isEmpty())
            assertEquals(
                TRUSTED_CUSTOM_SESSION_ACTIONS,
                resolveTrustedCustomSessionActions(isTrustedCaller = true),
            )
            assertEquals(
                setOf(
                    SessionCommand.COMMAND_CODE_LIBRARY_GET_LIBRARY_ROOT,
                    SessionCommand.COMMAND_CODE_LIBRARY_GET_CHILDREN,
                ),
                RESUMPTION_LIBRARY_COMMAND_CODES,
            )
            assertFalse(
                SessionCommand.COMMAND_CODE_LIBRARY_SEARCH in RESUMPTION_LIBRARY_COMMAND_CODES
            )
            assertFalse(
                SessionCommand.COMMAND_CODE_LIBRARY_GET_ITEM in RESUMPTION_LIBRARY_COMMAND_CODES
            )
            assertFalse(
                SessionCommand.COMMAND_CODE_LIBRARY_SUBSCRIBE in RESUMPTION_LIBRARY_COMMAND_CODES
            )
            val allSampleCmds =
                setOf(
                    Player.COMMAND_PLAY_PAUSE,
                    Player.COMMAND_SEEK_BACK,
                    Player.COMMAND_SEEK_FORWARD,
                    Player.COMMAND_SET_MEDIA_ITEM,
                    Player.COMMAND_CHANGE_MEDIA_ITEMS,
                )
            val externalPlayerCmds =
                resolveControllerPlayerCommandSet(allSampleCmds, isTrustedCaller = false)
            assertFalse(Player.COMMAND_SET_MEDIA_ITEM in externalPlayerCmds)
            assertFalse(Player.COMMAND_CHANGE_MEDIA_ITEMS in externalPlayerCmds)
            assertTrue(Player.COMMAND_PLAY_PAUSE in externalPlayerCmds)
            val trustedPlayerCmds =
                resolveControllerPlayerCommandSet(allSampleCmds, isTrustedCaller = true)
            assertTrue(Player.COMMAND_SET_MEDIA_ITEM in trustedPlayerCmds)
            assertTrue(Player.COMMAND_CHANGE_MEDIA_ITEMS in trustedPlayerCmds)
            assertTrue(
                resolveSafeServiceMediaItems(
                        isTrustedCaller = false,
                        mediaItems = listOf(MediaItem.Builder().setMediaId("x").build()),
                        allowedLocalDirs = listOf(tempDir),
                    )
                    .isEmpty()
            )

            // Library children with a local downloaded audio file: returns safe metadata + artwork
            // bytes with zero local file URI leaked.
            val allowedAudioDir = File(tempDir, "audio").apply { mkdirs() }
            val localMp3 = File(allowedAudioDir, "ep-local.mp3").apply { writeText("audio") }
            val artworkBytes = byteArrayOf(1, 2, 3, 4, 5)
            val controller = PodcastPlayerController(scope = backgroundScope)
            val collaborator =
                FakeResumptionCollaborator(
                    persistedPlan =
                        samplePlan(
                            entryId = "ep-local",
                            source = localMp3.absolutePath,
                            artworkUrl = "https://cdn.example.com/art.jpg",
                        )
                )
            val host =
                FakePlaybackHost(
                    allowedLocalAudioDirs = listOf(allowedAudioDir),
                    playbackController = controller,
                    playbackResumptionCollaborator = collaborator,
                    artworkLoader = { _, _ -> artworkBytes },
                )

            // Non-recent parentIds must return ERROR_NOT_SUPPORTED.
            for (badParent in listOf("root", "feeds", "articles", "", "../$MEDIA_ID_RECENT_ROOT")) {
                assertEquals(
                    LibraryChildrenDecision.Error(SessionError.ERROR_NOT_SUPPORTED),
                    resolveLibraryChildrenDecision(
                        host = host,
                        currentPlayer = null,
                        parentId = badParent,
                        page = 0,
                        pageSize = 10,
                    ),
                )
            }

            // Recent root returns 1 safe metadata-only item with artwork bytes and no URI/extras.
            val children =
                resolveLibraryChildrenDecision(
                    host = host,
                    currentPlayer = null,
                    parentId = MEDIA_ID_RECENT_ROOT,
                    page = 0,
                    pageSize = 10,
                )
            assertTrue(children is LibraryChildrenDecision.Items)
            val items = (children as LibraryChildrenDecision.Items).items
            assertEquals(1, items.size)
            val item = items.single()
            assertEquals("ep-local", item.mediaId)
            assertEquals("Deep Dive", item.mediaMetadata.title?.toString())
            assertEquals("Tech Show", item.mediaMetadata.artist?.toString())
            assertEquals(true, item.mediaMetadata.isPlayable)
            assertEquals(false, item.mediaMetadata.isBrowsable)
            assertNull(item.localConfiguration)
            assertNull(item.requestMetadata.mediaUri)
            assertNull(item.requestMetadata.extras)
            assertNull(item.mediaMetadata.artworkUri)
            assertArrayEquals(artworkBytes, item.mediaMetadata.artworkData)

            // Page > 0 returns empty list cleanly.
            val page1 =
                resolveLibraryChildrenDecision(
                    host = host,
                    currentPlayer = null,
                    parentId = MEDIA_ID_RECENT_ROOT,
                    page = 1,
                    pageSize = 10,
                )
            assertEquals(LibraryChildrenDecision.Items(emptyList()), page1)

            // Empty store returns 0 items.
            val emptyHost =
                FakePlaybackHost(
                    allowedLocalAudioDirs = listOf(allowedAudioDir),
                    playbackController = controller,
                    playbackResumptionCollaborator = FakeResumptionCollaborator(null),
                )
            val emptyChildren =
                resolveLibraryChildrenDecision(
                    host = emptyHost,
                    currentPlayer = null,
                    parentId = MEDIA_ID_RECENT_ROOT,
                    page = 0,
                    pageSize = 10,
                )
            assertEquals(LibraryChildrenDecision.Items(emptyList()), emptyChildren)
        }

    @Test
    fun `unsafe audio sources are rejected across browse display and playback resumption`() =
        runTest {
            val allowedAudioDir = File(tempDir, "audio").apply { mkdirs() }
            val outsideFile = File(tempDir, "secret.mp3").apply { writeText("secret") }
            val unsafeSources =
                listOf(
                    outsideFile.absolutePath,
                    "file:///etc/passwd",
                    "http://127.0.0.1/private.mp3",
                    "http://10.0.0.5/internal.mp3",
                    "content://com.example.provider/audio/1",
                )
            val emptyPlayer = ControllableResumptionPlayerHarness(mediaItemCount = 0).player
            for (unsafe in unsafeSources) {
                val controller = PodcastPlayerController(scope = backgroundScope)
                val host =
                    FakePlaybackHost(
                        allowedLocalAudioDirs = listOf(allowedAudioDir),
                        playbackController = controller,
                        playbackResumptionCollaborator =
                            FakeResumptionCollaborator(
                                persistedPlan = samplePlan(entryId = "ep-bad", source = unsafe)
                            ),
                    )
                val children =
                    resolveLibraryChildrenDecision(
                        host = host,
                        currentPlayer = null,
                        parentId = MEDIA_ID_RECENT_ROOT,
                        page = 0,
                        pageSize = 5,
                    )
                assertEquals(
                    LibraryChildrenDecision.Items(emptyList()),
                    children,
                    "Expected unsafe source $unsafe to be hidden from children",
                )
                assertThrows(UnsupportedOperationException::class.java) {
                    kotlinx.coroutines.runBlocking {
                        resolvePlaybackResumptionForDisplay(host, currentPlayer = null)
                    }
                }
                var configured = false
                assertThrows(UnsupportedOperationException::class.java) {
                    kotlinx.coroutines.runBlocking {
                        resolvePlaybackResumptionForPlayback(
                            host = host,
                            currentPlayer = emptyPlayer,
                            isSessionStillActive = { true },
                            isCastingActive = { false },
                            applyServicePlaybackConfig = { _, _ -> configured = true },
                            uriResolver = { null },
                            requireResolvedUri = false,
                        )
                    }
                }
                assertFalse(configured)
                assertFalse(controller.state.value.hasActiveEpisode)
            }
        }

    @Test
    fun `isForPlayback false resolves persisted and active sessions read-only and rejects invalid sessions`() =
        runTest {
            val env = TestRocheEnv(tempDir, "resumption_display.preferences_pb")
            try {
                val dao = env.database.dao()
                val baseTimeMs = 1_750_000_000_000L
                dao.upsertFeed(
                    FeedRow(
                        id = "pod-1",
                        title = "History Cast",
                        url = "https://pod.example.com/rss.xml",
                        feedType = "podcast",
                    ),
                    markDirty = false,
                )
                dao.upsertItem(
                    buildAudioRow(
                        id = "ep-canonical",
                        feedId = "pod-1",
                        entryKind = "podcast_episode",
                        title = "Fall of Rome",
                        duration = "20:00",
                        readProgress = 0.50,
                        interactionUpdatedAt =
                            formatUtcMillisIso(Instant.ofEpochMilli(baseTimeMs + 60_000L)),
                    ),
                    markDirty = false,
                )
                // Also insert finished, archived, and non-audio rows to verify rejection.
                dao.upsertItem(
                    buildAudioRow(
                        id = "ep-finished",
                        feedId = "pod-1",
                        entryKind = "podcast_episode",
                        title = "Done",
                    ),
                    markDirty = false,
                )
                env.repository.inbox.markFeedItemFinished("ep-finished")
                dao.upsertItem(
                    buildAudioRow(
                        id = "ep-archived",
                        feedId = "pod-1",
                        entryKind = "podcast_episode",
                        title = "Dismissed",
                        status = "archived",
                        inboxState = "unread",
                    ),
                    markDirty = false,
                )
                dao.upsertItem(
                    InboxItemRow(
                        id = "art-1",
                        feedId = "pod-1",
                        feedTitle = "History Cast",
                        title = "Essay",
                        url = "https://example.com/essay",
                        author = null,
                        summary = null,
                        contentText = null,
                        contentHtml = null,
                        contentType = "article",
                        status = "unread",
                        isFavorite = false,
                        isCachedOffline = false,
                        publishedAt = "2026-01-01T00:00:00Z",
                        createdAt = "2026-01-01T00:00:00Z",
                        readProgress = 0.0,
                        thumbnailMediaId = null,
                        duration = null,
                        entryKind = "article",
                    ),
                    markDirty = false,
                )

                val storeFile = File(tempDir, "session_display.json")
                val store = FilePlaybackSessionStore(storeFile, backgroundScope)
                store.scheduleSave(
                    PersistedPlaybackSession(
                        entryId = "ep-canonical",
                        positionMs = 120_000L,
                        durationMs = 1_200_000L,
                        savedAtEpochMs = baseTimeMs,
                        pausedAtEpochMs = baseTimeMs,
                        lastPersistedRoomProgress = 0.10,
                    )
                )
                store.awaitPendingWrites()

                val recordingBackend = RecordingAudioBackend()
                val controller =
                    createManagedPlayerController(
                        scope = backgroundScope,
                        repository = env.repository,
                        settingsRepository = env.settings,
                        sessionPersistence = store,
                        playerBackend = recordingBackend,
                    )
                val collaborator =
                    RepositoryPlaybackResumptionCollaborator(
                        repository = env.repository,
                        settingsRepository = env.settings,
                        sessionPersistence = store,
                        backgroundScope = backgroundScope,
                    )
                val artBytes = byteArrayOf(9, 8, 7)
                val host =
                    FakePlaybackHost(
                        allowedLocalAudioDirs = listOf(tempDir),
                        playbackController = controller,
                        playbackResumptionCollaborator = collaborator,
                        artworkLoader = { _, _ -> artBytes },
                    )

                // Persisted session resolved read-only with reconciled Room progress (0.50 * 20m =
                // 600_000ms).
                val displayResult =
                    resolvePlaybackResumptionForDisplay(host = host, currentPlayer = null)
                assertEquals(1, displayResult.mediaItems.size)
                assertEquals(0, displayResult.startIndex)
                assertEquals(600_000L, displayResult.startPositionMs)
                val displayItem = displayResult.mediaItems.single()
                assertEquals("ep-canonical", displayItem.mediaId)
                assertEquals("Fall of Rome", displayItem.mediaMetadata.title?.toString())
                assertEquals("History Cast", displayItem.mediaMetadata.artist?.toString())
                assertArrayEquals(artBytes, displayItem.mediaMetadata.artworkData)
                assertNull(displayItem.localConfiguration)
                assertNull(displayItem.requestMetadata.mediaUri)
                // Strictly read-only: controller & backend were untouched!
                assertFalse(controller.state.value.hasActiveEpisode)
                assertFalse(controller.state.value.isPlaying)
                assertEquals(0, recordingBackend.loadAndPlayCalls.size)
                assertEquals(0, recordingBackend.attachCalls.size)

                // Rejected sessions: finished, dismissed/archived, non-audio, deleted.
                for (badId in listOf("ep-finished", "ep-archived", "art-1", "ep-deleted")) {
                    store.scheduleSave(
                        PersistedPlaybackSession(
                            entryId = badId,
                            positionMs = 30_000L,
                            durationMs = 600_000L,
                            savedAtEpochMs = baseTimeMs,
                        )
                    )
                    store.awaitPendingWrites()
                    assertThrows(UnsupportedOperationException::class.java) {
                        kotlinx.coroutines.runBlocking {
                            resolvePlaybackResumptionForDisplay(host = host, currentPlayer = null)
                        }
                    }
                    assertFalse(controller.state.value.hasActiveEpisode)
                }

                // Active / restored-paused session in controller returns live metadata & position
                // read-only.
                val entry = env.repository.inbox.loadInboxEntry("ep-canonical")!!
                assertTrue(
                    controller.restorePausedEntry(
                        entry = entry,
                        sourceUriOrPath = "https://cdn.example.com/ep-canonical.mp3",
                        positionMs = 444_000L,
                        durationMs = 1_200_000L,
                        speed = 1.25f,
                        skipSilenceEnabled = true,
                        expectedGeneration = controller.currentSessionGeneration(),
                    )
                )
                val activeDisplay =
                    resolvePlaybackResumptionForDisplay(host = host, currentPlayer = null)
                assertEquals("ep-canonical", activeDisplay.mediaItems.single().mediaId)
                assertEquals(444_000L, activeDisplay.startPositionMs)
                assertFalse(controller.state.value.isPlaying)
                assertTrue(controller.needsBackendLoad)
            } finally {
                env.close()
            }
        }

    @Test
    fun `isForPlayback true cold-starts podcast with smart rewind full settings Media3 attach STATE_READY sync and auto-advance`() =
        runTest {
            val env = TestRocheEnv(tempDir, "resumption_podcast.preferences_pb")
            val mainDispatcher = InlineEventLoopDispatcher(Thread.currentThread())
            val backendScope = CoroutineScope(SupervisorJob() + mainDispatcher)
            try {
                val dao = env.database.dao()
                val baseTimeMs = 1_750_000_000_000L
                val resumeNowMs = baseTimeMs + 900_000L // +15 min pause -> 10s Smart Rewind
                dao.upsertFeed(
                    FeedRow(
                        id = "pod-1",
                        title = "Science Pod",
                        url = "https://pod.example.com/feed.xml",
                        feedType = "podcast",
                        customPlaybackSpeed = 1.5f,
                        skipSilence = true,
                        volumeBoost = VolumeBoost.MEDIUM_BOOST.wireValue,
                        skipEndingSecs = 30,
                    ),
                    markDirty = false,
                )
                dao.upsertItem(
                    buildAudioRow(
                        id = "ep-1",
                        feedId = "pod-1",
                        entryKind = "podcast_episode",
                        title = "Quantum Basics",
                        duration = "10:00",
                    ),
                    markDirty = false,
                )
                dao.upsertItem(
                    buildAudioRow(
                        id = "ep-2",
                        feedId = "pod-1",
                        entryKind = "podcast_episode",
                        title = "Quantum Part 2",
                        duration = "12:00",
                    ),
                    markDirty = false,
                )
                env.repository.audioQueue.enqueue("ep-2", placement = AudioQueuePlacement.END)

                val storeFile = File(tempDir, "session_podcast.json")
                val store = FilePlaybackSessionStore(storeFile, backgroundScope)
                // Persisted while actively playing (wasPlaying = true, pausedAtEpochMs = null) ->
                // savedAtEpochMs drives Smart Rewind!
                store.scheduleSave(
                    PersistedPlaybackSession(
                        entryId = "ep-1",
                        positionMs = 300_000L,
                        durationMs = 600_000L,
                        savedAtEpochMs = baseTimeMs,
                        pausedAtEpochMs = null,
                        wasPlaying = true,
                    )
                )
                store.awaitPendingWrites()

                // Player that becomes STATE_READY *before* MediaController finishes connecting!
                val connectDeferred = CompletableDeferred<Media3SessionClient>()
                val harness =
                    ControllableResumptionPlayerHarness(
                        mediaItemCount = 0,
                        durationMs = 615_000L,
                    )
                val backend =
                    Media3AudioBackend(
                        appContext = null,
                        allowedLocalDirs = listOf(tempDir),
                        parentScope = backendScope,
                        mainDispatcher = mainDispatcher,
                        uriResolver = { null },
                        customClientConnector = {
                            val future =
                                com.google.common.util.concurrent.SettableFuture.create<
                                    Media3SessionClient
                                >()
                            connectDeferred.invokeOnCompletion {
                                future.set(connectDeferred.getCompleted())
                            }
                            future
                        },
                    )
                val orchestrator =
                    PodcastPlaybackOrchestrator(
                        repository = env.repository,
                        settingsRepository = env.settings,
                        sessionPersistence = store,
                    )
                val controller =
                    createManagedPlayerController(
                        scope = backendScope,
                        repository = env.repository,
                        settingsRepository = env.settings,
                        sessionPersistence = store,
                        orchestrator = orchestrator,
                        playerBackend = backend,
                        clockMs = { resumeNowMs },
                    )
                val collaborator =
                    RepositoryPlaybackResumptionCollaborator(
                        repository = env.repository,
                        settingsRepository = env.settings,
                        sessionPersistence = store,
                        backgroundScope = backgroundScope,
                    )
                val artBytes = byteArrayOf(4, 5, 6)
                val host =
                    FakePlaybackHost(
                        allowedLocalAudioDirs = listOf(tempDir),
                        playbackController = controller,
                        playbackResumptionCollaborator = collaborator,
                        artworkLoader = { _, _ -> artBytes },
                    )

                var appliedPlan: ResumablePlaybackPlan? = null
                var appliedMediaItem: MediaItem? = null
                val resumptionResult =
                    resolvePlaybackResumptionForPlayback(
                        host = host,
                        currentPlayer = harness.player,
                        isSessionStillActive = { true },
                        isCastingActive = { false },
                        applyServicePlaybackConfig = { plan, item ->
                            appliedPlan = plan
                            appliedMediaItem = item
                        },
                        clockMs = { resumeNowMs },
                        uriResolver = { null },
                        requireResolvedUri = false,
                    )
                mainDispatcher.drainQueue()

                // 1. Smart Rewind applied (-10s: 300_000 -> 290_000), and pausedAtEpochMs cleared
                // so ForwardingPlayer.play() won't double-rewind!
                assertEquals(290_000L, resumptionResult.startPositionMs)
                assertEquals("ep-1", resumptionResult.mediaItems.single().mediaId)
                assertNull(controller.consumeSmartRewindTargetMs(nowEpochMs = resumeNowMs))

                // 2. Service config callback received full podcast settings + artwork.
                val resolvedPlan = requireNotNull(appliedPlan)
                assertEquals(AudioMediaCategory.SPOKEN_WORD, resolvedPlan.mediaCategory)
                assertEquals(1.5f, resolvedPlan.playbackSpeed)
                assertTrue(resolvedPlan.skipSilenceEnabled)
                assertEquals(VolumeBoost.MEDIUM_BOOST, resolvedPlan.volumeBoost)
                assertTrue(resolvedPlan.hasNextQueuedAudio)
                assertEquals(30, resolvedPlan.skipEndingSecs)
                assertArrayEquals(artBytes, appliedMediaItem?.mediaMetadata?.artworkData)

                // 3. Controller synchronized cleanly without duplicate Media3 setMediaItem/prepare.
                assertEquals("ep-1", controller.state.value.currentEntryId)
                assertTrue(controller.state.value.isPlaying)
                assertTrue(controller.state.value.isBuffering)
                assertEquals(290_000L, controller.state.value.positionMs)
                assertEquals(1.5f, controller.state.value.playbackSpeed)
                assertTrue(controller.state.value.skipSilenceEnabled)
                assertEquals(VolumeBoost.MEDIUM_BOOST, controller.state.value.volumeBoost)
                assertTrue(controller.state.value.hasNextQueuedAudio)
                assertFalse(controller.needsBackendLoad)
                assertEquals(0, harness.setMediaItemCount.get())
                assertEquals(0, harness.prepareCount.get())
                assertEquals(0, harness.playCount.get())

                // 4. Simulate Media3 setting the item and reaching STATE_READY BEFORE
                // MediaController finishes connecting!
                harness.mediaItemCount = 1
                harness.currentMediaId = "ep-1"
                harness.currentPositionMs = 291_000L
                harness.playbackState = Player.STATE_READY
                harness.playWhenReady = true
                connectDeferred.complete(harness)
                mainDispatcher.drainQueue()
                controller.cancelAutoTickerForTest()

                // Backend immediately synced STATE_READY without calling setMediaItem/prepare/play!
                assertEquals(0, harness.setMediaItemCount.get())
                assertEquals(0, harness.prepareCount.get())
                assertEquals(0, harness.playCount.get())
                assertTrue(backend.activeLoadId != 0L)
                assertTrue(controller.state.value.isPlaying)
                assertFalse(controller.state.value.isBuffering)
                assertEquals(615_000L, controller.state.value.durationMs)
                assertEquals(291_000L, backend.currentPositionMs())

                // 5. Opening MainActivity later and running restorePersistedSessionIfNeeded is a
                // no-op and does not clobber live playback.
                assertFalse(orchestrator.restorePersistedSessionIfNeeded(controller))
                assertTrue(controller.state.value.isPlaying)
                assertEquals("ep-1", controller.state.value.currentEntryId)

                // 6. Background playback recording & top-of-queue enqueue ran cleanly.
                collaborator.awaitPendingPlaybackRecording()
                val queueIds = env.repository.audioQueue.getQueueEntryIds()
                assertEquals(listOf("ep-1", "ep-2"), queueIds)
                assertNotNull(env.repository.inbox.loadInboxEntry("ep-1")?.readAt)

                // 7. Completion auto-advances to ep-2 cleanly!
                harness.playbackState = Player.STATE_ENDED
                harness.notifyPlaybackStateChanged(Player.STATE_ENDED)
                val autoAdvanceDeadlineNs = System.nanoTime() + 5_000_000_000L
                while (
                    controller.state.value.currentEntryId != "ep-2" &&
                        System.nanoTime() < autoAdvanceDeadlineNs
                ) {
                    mainDispatcher.drainQueue()
                    Thread.sleep(5L)
                }
                mainDispatcher.drainQueue()
                controller.cancelAutoTickerForTest()
                assertEquals("ep-2", controller.state.value.currentEntryId)
                assertTrue(env.repository.inbox.loadInboxEntry("ep-1")!!.isFinished)
            } finally {
                backendScope.cancel()
                env.close()
            }
        }

    @Test
    fun `isForPlayback true enforces music-safe defaults and bypasses smart rewind for songs`() =
        runTest {
            val env = TestRocheEnv(tempDir, "resumption_music.preferences_pb")
            try {
                val dao = env.database.dao()
                val baseTimeMs = 1_750_000_000_000L
                val resumeNowMs = baseTimeMs + 1_200_000L // +20 min pause
                dao.upsertFeed(
                    FeedRow(
                        id = "mix-feed",
                        title = "Music Feed",
                        url = "https://music.example.com/feed.xml",
                        feedType = "podcast",
                        customPlaybackSpeed = 1.75f,
                        skipSilence = true,
                        volumeBoost = VolumeBoost.HEAVY_BOOST.wireValue,
                        skipIntroSecs = 15,
                        skipEndingSecs = 30,
                    ),
                    markDirty = false,
                )
                dao.upsertItem(
                    buildAudioRow(
                        id = "song-1",
                        feedId = "mix-feed",
                        entryKind = "song",
                        title = "Midnight City",
                        duration = "04:03",
                    ),
                    markDirty = false,
                )
                dao.upsertEntry(
                    checkNotNull(dao.getEntryById("song-1")).copy(kind = EntryKind.SONG.wireValue)
                )
                val store = FilePlaybackSessionStore(File(tempDir, "song.json"), backgroundScope)
                store.scheduleSave(
                    PersistedPlaybackSession(
                        entryId = "song-1",
                        positionMs = 120_000L,
                        durationMs = 243_000L,
                        savedAtEpochMs = baseTimeMs,
                        pausedAtEpochMs = baseTimeMs,
                    )
                )
                store.awaitPendingWrites()

                val recordingBackend = RecordingAudioBackend()
                val controller =
                    createManagedPlayerController(
                        scope = backgroundScope,
                        repository = env.repository,
                        settingsRepository = env.settings,
                        sessionPersistence = store,
                        playerBackend = recordingBackend,
                        clockMs = { resumeNowMs },
                    )
                val collaborator =
                    RepositoryPlaybackResumptionCollaborator(
                        repository = env.repository,
                        settingsRepository = env.settings,
                        sessionPersistence = store,
                        backgroundScope = backgroundScope,
                    )
                val host =
                    FakePlaybackHost(
                        allowedLocalAudioDirs = listOf(tempDir),
                        playbackController = controller,
                        playbackResumptionCollaborator = collaborator,
                    )
                val emptyPlayer = ControllableResumptionPlayerHarness(mediaItemCount = 0).player

                var appliedPlan: ResumablePlaybackPlan? = null
                val result =
                    resolvePlaybackResumptionForPlayback(
                        host = host,
                        currentPlayer = emptyPlayer,
                        isSessionStillActive = { true },
                        isCastingActive = { false },
                        applyServicePlaybackConfig = { plan, _ -> appliedPlan = plan },
                        clockMs = { resumeNowMs },
                        uriResolver = { null },
                        requireResolvedUri = false,
                    )

                // Exact position preserved (Smart Rewind bypassed for MUSIC).
                val musicPlan = requireNotNull(appliedPlan)
                assertEquals(120_000L, result.startPositionMs)
                assertEquals(AudioMediaCategory.MUSIC, musicPlan.mediaCategory)
                assertEquals(1.0f, musicPlan.playbackSpeed)
                assertFalse(musicPlan.skipSilenceEnabled)
                assertEquals(VolumeBoost.OFF, musicPlan.volumeBoost)
                assertEquals(0, musicPlan.skipEndingSecs)
                assertEquals(
                    C.AUDIO_CONTENT_TYPE_MUSIC,
                    buildAudioAttributes(musicPlan.mediaCategory).contentType,
                )
                assertEquals(0, recordingBackend.loadAndPlayCalls.size)
                assertEquals(1, recordingBackend.attachCalls.size)
                assertEquals(AudioMediaCategory.MUSIC, controller.state.value.mediaCategory)
                assertEquals(1.0f, controller.state.value.playbackSpeed)
                assertFalse(controller.state.value.skipSilenceEnabled)
                assertEquals(VolumeBoost.OFF, controller.state.value.volumeBoost)
            } finally {
                env.close()
            }
        }

    @Test
    fun `isForPlayback true honors restored-paused live edits deferred STATE_IDLE sync and outro bypass`() =
        runTest {
            val mainDispatcher = InlineEventLoopDispatcher(Thread.currentThread())
            val backendScope = CoroutineScope(SupervisorJob() + mainDispatcher)
            try {
                val baseTimeMs = 1_750_000_000_000L
                val resumeNowMs = baseTimeMs + 120_000L // +2 min pause -> 3s Smart Rewind
                val harness =
                    ControllableResumptionPlayerHarness(
                        mediaItemCount = 0,
                        durationMs = 600_000L,
                    )
                val backend =
                    Media3AudioBackend(
                        appContext = null,
                        allowedLocalDirs = listOf(tempDir),
                        parentScope = backendScope,
                        mainDispatcher = mainDispatcher,
                        uriResolver = { null },
                        customClientConnector = { Futures.immediateFuture(harness) },
                    )
                var completed = false
                val controller =
                    PodcastPlayerController(
                        scope = backendScope,
                        backend = backend,
                        onEpisodeCompleted = { _, _ -> completed = true },
                        clockMs = { resumeNowMs },
                    )
                val entry =
                    sampleResumptionInboxEntry(
                        id = "ep-outro",
                        title = "Outro Test",
                        url = "https://pod.example.com/outro",
                        feedTitle = "Pod",
                        audioUrl = "https://cdn.example.com/outro.mp3",
                        duration = "10:00",
                    )
                // Restore paused at 585s (inside 30s outro of 600s), user changed speed to 1.4x.
                assertTrue(
                    controller.restorePausedEntry(
                        entry = entry,
                        sourceUriOrPath = "https://cdn.example.com/outro.mp3",
                        positionMs = 585_000L,
                        durationMs = 600_000L,
                        speed = 1.4f,
                        skipSilenceEnabled = true,
                        expectedGeneration = controller.currentSessionGeneration(),
                        skipEndingSecs = 30,
                        pausedAtEpochMs = baseTimeMs,
                    )
                )
                val host =
                    FakePlaybackHost(
                        allowedLocalAudioDirs = listOf(tempDir),
                        playbackController = controller,
                        playbackResumptionCollaborator = FakeResumptionCollaborator(null),
                    )

                val result =
                    resolvePlaybackResumptionForPlayback(
                        host = host,
                        currentPlayer = harness.player,
                        isSessionStillActive = { true },
                        isCastingActive = { false },
                        applyServicePlaybackConfig = { _, _ -> },
                        clockMs = { resumeNowMs },
                        uriResolver = { null },
                        requireResolvedUri = false,
                    )
                mainDispatcher.drainQueue()

                // 585_000 - 3_000 Smart Rewind = 582_000 (still inside 30s outro >= 570_000).
                assertEquals(582_000L, result.startPositionMs)
                assertEquals(1.4f, controller.state.value.playbackSpeed)
                assertFalse(controller.needsBackendLoad)
                // Connected while player was still STATE_IDLE (mediaItemCount == 0): no error,
                // no setMediaItem/prepare/play issued by backend!
                assertEquals(0, harness.setMediaItemCount.get())
                assertEquals(0, harness.prepareCount.get())
                assertEquals(0, harness.playCount.get())
                assertTrue(controller.state.value.isBuffering)

                // Now Media3 loads the item and transitions BUFFERING -> READY.
                harness.mediaItemCount = 1
                harness.currentMediaId = "ep-outro"
                harness.currentPositionMs = 582_000L
                harness.playWhenReady = true
                harness.playbackState = Player.STATE_BUFFERING
                harness.notifyPlaybackStateChanged(Player.STATE_BUFFERING)
                harness.playbackState = Player.STATE_READY
                harness.notifyPlaybackStateChanged(Player.STATE_READY)
                controller.cancelAutoTickerForTest()

                assertTrue(controller.state.value.isPlaying)
                assertFalse(controller.state.value.isBuffering)

                // Tick inside outro must NOT trigger skip-ending because skipEndingBypassed=true!
                harness.currentPositionMs = 584_000L
                backend.syncVolatileStateFromPlayer(harness.player)
                assertTrue(controller.advanceSingleTick(tickCount = 1))
                assertFalse(completed)
                assertTrue(controller.state.value.isPlaying)
            } finally {
                backendScope.cancel()
            }
        }

    @Test
    fun `race safety preserves already-loaded player and aborts if user starts another episode concurrently`() =
        runTest {
            val recordingBackend = RecordingAudioBackend()
            val controller =
                PodcastPlayerController(scope = backgroundScope, backend = recordingBackend)

            // Race 1: Player ALREADY has mediaItemCount > 0 on entry -> returns existing item &
            // live position without resetting playback or touching controller/service config.
            val loadedHarness =
                ControllableResumptionPlayerHarness(
                    mediaItemCount = 1,
                    currentMediaId = "ep-already-loaded",
                    currentPositionMs = 77_000L,
                )
            var configCalls = 0
            val loadedHost =
                FakePlaybackHost(
                    allowedLocalAudioDirs = listOf(tempDir),
                    playbackController = controller,
                    playbackResumptionCollaborator =
                        FakeResumptionCollaborator(samplePlan(entryId = "ep-persisted")),
                )
            val alreadyLoadedResult =
                resolvePlaybackResumptionForPlayback(
                    host = loadedHost,
                    currentPlayer = loadedHarness.player,
                    isSessionStillActive = { true },
                    isCastingActive = { false },
                    applyServicePlaybackConfig = { _, _ -> configCalls++ },
                    uriResolver = { null },
                    requireResolvedUri = false,
                )
            assertEquals("ep-already-loaded", alreadyLoadedResult.mediaItems.single().mediaId)
            assertEquals(77_000L, alreadyLoadedResult.startPositionMs)
            assertEquals(0, configCalls)
            assertEquals(0, recordingBackend.attachCalls.size)
            assertFalse(controller.state.value.hasActiveEpisode)

            // Race 2: User starts another episode concurrently while resumption is suspended
            // loading artwork -> resumption aborts cleanly and does not clobber the new episode!
            val artworkStarted = CompletableDeferred<Unit>()
            val releaseArtwork = CompletableDeferred<ByteArray?>()
            val emptyHarness = ControllableResumptionPlayerHarness(mediaItemCount = 0)
            val raceHost =
                FakePlaybackHost(
                    allowedLocalAudioDirs = listOf(tempDir),
                    playbackController = controller,
                    playbackResumptionCollaborator =
                        FakeResumptionCollaborator(samplePlan(entryId = "ep-old")),
                    artworkLoader = { _, _ ->
                        artworkStarted.complete(Unit)
                        releaseArtwork.await()
                    },
                )
            val resumptionJob = async {
                runCatching {
                    resolvePlaybackResumptionForPlayback(
                        host = raceHost,
                        currentPlayer = emptyHarness.player,
                        isSessionStillActive = { true },
                        isCastingActive = { false },
                        applyServicePlaybackConfig = { _, _ -> configCalls++ },
                        uriResolver = { null },
                        requireResolvedUri = false,
                    )
                }
            }
            artworkStarted.await()

            // User taps a different episode in Roche while resumption is awaiting artwork.
            controller.playEntry(
                entry =
                    sampleResumptionInboxEntry(
                        id = "ep-user-choice",
                        title = "User Choice",
                        url = "https://pod.example.com/user",
                        feedTitle = "Pod",
                        audioUrl = "https://cdn.example.com/user.mp3",
                        duration = "10:00",
                    ),
                sourceUriOrPath = "https://cdn.example.com/user.mp3",
                speed = 1.25f,
                skipSilenceEnabled = false,
            )
            releaseArtwork.complete(byteArrayOf(1, 2, 3))

            val outcome = resumptionJob.await()
            assertTrue(outcome.isFailure)
            assertTrue(outcome.exceptionOrNull() is IllegalStateException)
            assertEquals(0, configCalls)
            assertEquals("ep-user-choice", controller.state.value.currentEntryId)
            assertEquals(0, recordingBackend.attachCalls.size)

            // Race 3: Player receives a media item while resumption is suspended -> aborts cleanly.
            val controller2 =
                PodcastPlayerController(scope = backgroundScope, backend = RecordingAudioBackend())
            val artStarted2 = CompletableDeferred<Unit>()
            val releaseArt2 = CompletableDeferred<ByteArray?>()
            val playerRaceHarness = ControllableResumptionPlayerHarness(mediaItemCount = 0)
            val raceHost2 =
                FakePlaybackHost(
                    allowedLocalAudioDirs = listOf(tempDir),
                    playbackController = controller2,
                    playbackResumptionCollaborator =
                        FakeResumptionCollaborator(samplePlan(entryId = "ep-old-2")),
                    artworkLoader = { _, _ ->
                        artStarted2.complete(Unit)
                        releaseArt2.await()
                    },
                )
            val job2 = async {
                runCatching {
                    resolvePlaybackResumptionForPlayback(
                        host = raceHost2,
                        currentPlayer = playerRaceHarness.player,
                        isSessionStillActive = { true },
                        isCastingActive = { false },
                        applyServicePlaybackConfig = { _, _ -> configCalls++ },
                        uriResolver = { null },
                        requireResolvedUri = false,
                    )
                }
            }
            artStarted2.await()
            playerRaceHarness.mediaItemCount = 1
            playerRaceHarness.currentMediaId = "ep-other-player-load"
            releaseArt2.complete(null)

            val outcome2 = job2.await()
            assertTrue(outcome2.isFailure)
            assertTrue(outcome2.exceptionOrNull() is IllegalStateException)
            assertEquals(0, configCalls)
            assertFalse(controller2.state.value.hasActiveEpisode)
        }

    @Test
    fun `resolveSafeServiceMediaItems buildPlayableResumptionMediaItem and replaceMediaItem strip requestMetadata mediaUri while keeping localConfiguration uri`() {
        val allowedAudioDir = File(tempDir, "audio").apply { mkdirs() }
        val localMp3 = File(allowedAudioDir, "ep-secret.mp3").apply { writeText("audio") }
        val localUri = StubUri("file://${localMp3.absolutePath}")
        val artworkBytes = byteArrayOf(10, 20, 30)

        // 1. resolveSafeServiceMediaItems accepts a trusted item carrying requestMetadata.mediaUri,
        // keeps the validated URI in localConfiguration, and strips requestMetadata.mediaUri.
        val incomingItem =
            buildPlaybackMediaItem(
                entryId = "ep-secret",
                uri = localUri,
                baseMetadata =
                    buildMedia3Metadata(
                        AudioPlaybackMetadata(
                            entryId = "ep-secret",
                            episodeTitle = "Secret Local",
                            podcastTitle = "Pod",
                            artworkUrl = null,
                            durationMs = 300_000L,
                        ),
                        artworkBytes,
                    ),
                remoteAudioUrl = null,
                publicArtworkUrl = null,
            )
        assertEquals(localUri, incomingItem.requestMetadata.mediaUri)
        val resolved =
            resolveSafeServiceMediaItems(
                isTrustedCaller = true,
                mediaItems = listOf(incomingItem),
                allowedLocalDirs = listOf(allowedAudioDir),
            )
        assertEquals(1, resolved.size)
        val sanitized = resolved.single()
        assertEquals(localUri, sanitized.localConfiguration?.uri)
        assertNull(sanitized.requestMetadata.mediaUri)

        // 2. buildPlayableResumptionMediaItem sets localConfiguration.uri without setting
        // requestMetadata.mediaUri.
        val localPlan =
            samplePlan(
                entryId = "ep-secret",
                source = localMp3.absolutePath,
                artworkUrl = null,
            )
        val resumptionItem = buildPlayableResumptionMediaItem(localPlan, localUri, artworkBytes)
        assertEquals(localUri, resumptionItem.localConfiguration?.uri)
        assertNull(resumptionItem.requestMetadata.mediaUri)
        assertArrayEquals(artworkBytes, resumptionItem.mediaMetadata.artworkData)

        // 3. applyMediaMetadataToBackendPlayer re-attaches requestMetadata.mediaUri transiently on
        // replaceMediaItem so resolveSafeServiceMediaItems validates it across IPC and strips it
        // again.
        val mainDispatcher = InlineEventLoopDispatcher(Thread.currentThread())
        val parentScope = CoroutineScope(SupervisorJob() + mainDispatcher)
        val harness =
            ControllableResumptionPlayerHarness(
                mediaItemCount = 1,
                currentMediaId = "ep-secret",
                playbackState = Player.STATE_READY,
                playWhenReady = true,
            )
        val backend =
            Media3AudioBackend(
                appContext = null,
                allowedLocalDirs = listOf(allowedAudioDir),
                parentScope = parentScope,
                mainDispatcher = mainDispatcher,
                uriResolver = { source ->
                    if (source == localMp3.absolutePath) localUri else null
                },
                customClientConnector = { Futures.immediateFuture(harness) },
            )
        try {
            backend.attachToRunningSession(
                AudioLoadRequest(
                    source = localMp3.absolutePath,
                    initialPositionMs = 15_000L,
                    fallbackDurationMs = 300_000L,
                    speed = 1.0f,
                    metadata =
                        AudioPlaybackMetadata(
                            entryId = "ep-secret",
                            episodeTitle = "Secret Local",
                            podcastTitle = "Pod",
                            artworkUrl = "https://cdn.example.com/art.jpg",
                            durationMs = 300_000L,
                        ),
                )
            )
            mainDispatcher.drainQueue()
            backend.applyLoadedArtworkOnMain("https://cdn.example.com/art.jpg", artworkBytes)
            assertEquals(1, harness.replacedMediaItems.size)
            val replaced = harness.replacedMediaItems.single()
            assertEquals(localUri, replaced.requestMetadata.mediaUri)
            val reValidated =
                resolveSafeServiceMediaItems(
                    isTrustedCaller = true,
                    mediaItems = listOf(replaced),
                    allowedLocalDirs = listOf(allowedAudioDir),
                )
            assertEquals(1, reValidated.size)
            assertEquals(localUri, reValidated.single().localConfiguration?.uri)
            assertNull(reValidated.single().requestMetadata.mediaUri)
            assertArrayEquals(artworkBytes, reValidated.single().mediaMetadata.artworkData)
        } finally {
            parentScope.cancel()
        }
    }

    @Test
    fun `RocheMediaButtonReceiver gate and artwork timeout budgets prevent empty FGS cold-starts and playback stalls`() =
        runTest {
            val missingFile = File(tempDir, "missing_session.json")
            val emptyFile = File(tempDir, "empty_session.json").apply { writeBytes(ByteArray(0)) }
            val nonEmptyFile = File(tempDir, "valid_session.json").apply { writeText("{}") }
            val dir = File(tempDir, "not_a_file").apply { mkdirs() }

            assertTrue(
                shouldStartMediaButtonResumptionService(
                    hasActiveEpisodeInMemory = true,
                    sessionFile = null,
                )
            )
            assertTrue(
                shouldStartMediaButtonResumptionService(
                    hasActiveEpisodeInMemory = false,
                    sessionFile = nonEmptyFile,
                )
            )
            assertFalse(
                shouldStartMediaButtonResumptionService(
                    hasActiveEpisodeInMemory = false,
                    sessionFile = null,
                )
            )
            assertFalse(
                shouldStartMediaButtonResumptionService(
                    hasActiveEpisodeInMemory = false,
                    sessionFile = missingFile,
                )
            )
            assertFalse(
                shouldStartMediaButtonResumptionService(
                    hasActiveEpisodeInMemory = false,
                    sessionFile = emptyFile,
                )
            )
            assertFalse(
                shouldStartMediaButtonResumptionService(
                    hasActiveEpisodeInMemory = false,
                    sessionFile = dir,
                )
            )

            // Display query uses full 2_500ms budget; active playback start uses fast 350ms budget.
            val controller = PodcastPlayerController(scope = backgroundScope)
            val observedTimeouts = CopyOnWriteArrayList<Long>()
            val host =
                FakePlaybackHost(
                    allowedLocalAudioDirs = listOf(tempDir),
                    playbackController = controller,
                    playbackResumptionCollaborator =
                        FakeResumptionCollaborator(samplePlan(entryId = "ep-budget")),
                    artworkLoaderWithTimeout = { _, _, timeoutMs ->
                        observedTimeouts += timeoutMs
                        null
                    },
                )
            resolvePlaybackResumptionForDisplay(host = host, currentPlayer = null)
            resolvePlaybackResumptionForPlayback(
                host = host,
                currentPlayer = ControllableResumptionPlayerHarness(mediaItemCount = 0).player,
                isSessionStillActive = { true },
                isCastingActive = { false },
                applyServicePlaybackConfig = { _, _ -> },
                uriResolver = { null },
                requireResolvedUri = false,
            )
            assertEquals(
                listOf(RESUMPTION_ARTWORK_TIMEOUT_MS, PLAYBACK_START_ARTWORK_TIMEOUT_MS),
                observedTimeouts,
            )
        }

    @Test
    fun `syncAttachedBackendClientOnMain catches up STATE_ENDED playerError and reconciles pending mutations during async connect`() {
        val mainDispatcher = InlineEventLoopDispatcher(Thread.currentThread())
        val parentScope = CoroutineScope(SupervisorJob() + mainDispatcher)
        try {
            // 1. Player already STATE_ENDED when MediaController finishes connecting.
            val endedFuture = SettableFuture.create<Media3SessionClient>()
            val endedHarness =
                ControllableResumptionPlayerHarness(
                    mediaItemCount = 1,
                    currentMediaId = "ep-ended",
                    playbackState = Player.STATE_ENDED,
                    playWhenReady = true,
                )
            val endedBackend =
                Media3AudioBackend(
                    appContext = null,
                    allowedLocalDirs = listOf(tempDir),
                    parentScope = parentScope,
                    mainDispatcher = mainDispatcher,
                    uriResolver = { null },
                    customClientConnector = { endedFuture },
                )
            val completedIds = CopyOnWriteArrayList<String>()
            val endedController =
                PodcastPlayerController(
                    scope = parentScope,
                    backend = endedBackend,
                    onEpisodeCompleted = { _, id -> completedIds += id },
                )
            assertTrue(
                endedController.attachServiceResumedEntry(
                    plan = samplePlan(entryId = "ep-ended"),
                    startPositionMs = 595_000L,
                    artworkBytes = null,
                    expectedGeneration = endedController.currentSessionGeneration(),
                )
            )
            mainDispatcher.drainQueue()
            endedFuture.set(endedHarness)
            mainDispatcher.drainQueue()
            assertEquals(listOf("ep-ended"), completedIds)

            // 2. Player already has non-null playerError when MediaController connects.
            val errorFuture = SettableFuture.create<Media3SessionClient>()
            val playbackErr =
                TestResumptionPlaybackException(
                    "network down",
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                )
            val errorHarness =
                ControllableResumptionPlayerHarness(
                    mediaItemCount = 1,
                    currentMediaId = "ep-err",
                    playbackState = Player.STATE_IDLE,
                    playerError = playbackErr,
                )
            val errorBackend =
                Media3AudioBackend(
                    appContext = null,
                    allowedLocalDirs = listOf(tempDir),
                    parentScope = parentScope,
                    mainDispatcher = mainDispatcher,
                    uriResolver = { null },
                    customClientConnector = { errorFuture },
                )
            val errors = CopyOnWriteArrayList<String>()
            val errorController =
                PodcastPlayerController(
                    scope = parentScope,
                    backend = errorBackend,
                    onPlaybackError = { errors += it },
                )
            assertTrue(
                errorController.attachServiceResumedEntry(
                    plan = samplePlan(entryId = "ep-err"),
                    startPositionMs = 60_000L,
                    artworkBytes = null,
                    expectedGeneration = errorController.currentSessionGeneration(),
                )
            )
            mainDispatcher.drainQueue()
            errorFuture.set(errorHarness)
            mainDispatcher.drainQueue()
            assertTrue(errorController.isBackendFailed)
            assertEquals(0L, errorBackend.activeLoadId)
            assertTrue(errorBackend.failedLoadId != 0L)
            assertFalse(errorController.state.value.isPlaying)
            assertEquals(1, errors.size)

            // 3. Pending pause, speed, seek, and service-command mutations while MediaController
            // connect is in flight and service player is STATE_BUFFERING (playWhenReady = true).
            val connectFuture = SettableFuture.create<Media3SessionClient>()
            val bufferingHarness =
                ControllableResumptionPlayerHarness(
                    mediaItemCount = 1,
                    currentMediaId = "ep-reconcile",
                    currentPositionMs = 180_000L,
                    playbackState = Player.STATE_BUFFERING,
                    playWhenReady = true,
                )
            val reconcileBackend =
                Media3AudioBackend(
                    appContext = null,
                    allowedLocalDirs = listOf(tempDir),
                    parentScope = parentScope,
                    mainDispatcher = mainDispatcher,
                    uriResolver = { null },
                    customClientConnector = { connectFuture },
                )
            val reconcileController =
                PodcastPlayerController(scope = parentScope, backend = reconcileBackend)
            assertTrue(
                reconcileController.attachServiceResumedEntry(
                    plan =
                        samplePlan(entryId = "ep-reconcile")
                            .copy(
                                positionMs = 180_000L,
                                playbackSpeed = 1.25f,
                                skipSilenceEnabled = true,
                                volumeBoost = VolumeBoost.MEDIUM_BOOST,
                                hasNextQueuedAudio = false,
                                mediaCategory = AudioMediaCategory.SPOKEN_WORD,
                            ),
                    startPositionMs = 180_000L,
                    artworkBytes = null,
                    expectedGeneration = reconcileController.currentSessionGeneration(),
                )
            )
            mainDispatcher.drainQueue()

            // User mutates playback state BEFORE MediaController finishes connecting!
            reconcileController.togglePlayPause()
            reconcileController.setPlaybackSpeed(1.75f)
            reconcileController.seekToMs(320_000L)
            reconcileController.setSkipSilence(false)
            reconcileController.setVolumeBoost(VolumeBoost.HEAVY_BOOST)
            reconcileController.updateHasNextQueuedAudio(true)
            reconcileController.updateMediaCategory(AudioMediaCategory.MUSIC)
            mainDispatcher.drainQueue()
            assertFalse(reconcileController.state.value.isPlaying)

            // MediaController finishes connecting while service player was still BUFFERING &
            // playWhenReady = true.
            connectFuture.set(bufferingHarness)
            mainDispatcher.drainQueue()

            // Controller MUST stay paused (not un-paused!) and every mutation reconciled!
            assertEquals(1, bufferingHarness.pauseCount.get())
            assertFalse(bufferingHarness.playWhenReady)
            assertFalse(reconcileController.state.value.isPlaying)
            assertEquals(1.75f, bufferingHarness.playbackParameters.speed)
            assertEquals(320_000L, bufferingHarness.currentPositionMs)
            assertEquals(320_000L, reconcileBackend.currentPositionMs())
            assertEquals(listOf(false), bufferingHarness.sentSkipSilence)
            assertEquals(listOf(VolumeBoost.HEAVY_BOOST), bufferingHarness.sentVolumeBoost)
            assertEquals(listOf(true), bufferingHarness.sentHasNext)
            assertEquals(listOf(AudioMediaCategory.MUSIC), bufferingHarness.sentMediaCategory)
        } finally {
            parentScope.cancel()
        }
    }

    @Test
    fun `isCastingActive during resumption rejects local-only episodes and resumes public URLs with Cast speed`() =
        runTest {
            val allowedAudioDir = File(tempDir, "audio").apply { mkdirs() }
            val localOnlyFile =
                File(allowedAudioDir, "ep-local-only.mp3").apply {
                    writeText("audio")
                }
            val localOnlyUri = StubUri("file://${localOnlyFile.absolutePath}")
            val errorMessages = CopyOnWriteArrayList<String>()
            val controller =
                PodcastPlayerController(
                    scope = backgroundScope,
                    backend = RecordingAudioBackend(),
                    onPlaybackError = { errorMessages += it },
                )
            val localHost =
                FakePlaybackHost(
                    allowedLocalAudioDirs = listOf(allowedAudioDir),
                    playbackController = controller,
                    playbackResumptionCollaborator =
                        FakeResumptionCollaborator(
                            samplePlan(
                                entryId = "ep-local-only",
                                source = localOnlyFile.absolutePath,
                                artworkUrl = null,
                            )
                        ),
                )
            var configCalls = 0
            val thrown =
                assertThrows(UnsupportedOperationException::class.java) {
                    kotlinx.coroutines.runBlocking {
                        resolvePlaybackResumptionForPlayback(
                            host = localHost,
                            currentPlayer =
                                ControllableResumptionPlayerHarness(mediaItemCount = 0).player,
                            isSessionStillActive = { true },
                            isCastingActive = { true },
                            applyServicePlaybackConfig = { _, _ -> configCalls++ },
                            uriResolver = { localOnlyUri },
                            requireResolvedUri = true,
                        )
                    }
                }
            assertEquals(CastPlaybackBridge.NO_PUBLIC_CAST_URL_MESSAGE, thrown.message)
            assertTrue(controller.isBackendFailed)
            assertEquals(listOf(CastPlaybackBridge.NO_PUBLIC_CAST_URL_MESSAGE), errorMessages)
            assertEquals(0, configCalls)

            // Public-URL episode succeeds under active Cast with Cast speed clamping verified.
            val publicUrl = "https://cdn.example.com/cast-ep.mp3"
            val publicUri = StubUri(publicUrl)
            val castController =
                PodcastPlayerController(
                    scope = backgroundScope,
                    backend = RecordingAudioBackend(),
                )
            val publicHost =
                FakePlaybackHost(
                    allowedLocalAudioDirs = listOf(allowedAudioDir),
                    playbackController = castController,
                    playbackResumptionCollaborator =
                        FakeResumptionCollaborator(
                            samplePlan(entryId = "ep-cast-public", source = publicUrl)
                                .copy(playbackSpeed = 2.5f)
                        ),
                )
            var appliedItem: MediaItem? = null
            var appliedSpeed = 0f
            val result =
                resolvePlaybackResumptionForPlayback(
                    host = publicHost,
                    currentPlayer = ControllableResumptionPlayerHarness(mediaItemCount = 0).player,
                    isSessionStillActive = { true },
                    isCastingActive = { true },
                    applyServicePlaybackConfig = { plan, item ->
                        appliedItem = item
                        appliedSpeed = CastPlaybackBridge.clampCastPlaybackSpeed(plan.playbackSpeed)
                    },
                    uriResolver = { publicUri },
                    requireResolvedUri = true,
                )
            val resolvedCastItem = requireNotNull(appliedItem)
            assertEquals("ep-cast-public", result.mediaItems.single().mediaId)
            assertEquals(
                publicUrl,
                CastAudioSourceResolver.resolveMediaItemCastUrl(resolvedCastItem),
            )
            assertNull(resolvedCastItem.requestMetadata.mediaUri)
            assertEquals(2.0f, appliedSpeed)
        }

    @Test
    fun `resumption refreshes archivedAtSave for non-inbox audio items and upgrades restored-paused entry to downloaded local file`() =
        runTest {
            val env = TestRocheEnv(tempDir, "resumption_polish.preferences_pb")
            try {
                val offlineCacheDir = File(tempDir, "offline_media").apply { mkdirs() }
                val repository =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport = { HttpResponse(statusCode = 200, body = "{}") },
                        cacheDir = offlineCacheDir,
                    )
                val dao = env.database.dao()
                val baseTimeMs = 1_750_000_000_000L
                val store =
                    FilePlaybackSessionStore(
                        File(tempDir, "non_inbox_session.json"),
                        backgroundScope,
                    )

                // 1. Non-inbox (inboxState = "none") List/Starred audio item: resuming calls
                // recordEpisodePlaybackStarted -> Room marks readAt/archived -> collaborator
                // refreshes activeEntryArchivedAtSave to true in persisted session!
                dao.upsertItem(
                    buildAudioRow(
                        id = "ep-list-item",
                        feedId = null,
                        entryKind = "podcast_episode",
                        title = "Saved Starred Audio",
                        status = "unread",
                        inboxState = "none",
                    ),
                    markDirty = false,
                )
                store.scheduleSave(
                    PersistedPlaybackSession(
                        entryId = "ep-list-item",
                        positionMs = 45_000L,
                        durationMs = 600_000L,
                        savedAtEpochMs = baseTimeMs,
                        wasArchivedAtSave = false,
                    )
                )
                store.awaitPendingWrites()

                val recordingBackend = RecordingAudioBackend()
                val controller =
                    createManagedPlayerController(
                        scope = backgroundScope,
                        repository = repository,
                        settingsRepository = env.settings,
                        sessionPersistence = store,
                        playerBackend = recordingBackend,
                        clockMs = { baseTimeMs + 5_000L },
                    )
                val collaborator =
                    RepositoryPlaybackResumptionCollaborator(
                        repository = repository,
                        settingsRepository = env.settings,
                        sessionPersistence = store,
                        backgroundScope = backgroundScope,
                    )
                val host =
                    FakePlaybackHost(
                        allowedLocalAudioDirs =
                            MediaStorageLayout(offlineCacheDir).allowedAudioDirs(),
                        playbackController = controller,
                        playbackResumptionCollaborator = collaborator,
                    )

                resolvePlaybackResumptionForPlayback(
                    host = host,
                    currentPlayer = ControllableResumptionPlayerHarness(mediaItemCount = 0).player,
                    isSessionStillActive = { true },
                    isCastingActive = { false },
                    applyServicePlaybackConfig = { _, _ -> },
                    clockMs = { baseTimeMs + 5_000L },
                    uriResolver = { null },
                    requireResolvedUri = false,
                )
                collaborator.awaitPendingPlaybackRecording()
                store.awaitPendingWrites()

                val updatedRoomEntry =
                    requireNotNull(repository.inbox.loadInboxEntry("ep-list-item"))
                assertNotNull(updatedRoomEntry.readAt)
                assertTrue(updatedRoomEntry.isArchived)
                val refreshedSnapshot = requireNotNull(store.load())
                assertTrue(refreshedSnapshot.wasArchivedAtSave)

                // 2. Restored-paused episode upgrades from remote HTTPS URL to newly downloaded
                // local file during onPlaybackResumption(isForPlayback = true).
                dao.upsertFeed(
                    FeedRow(
                        id = "pod-dl",
                        title = "Download Pod",
                        url = "https://pod.example.com/dl.xml",
                        feedType = "podcast",
                    ),
                    markDirty = false,
                )
                dao.upsertItem(
                    buildAudioRow(
                        id = "ep-dl",
                        feedId = "pod-dl",
                        entryKind = "podcast_episode",
                        title = "Offline Upgrade",
                    ),
                    markDirty = false,
                )
                val dlController =
                    PodcastPlayerController(
                        scope = backgroundScope,
                        backend = RecordingAudioBackend(),
                    )
                val dlEntry = requireNotNull(repository.inbox.loadInboxEntry("ep-dl"))
                assertTrue(
                    dlController.restorePausedEntry(
                        entry = dlEntry,
                        sourceUriOrPath = "https://cdn.example.com/ep-dl.mp3",
                        positionMs = 90_000L,
                        durationMs = 600_000L,
                        speed = 1.0f,
                        skipSilenceEnabled = false,
                        expectedGeneration = dlController.currentSessionGeneration(),
                    )
                )
                // Offline download finishes AFTER restorePausedEntry!
                val cachedLocalFile =
                    requireNotNull(
                            MediaStorageLayout(offlineCacheDir)
                                .audioEnclosureFile("ep-dl", createParent = true)
                        )
                        .apply { writeText("downloaded-mp3-bytes") }
                val dlHost =
                    FakePlaybackHost(
                        allowedLocalAudioDirs =
                            MediaStorageLayout(offlineCacheDir).allowedAudioDirs(),
                        playbackController = dlController,
                        playbackResumptionCollaborator = collaborator,
                    )
                var appliedDlPlan: ResumablePlaybackPlan? = null
                resolvePlaybackResumptionForPlayback(
                    host = dlHost,
                    currentPlayer = ControllableResumptionPlayerHarness(mediaItemCount = 0).player,
                    isSessionStillActive = { true },
                    isCastingActive = { false },
                    applyServicePlaybackConfig = { plan, _ -> appliedDlPlan = plan },
                    clockMs = { baseTimeMs + 5_000L },
                    uriResolver = { source -> StubUri("file://$source") },
                    requireResolvedUri = true,
                )
                val upgradedPlan = requireNotNull(appliedDlPlan)
                assertEquals(cachedLocalFile.absolutePath, upgradedPlan.source)
                assertEquals(cachedLocalFile.absolutePath, dlController.activeSourceUriOrPath)
            } finally {
                env.close()
            }
        }
}

private fun samplePlan(
    entryId: String = "ep-1",
    source: String = "https://cdn.example.com/$entryId.mp3",
    artworkUrl: String? = "https://cdn.example.com/$entryId.jpg",
): ResumablePlaybackPlan =
    ResumablePlaybackPlan(
        entryId = entryId,
        episodeTitle = "Deep Dive",
        podcastTitle = "Tech Show",
        artworkUrl = artworkUrl,
        publicArtworkUrl = artworkUrl,
        source = source,
        remoteAudioUrl = source.takeIf { it.startsWith("https://") },
        positionMs = 180_000L,
        durationMs = 600_000L,
        playbackSpeed = 1.25f,
        skipSilenceEnabled = true,
        globalSkipSilenceEnabled = false,
        volumeBoost = VolumeBoost.MEDIUM_BOOST,
        globalVolumeBoost = VolumeBoost.OFF,
        hasNextQueuedAudio = false,
        mediaCategory = AudioMediaCategory.SPOKEN_WORD,
        smartRewindEnabled = true,
        skipEndingSecs = 0,
        pausedAtEpochMs = null,
        wasArchivedAtSave = false,
        lastPersistedRoomProgress = 0.3,
    )

private fun sampleResumptionInboxEntry(
    id: String,
    title: String,
    url: String,
    feedTitle: String,
    audioUrl: String,
    duration: String,
): InboxEntry =
    InboxEntry(
        id = id,
        feedId = "pod-1",
        feedTitle = feedTitle,
        title = title,
        url = url,
        author = null,
        summary = null,
        contentText = null,
        contentHtml = null,
        contentType = ContentType.AUDIO,
        status = ItemStatus.UNREAD,
        isFavorite = false,
        isCachedOffline = false,
        publishedAt = "2026-01-01T00:00:00Z",
        createdAt = "2026-01-01T00:00:00Z",
        readProgress = 0.0,
        thumbnailMediaId = null,
        duration = duration,
        tags = emptyList(),
        audioUrl = audioUrl,
        entryKind = EntryKind.PODCAST_EPISODE,
    )

private fun buildAudioRow(
    id: String,
    feedId: String?,
    entryKind: String,
    title: String,
    duration: String = "10:00",
    readProgress: Double = 0.0,
    isFinished: Boolean = false,
    status: String = "unread",
    inboxState: String = "unread",
    interactionUpdatedAt: String? = null,
): InboxItemRow =
    InboxItemRow(
        id = id,
        feedId = feedId,
        feedTitle = "History Cast",
        title = title,
        url = "https://pod.example.com/$id",
        author = null,
        summary = null,
        contentText = null,
        contentHtml = null,
        contentType = "audio",
        status = status,
        isFavorite = false,
        isCachedOffline = false,
        publishedAt = "2026-01-01T00:00:00Z",
        createdAt = "2026-01-01T00:00:00Z",
        readProgress = readProgress,
        thumbnailMediaId = null,
        duration = duration,
        thumbnailUrl = "https://cdn.example.com/$id.jpg",
        interactionUpdatedAt = interactionUpdatedAt,
        audioUrl = "https://cdn.example.com/$id.mp3",
        inboxState = inboxState,
        entryKind = entryKind,
        isFinished = isFinished,
    )

private class FakeResumptionCollaborator(
    private val persistedPlan: ResumablePlaybackPlan?,
    private val latestSourceOverride: String? = null,
) : PlaybackResumptionCollaborator {
    override suspend fun resolvePersistedPlaybackPlan(): ResumablePlaybackPlan? = persistedPlan

    override suspend fun resolveLatestAudioSource(entryId: String): String? = latestSourceOverride
}

private class FakePlaybackHost(
    override val allowedLocalAudioDirs: List<File>,
    override val playbackController: PodcastPlayerController,
    override val playbackResumptionCollaborator: PlaybackResumptionCollaborator,
    private val artworkLoader: suspend (String?, String?) -> ByteArray? = { _, _ -> null },
    private val artworkLoaderWithTimeout: (suspend (String?, String?, Long) -> ByteArray?)? = null,
) : PodcastPlaybackHost {
    override fun createOpenPlayerPendingIntent(): PendingIntent =
        throw UnsupportedOperationException("Not used in unit test")

    override fun createAudioDataSourceFactory(): DataSource.Factory =
        throw UnsupportedOperationException("Not used in unit test")

    override suspend fun loadPlaybackArtworkBytes(
        entryId: String?,
        artworkUrl: String?,
        timeoutMs: Long,
    ): ByteArray? =
        artworkLoaderWithTimeout?.invoke(entryId, artworkUrl, timeoutMs)
            ?: artworkLoader(entryId, artworkUrl)
}

private class RecordingAudioBackend : AudioPlayerBackend {
    val loadAndPlayCalls = CopyOnWriteArrayList<AudioLoadRequest>()
    val attachCalls = CopyOnWriteArrayList<AudioLoadRequest>()
    private var listener: AudioBackendListener? = null
    private var posMs: Long = 0L

    override fun bindListener(listener: AudioBackendListener?) {
        this.listener = listener
    }

    override fun loadAndPlay(request: AudioLoadRequest) {
        loadAndPlayCalls += request
        posMs = request.initialPositionMs
        listener?.onPrepared(request.fallbackDurationMs)
    }

    override fun attachToRunningSession(
        request: AudioLoadRequest,
        preloadedArtworkBytes: ByteArray?,
    ) {
        attachCalls += request
        posMs = request.initialPositionMs
    }

    override fun play() = Unit

    override fun pause() = Unit

    override fun seekTo(positionMs: Long) {
        posMs = positionMs
    }

    override fun setSpeed(speed: Float) = Unit

    override fun currentPositionMs(): Long = posMs

    override fun release() = Unit
}

private class InlineEventLoopDispatcher(private val ownerThread: Thread) : CoroutineDispatcher() {
    private val queue = ConcurrentLinkedQueue<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        queue.add(block)
    }

    fun drainQueue() {
        while (true) {
            val task = queue.poll() ?: break
            check(Thread.currentThread() === ownerThread)
            task.run()
        }
    }
}

private class ControllableResumptionPlayerHarness(
    var mediaItemCount: Int = 0,
    var currentMediaId: String? = null,
    var currentPositionMs: Long = 0L,
    var durationMs: Long = 600_000L,
    var playbackState: Int = Player.STATE_IDLE,
    var playWhenReady: Boolean = false,
    var playbackSuppressionReason: Int = Player.PLAYBACK_SUPPRESSION_REASON_NONE,
    var playerError: PlaybackException? = null,
) : Media3SessionClient {
    val listeners = CopyOnWriteArrayList<Player.Listener>()
    val setMediaItemCount = AtomicInteger(0)
    val prepareCount = AtomicInteger(0)
    val playCount = AtomicInteger(0)
    val pauseCount = AtomicInteger(0)
    val replacedMediaItems = CopyOnWriteArrayList<MediaItem>()
    val sentSkipSilence = CopyOnWriteArrayList<Boolean>()
    val sentVolumeBoost = CopyOnWriteArrayList<VolumeBoost>()
    val sentHasNext = CopyOnWriteArrayList<Boolean>()
    val sentMediaCategory = CopyOnWriteArrayList<AudioMediaCategory>()
    var playbackParameters: PlaybackParameters = PlaybackParameters.DEFAULT

    override val player: Player =
        Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, args ->
            handlePlayerProxyCall(method.name, args, method.returnType)
        } as Player

    private val methodHandlers: Map<String, (Array<Any?>?) -> Any?> =
        mapOf(
            "addListener" to
                { args ->
                    listeners.add(args!![0] as Player.Listener)
                    null
                },
            "removeListener" to
                { args ->
                    listeners.remove(args!![0] as Player.Listener)
                    null
                },
            "getPlaybackState" to { playbackState },
            "getPlayWhenReady" to { playWhenReady },
            "getPlaybackSuppressionReason" to { playbackSuppressionReason },
            "getCurrentPosition" to { currentPositionMs },
            "getDuration" to { durationMs },
            "getMediaItemCount" to { mediaItemCount },
            "getCurrentMediaItemIndex" to { 0 },
            "getCurrentMediaItem" to { currentMediaItemOrNull() },
            "getMediaItemAt" to { currentMediaItemOrNull() },
            "getPlayerError" to { playerError },
            "getDeviceInfo" to { DeviceInfo.UNKNOWN },
            "getPlaybackParameters" to { playbackParameters },
            "setPlaybackParameters" to
                { args ->
                    playbackParameters = args!![0] as PlaybackParameters
                    null
                },
            "setMediaItem" to ::recordSetMediaItem,
            "setMediaItems" to ::recordSetMediaItem,
            "replaceMediaItem" to
                { args ->
                    val item = args?.getOrNull(1) as? MediaItem
                    if (item != null) {
                        replacedMediaItems += item
                    }
                    null
                },
            "prepare" to
                {
                    prepareCount.incrementAndGet()
                    null
                },
            "play" to
                {
                    playCount.incrementAndGet()
                    playWhenReady = true
                    null
                },
            "pause" to
                {
                    pauseCount.incrementAndGet()
                    playWhenReady = false
                    null
                },
            "setPlayWhenReady" to
                { args ->
                    playWhenReady = args!![0] as Boolean
                    null
                },
            "seekTo" to
                { args ->
                    if (args != null && args.isNotEmpty() && args[0] is Long) {
                        currentPositionMs = args[0] as Long
                    }
                    null
                },
            "toString" to { "ControllableResumptionPlayer" },
            "hashCode" to { System.identityHashCode(this) },
            "equals" to { false },
        )

    private fun currentMediaItemOrNull(): MediaItem? = currentMediaId?.let {
        MediaItem.Builder().setMediaId(it).build()
    }

    private fun recordSetMediaItem(args: Array<Any?>?): Any? {
        setMediaItemCount.incrementAndGet()
        mediaItemCount = 1
        val item =
            when (val first = args?.firstOrNull()) {
                is MediaItem -> first
                is List<*> -> first.firstOrNull() as? MediaItem
                else -> null
            }
        currentMediaId = item?.mediaId
        return null
    }

    private fun handlePlayerProxyCall(
        name: String,
        args: Array<Any?>?,
        returnType: Class<*>,
    ): Any? = methodHandlers[name]?.invoke(args) ?: defaultValueFor(returnType)

    fun notifyPlaybackStateChanged(state: Int) {
        playbackState = state
        for (listener in listeners) {
            listener.onPlaybackStateChanged(state)
        }
    }

    override fun sendSkipSilence(enabled: Boolean) {
        sentSkipSilence += enabled
    }

    override fun sendVolumeBoost(boost: VolumeBoost) {
        sentVolumeBoost += boost
    }

    override fun sendHasNextQueued(hasNext: Boolean) {
        sentHasNext += hasNext
    }

    override fun sendMediaCategory(category: AudioMediaCategory) {
        sentMediaCategory += category
    }

    override fun sendStopAndRelease() = Unit

    override fun disconnect() = Unit
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private class TestResumptionPlaybackException(message: String, errorCode: Int) :
    PlaybackException(message, /* cause= */ null, errorCode, Bundle.EMPTY, 0L)

private fun defaultValueFor(returnType: Class<*>): Any? =
    when (returnType) {
        Boolean::class.javaPrimitiveType -> false
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        Float::class.javaPrimitiveType -> 0f
        Double::class.javaPrimitiveType -> 0.0
        else -> null
    }
